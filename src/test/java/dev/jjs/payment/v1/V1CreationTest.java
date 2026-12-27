package dev.jjs.payment.v1;

import dev.jjs.payment.security.PaymentCaller;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static dev.jjs.payment.security.PaymentCaller.Purpose.CUSTOMER;
import static org.assertj.core.api.Assertions.*;

/** Payment registration on a real PostgreSQL. Only the project's HTTP order check is a double. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class V1CreationTest {
    private static final String ISSUER = V1AccessTest.ISSUER;
    private static final PaymentCaller GAME = V1AccessTest.GAME;
    private static final PaymentCaller SHOP = V1AccessTest.SHOP;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Runnable NOTHING = () -> {};

    private EmbeddedPostgres pg;
    private JdbcClient db;
    private V1Creation api;
    private final List<JsonNode> checks = Collections.synchronizedList(new ArrayList<>());
    private volatile String rejection;
    private volatile Runnable duringCheck = NOTHING;

    @BeforeAll
    void setup() throws Exception {
        pg = EmbeddedPostgres.builder().setServerConfig("listen_addresses","127.0.0.1")
                .setServerConfig("log_error_verbosity","terse").setLocaleConfig("locale","C")
                .setLocaleConfig("encoding","UTF8").start();
        var admin = JdbcClient.create(pg.getPostgresDatabase());
        for (String role : List.of("jjs_v1_owner","jjs_v1_reader","jjs_v1_creator")) {
            admin.sql("CREATE ROLE "+role+" LOGIN").update();
        }
        admin.sql("CREATE DATABASE jjs_payment_v1 OWNER jjs_v1_owner").update();
        var source = pg.getDatabase("jjs_v1_owner","jjs_payment_v1");
        db = JdbcClient.create(source);
        var env = new MockEnvironment().withProperty("server.address","127.0.0.1")
                .withProperty("payments.v1.security.enabled","true")
                .withProperty("payments.v1.security.issuer",ISSUER)
                .withProperty("payments.v1.security.secret",UUID.randomUUID().toString())
                .withProperty("payments.v1.database.url","jdbc:postgresql://127.0.0.1:"+pg.getPort()+"/jjs_payment_v1")
                .withProperty("payments.v1.creation.digest-secret",java.util.Base64.getEncoder().encodeToString(new byte[32]));
        for (String role : List.of("owner","reader","creator")) {
            env.setProperty("payments.v1.database."+role+"-password",UUID.randomUUID().toString());
        }
        env.setActiveProfiles("mock");
        var config = new V1Database();
        var reads = config.v1Store(env);
        // An inherited owner role would defeat the separate account.
        admin.sql("GRANT jjs_v1_owner TO jjs_v1_creator").update();
        assertThatIllegalStateException().isThrownBy(() -> config.creationStore(env,reads));
        admin.sql("REVOKE jjs_v1_owner FROM jjs_v1_creator").update();
        V1AccessTest.apply(source,"/v1-registry.sql");
        api = new V1Creation(config.creationStore(env,reads),orders());
    }

    @AfterAll
    void close() throws Exception { if (pg!=null) pg.close(); }

    @BeforeEach
    void empty() {
        db.sql("TRUNCATE payment_v1.owners, payment_v1.payments, payment_v1.commands, payment_v1.payment_history CASCADE").update();
        checks.clear();
        rejection = null;
        duringCheck = NOTHING;
    }

    // Echoes a valid confirmation unless a test asks for a specific "status CODE" rejection.
    private OrderReadVerifier orders() {
        var http = RestClient.builder().requestInterceptor((request,body,execution) -> {
            String trace = UUID.randomUUID().toString();
            String reply;
            int status = 200;
            if (request.getURI().getPath().endsWith("/token")) {
                reply = JSON.writeValueAsString(Map.of("access_token",UUID.randomUUID().toString(),"token_type","Bearer"));
            } else {
                var sent = JSON.readTree(body);
                checks.add(sent);
                duringCheck.run();
                String[] refused = rejection==null ? null : rejection.split(" ");
                if (refused==null) {
                    var echo = sent.deepCopy().asObject();
                    echo.remove(List.of("memberRef","customerIssuer","customerSubject"));
                    reply = echo.put("decision","ALLOW").toString();
                } else {
                    status = Integer.parseInt(refused[0]);
                    reply = JSON.writeValueAsString(Map.of("code",refused[1],"traceId",trace));
                }
            }
            var response = new MockClientHttpResponse(reply.getBytes(StandardCharsets.UTF_8),status);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            response.getHeaders().set("Cache-Control","no-store");
            response.getHeaders().set("X-Trace-Id",trace);
            return response;
        }).build();
        var targets = new java.util.HashMap<String,OrderReadVerifier.Target>();
        for (String name : List.of("game","shop")) {
            targets.put(name.toUpperCase(),new OrderReadVerifier.Target("https://"+name+".invalid/internal/v1/orders/verify",
                    name+"-check",name+"-orders",name+"-ref",UUID.randomUUID().toString()));
        }
        return new OrderReadVerifier(targets,http);
    }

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
        assertThat(List.of(count("owners"),count("payments"),count("commands"),count("payment_history"),count("result_outbox")))
                .as("owners, payments, commands, history, outbox").containsExactly(owners,payments,commands,payments,0);
    }

    private int count(String table) {
        return db.sql("SELECT count(*) FROM payment_v1."+table).query(Integer.class).single();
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
        assertThat(checks).extracting(c -> c.path("action").asString()).containsOnly("CREATE");
        assertThat(checks).noneMatch(c -> c.has("paymentId"));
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
        assertThat(checks.get(1).path("action").asString()).isEqualTo("REPLAY");
        assertThat(checks.get(1).path("paymentId").asString()).isEqualTo(id.toString());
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
            rejection = item.getKey();
            String[] expected = item.getValue().split(" ");
            rejected(post(GAME,ORDER,key()),Integer.parseInt(expected[0]),expected[1]);
        }
        rows(0,0,0);
    }

    @Test
    void replayStillRequiresCurrentMembership() {
        String key = key();
        post(GAME,ORDER,key);
        rejection = "403 MEMBER_INACTIVE";
        rejected(post(GAME,ORDER,key),403,"FORBIDDEN");
        // Ownership is refused before a content conflict could reveal anything.
        rejection = "404 NOT_FOUND";
        rejected(post(GAME,body("ORDER-001","member-1",1,1),key),404,"NOT_FOUND");
        rows(1,1,1);
    }

    @Test
    void anotherPersonLearnsNothingAboutAnExistingOrder() {
        String key = key();
        post(GAME,ORDER,key);
        checks.clear();
        var other = new PaymentCaller("GAME",ISSUER,"game-web","different-person",CUSTOMER);
        rejected(post(other,ORDER,key),404,"NOT_FOUND");
        rejected(post(other,body("ORDER-001","member-9",1,10000),key()),404,"NOT_FOUND");
        // Rejoining gives the same person a new member reference, not the old order.
        rejected(post(GAME,body("ORDER-001","member-rejoined",1,10000),key()),404,"NOT_FOUND");
        assertThat(checks).isEmpty();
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
            duringCheck = () -> db.sql("UPDATE payment_v1."+change.formatted("false")).update();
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
        duringCheck = () -> held.add(db.sql("SELECT count(*) FROM pg_stat_activity WHERE usename='jjs_v1_creator' AND xact_start IS NOT NULL")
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
        var creator = JdbcClient.create(pg.getDatabase("jjs_v1_creator","jjs_payment_v1"));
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
        var reader = JdbcClient.create(pg.getDatabase("jjs_v1_reader","jjs_payment_v1"));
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
        assertThat(checks).isEmpty();
        rows(0,0,0);
    }
}
