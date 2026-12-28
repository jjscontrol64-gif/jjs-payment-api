package dev.jjs.payment.v1;

import dev.jjs.payment.security.PaymentCaller;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;

import static dev.jjs.payment.security.PaymentCaller.Purpose.CUSTOMER;
import static org.assertj.core.api.Assertions.*;

/** Payment registration on a real PostgreSQL. Only the project's HTTP order check is a double. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class V1CreationTest {
    private static final String ISSUER = V1AccessTest.ISSUER;
    private static final PaymentCaller GAME = V1AccessTest.GAME;
    private static final PaymentCaller SHOP = V1AccessTest.SHOP;

    private V1Lab lab;
    private JdbcClient db;
    private V1Creation api;

    @BeforeAll
    void setup() throws Exception {
        lab = new V1Lab();
        db = lab.db;
        var config = new V1Database();
        // An inherited owner role would defeat the separate account.
        lab.admin.sql("GRANT jjs_v1_owner TO jjs_v1_creator").update();
        assertThatIllegalStateException().isThrownBy(() -> config.creationStore(lab.env,lab.reads));
        lab.admin.sql("REVOKE jjs_v1_owner FROM jjs_v1_creator").update();
        api = new V1Creation(config.creationStore(lab.env,lab.reads),lab.orders);
    }

    @AfterAll
    void close() throws Exception { if (lab!=null) lab.close(); }

    @BeforeEach
    void empty() { lab.reset(); }

    private static String body(String order, String member, long version, Object amount) {
        return "{\"externalOrderId\":\"%s\",\"memberRef\":\"%s\",\"reservationVersion\":%d,\"amount\":%s,\"currency\":\"KRW\"}"
                .formatted(order,member,version,amount);
    }

    private static final String ORDER = body("ORDER-001","member-1",1,10000);

    private ResponseEntity<?> post(PaymentCaller caller, String body, String... keys) {
        return send(caller,body,"application/json",keys);
    }

    private ResponseEntity<?> send(PaymentCaller caller, String body, String type, String... keys) {
        var request = new MockHttpServletRequest("POST","/v1/payments");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        if (type!=null) request.setContentType(type);
        for (String key : keys) request.addHeader("Idempotency-Key",key);
        return api.create(caller,request,UUID.randomUUID());
    }

    private static String key() { return UUID.randomUUID().toString(); }

    private static UUID paymentId(ResponseEntity<?> response) {
        return ((V1Store.Snapshot)response.getBody()).paymentId();
    }

    private static void rejected(ResponseEntity<?> response, int status, String code) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(((V1Reads.Error)response.getBody()).code()).isEqualTo(code);
    }

    private void rows(int owners, int payments, int commands) {
        assertThat(List.of(lab.count("owners"),lab.count("payments"),lab.count("commands"),lab.count("payment_history"),lab.count("result_outbox")))
                .as("owners, payments, commands, history, outbox").containsExactly(owners,payments,commands,payments,0);
    }

    @Test
    void projectsRegisterTheSameOrderNumberSeparately() {
        var game = post(GAME,ORDER,key());
        var shop = post(SHOP,body("ORDER-001","member-2",1,30000),key());
        assertThat(game.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(shop.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(paymentId(game)).isNotEqualTo(paymentId(shop));
        assertThat(game.getHeaders().getLocation()).hasToString("/v1/payments/"+paymentId(game));
        assertThat(game.getBody()).isEqualTo(new V1Store.Snapshot(paymentId(game),"ORDER-001",10000,"KRW",
                "READY",null,"CREATED",List.of()));
        assertThat(lab.checks).extracting(c -> c.path("action").asString()).containsOnly("CREATE");
        assertThat(lab.checks).noneMatch(c -> c.has("paymentId"));
        rows(2,2,2);
        assertThat(db.sql("SELECT count(DISTINCT pg_order_id) FROM payment_v1.payments WHERE pg_order_id<>external_order_id")
                .query(Integer.class).single()).isEqualTo(2);
        assertThat(db.sql("""
                SELECT count(*) FROM payment_v1.payments p JOIN payment_v1.owners o USING(project_id,owner_id)
                WHERE (p.project_id,p.amount,o.member_ref) IN (('GAME',10000,'member-1'),('SHOP',30000,'member-2'))
                """).query(Integer.class).single()).isEqualTo(2);
    }

    @Test
    void lostResponseIsRecoveredWithoutASecondPayment() {
        String key = key();
        UUID id = paymentId(post(GAME,ORDER,key));
        var again = post(GAME,ORDER,key);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(paymentId(again)).isEqualTo(id);
        assertThat(lab.checks.get(1).path("action").asString()).isEqualTo("REPLAY");
        assertThat(lab.checks.get(1).path("paymentId").asString()).isEqualTo(id.toString());
        rows(1,1,1);
        // A new key for the unchanged order is recorded, but still names the existing payment.
        var other = post(GAME,ORDER,key());
        assertThat(other.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(paymentId(other)).isEqualTo(id);
        rows(1,1,2);
    }

    @Test
    void changedContentNeverReplacesTheRegisteredOrder() {
        String key = key();
        post(GAME,ORDER,key);
        for (String changed : List.of(body("ORDER-001","member-1",1,1),body("ORDER-001","member-1",2,10000),
                body("ORDER-002","member-1",1,10000))) {
            rejected(post(GAME,changed,key),409,"IDEMPOTENCY_CONFLICT");
        }
        rejected(post(GAME,body("ORDER-001","member-1",1,1),key()),409,"IDEMPOTENCY_CONFLICT");
        rows(1,1,1);
        assertThat(db.sql("SELECT amount FROM payment_v1.payments").query(Long.class).single()).isEqualTo(10000);
    }

    @Test
    void projectRejectionLeavesNoRows() {
        for (var item : Map.of("404 NOT_FOUND","404 NOT_FOUND","403 MEMBER_INACTIVE","403 FORBIDDEN",
                "403 CALLER_FORBIDDEN","503 UNAVAILABLE","401 UNAUTHENTICATED","503 UNAVAILABLE",
                "409 AMOUNT_MISMATCH","400 AMOUNT_MISMATCH","409 RESERVATION_CONFLICT","409 RESERVATION_CONFLICT",
                "409 STATE_CONFLICT","409 STATE_CONFLICT","500 INTERNAL_ERROR","503 UNAVAILABLE").entrySet()) {
            lab.rejection = item.getKey();
            String[] expected = item.getValue().split(" ");
            rejected(post(GAME,ORDER,key()),Integer.parseInt(expected[0]),expected[1]);
        }
        rows(0,0,0);
    }

    @Test
    void replayStillRequiresCurrentMembership() {
        String key = key();
        post(GAME,ORDER,key);
        lab.rejection = "403 MEMBER_INACTIVE";
        rejected(post(GAME,ORDER,key),403,"FORBIDDEN");
        // Ownership is refused before a content conflict could reveal anything.
        lab.rejection = "404 NOT_FOUND";
        rejected(post(GAME,body("ORDER-001","member-1",1,1),key),404,"NOT_FOUND");
        rows(1,1,1);
    }

    @Test
    void anotherPersonLearnsNothingAboutAnExistingOrder() {
        String key = key();
        post(GAME,ORDER,key);
        lab.checks.clear();
        var other = new PaymentCaller("GAME",ISSUER,"game-web","different-person",CUSTOMER);
        rejected(post(other,ORDER,key),404,"NOT_FOUND");
        rejected(post(other,body("ORDER-001","member-9",1,10000),key()),404,"NOT_FOUND");
        // Rejoining gives the same person a new member reference, not the old order.
        rejected(post(GAME,body("ORDER-001","member-rejoined",1,10000),key()),404,"NOT_FOUND");
        assertThat(lab.checks).isEmpty();
        rows(1,1,1);
    }

    @Test
    void tenSimultaneousRequestsCreateOnePayment() throws Exception {
        for (boolean sameKey : new boolean[]{true,false}) {
            empty();
            String shared = key();
            var barrier = new CyclicBarrier(10);
            var pool = Executors.newFixedThreadPool(10);
            try {
                Callable<ResponseEntity<?>> call = () -> {
                    barrier.await();
                    return post(GAME,ORDER,sameKey ? shared : key());
                };
                var responses = new ArrayList<ResponseEntity<?>>();
                for (var future : pool.invokeAll(IntStream.range(0,10).mapToObj(i -> call).toList())) responses.add(future.get());
                assertThat(responses).as("same key: "+sameKey).allMatch(r -> r.getStatusCode().is2xxSuccessful());
                assertThat(responses).filteredOn(r -> r.getStatusCode()==HttpStatus.CREATED).hasSize(1);
                assertThat(responses).extracting(V1CreationTest::paymentId).containsOnly(paymentId(responses.get(0)));
            } finally {
                pool.shutdownNow();
            }
            rows(1,1,sameKey ? 1 : 10);
        }
    }

    @Test
    void revocationDuringTheOrderCheckPreventsCreation() {
        for (String change : List.of("projects SET enabled=%s WHERE project_id='GAME'","clients SET enabled=%s WHERE azp='game-web'")) {
            lab.duringCheck = () -> db.sql("UPDATE payment_v1."+change.formatted("false")).update();
            try {
                rejected(post(GAME,ORDER,key()),404,"NOT_FOUND");
            } finally {
                db.sql("UPDATE payment_v1."+change.formatted("true")).update();
            }
        }
        rows(0,0,0);
    }

    @Test
    void noDatabaseConnectionIsHeldWhileTheProjectAnswers() {
        var held = new ArrayList<Integer>();
        lab.duringCheck = () -> held.add(db.sql("SELECT count(*) FROM pg_stat_activity WHERE usename='jjs_v1_creator' AND xact_start IS NOT NULL")
                .query(Integer.class).single());
        post(GAME,ORDER,key());
        assertThat(held).containsExactly(0);
    }

    @Test
    void failedHistoryRollsEverythingBack() {
        db.sql("REVOKE INSERT ON payment_v1.payment_history FROM jjs_v1_creator").update();
        String key = key();
        try {
            rejected(post(GAME,ORDER,key),503,"UNAVAILABLE");
            rows(0,0,0);
        } finally {
            db.sql("GRANT INSERT ON payment_v1.payment_history TO jjs_v1_creator").update();
        }
        assertThat(post(GAME,ORDER,key).getStatusCode()).isEqualTo(HttpStatus.CREATED);
        rows(1,1,1);
    }

    @Test
    void creatorAccountCannotChangeOrReadMoreThanItNeeds() {
        post(GAME,ORDER,key());
        var creator = lab.as("jjs_v1_creator");
        for (String sql : List.of("UPDATE payment_v1.payments SET status='PAID'","DELETE FROM payment_v1.commands",
                "UPDATE payment_v1.owners SET member_ref='x'","UPDATE payment_v1.projects SET enabled=true",
                "INSERT INTO payment_v1.payments(pg_key_ref) VALUES ('x')",
                "INSERT INTO payment_v1.commands(attempt_digest) VALUES (NULL)",
                "INSERT INTO payment_v1.result_outbox(event_id) VALUES (gen_random_uuid())",
                "INSERT INTO payment_v1.client_scopes(scope) VALUES ('payments:create')")) {
            assertThatThrownBy(() -> creator.sql(sql).update()).as(sql).isInstanceOf(DataAccessException.class)
                    .rootCause().hasMessageContaining("permission denied");
        }
        for (String sql : List.of("SELECT pg_key_ref FROM payment_v1.payments","SELECT credential_ref FROM payment_v1.merchant_accounts",
                "SELECT * FROM payment_v1.flyway_schema_history")) {
            assertThatThrownBy(() -> creator.sql(sql).query().listOfRows()).as(sql).rootCause().hasMessageContaining("permission denied");
        }
        var reader = lab.as("jjs_v1_reader");
        assertThatThrownBy(() -> reader.sql("SELECT key_digest FROM payment_v1.commands").query().listOfRows())
                .rootCause().hasMessageContaining("permission denied");
        // The key itself is never stored, only its keyed digest.
        assertThat(db.sql("SELECT octet_length(key_digest) FROM payment_v1.commands").query(Integer.class).single()).isEqualTo(32);
    }

    @Test
    void malformedRequestsStopBeforeAnyLookup() {
        String key = key();
        for (String amount : List.of("10000.0","1e4","\"10000\"","0","-1","9007199254740992","true","null")) {
            rejected(post(GAME,body("ORDER-001","member-1",1,amount),key),400,"INVALID_REQUEST");
        }
        for (String bad : List.of("","[]","{}","null",ORDER+"{}",ORDER.replace("KRW","USD"),ORDER.replace("ORDER-001","ORDER 1"),
                ORDER.replace("}",",\"projectId\":\"SHOP\"}"),ORDER.replace("}",",\"amount\":1}"),
                ORDER.replace("\"member-1\"","{}"),ORDER.replace("\"KRW\"","{}"),ORDER+" ".repeat(9000))) {
            rejected(post(GAME,bad,key),400,"INVALID_REQUEST");
        }
        rejected(post(GAME,ORDER),400,"INVALID_REQUEST");
        rejected(post(GAME,ORDER,key,key),400,"INVALID_REQUEST");
        rejected(post(GAME,ORDER,"1-1-1-1-1"),400,"INVALID_REQUEST");
        rejected(send(GAME,ORDER,null,key),400,"INVALID_REQUEST");
        rejected(send(GAME,ORDER,"text/plain",key),400,"INVALID_REQUEST");
        assertThat(lab.checks).isEmpty();
        rows(0,0,0);
    }
}
