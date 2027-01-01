package dev.jjs.payment.v1;

import dev.jjs.payment.security.PaymentCaller;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import static dev.jjs.payment.security.PaymentCaller.Purpose.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.http.HttpStatus.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class V1AccessTest {
    static final String ISSUER = "https://id.invalid/realms/test";
    static final PaymentCaller GAME = new PaymentCaller("GAME",ISSUER,"game-web","person",CUSTOMER);
    static final PaymentCaller SHOP = new PaymentCaller("SHOP",ISSUER,"shop-web","person",CUSTOMER);
    static final PaymentCaller JOB = new PaymentCaller("GAME",ISSUER,"game-worker","game-machine",WORKER);
    static final PaymentCaller OTHER = new PaymentCaller("SHOP",ISSUER,"shop-worker","shop-machine",WORKER);
    EmbeddedPostgres pg;
    JdbcClient db;
    V1Store store;
    UUID game,shop,event;

    @BeforeAll
    void setup() throws Exception {
        pg = EmbeddedPostgres.builder().setServerConfig("listen_addresses","127.0.0.1")
                .setServerConfig("log_error_verbosity","terse").setLocaleConfig("locale","C")
                .setLocaleConfig("encoding","UTF8").start();
        var admin = JdbcClient.create(pg.getPostgresDatabase());
        admin.sql("CREATE ROLE jjs_v1_owner LOGIN").update();
        admin.sql("CREATE ROLE jjs_v1_reader LOGIN").update();
        admin.sql("CREATE ROLE jjs_v1_creator LOGIN").update();
        admin.sql("CREATE ROLE jjs_v1_deliverer LOGIN").update();
        admin.sql("CREATE ROLE jjs_v1_canceler LOGIN").update();
        admin.sql("CREATE ROLE jjs_v1_recoverer LOGIN").update();
        admin.sql("CREATE ROLE jjs_v1_closer LOGIN").update();
        admin.sql("CREATE ROLE jjs_v1_alerter LOGIN").update();
        admin.sql("CREATE ROLE jjs_v1_approver LOGIN").update();
        admin.sql("CREATE DATABASE jjs_payment_v1 OWNER jjs_v1_owner").update();
        var source = pg.getDatabase("jjs_v1_owner","jjs_payment_v1");
        db = JdbcClient.create(source);
        var env = new MockEnvironment().withProperty("server.address","127.0.0.1")
                .withProperty("payments.v1.security.enabled","true")
                .withProperty("payments.v1.security.issuer",ISSUER)
                .withProperty("payments.v1.security.secret",UUID.randomUUID().toString())
                .withProperty("payments.v1.database.url","jdbc:postgresql://127.0.0.1:"+pg.getPort()+"/jjs_payment_v1")
                .withProperty("payments.v1.database.owner-password",UUID.randomUUID().toString())
                .withProperty("payments.v1.database.reader-password",UUID.randomUUID().toString());
        env.setActiveProfiles("mock");
        var config = new V1Database();
        env.setActiveProfiles("mock","toss-test");
        assertThatIllegalStateException().isThrownBy(() -> config.v1Store(env));
        env.setActiveProfiles("mock");
        env.getPropertySources().addFirst(new org.springframework.mock.env.MockPropertySource("static-client")
                .withProperty("payments.v1.security.clients.web.project","GAME"));
        assertThatIllegalStateException().isThrownBy(() -> config.v1Store(env));
        env.getPropertySources().remove("static-client");
        String url = env.getRequiredProperty("payments.v1.database.url");
        env.setProperty("payments.v1.database.url",url.replace("jjs_payment_v1","postgres"));
        assertThatIllegalStateException().isThrownBy(() -> config.v1Store(env));
        env.setProperty("payments.v1.database.url",url);
        admin.sql("GRANT jjs_v1_owner TO jjs_v1_reader").update();
        assertThatIllegalStateException().isThrownBy(() -> config.v1Store(env));
        admin.sql("REVOKE jjs_v1_owner FROM jjs_v1_reader").update();
        assertThat(db.sql("SELECT count(*) FROM pg_namespace WHERE nspname='payment_v1'").query(Integer.class).single()).isZero();
        store = new V1Database().v1Store(env);
        apply(source,"/v1-registry.sql");
        apply(source,"/v1-ownership.sql");
        game = id("SELECT payment_id FROM payment_v1.payments WHERE project_id='GAME'");
        shop = id("SELECT payment_id FROM payment_v1.payments WHERE project_id='SHOP'");
        event = id("SELECT event_id FROM payment_v1.result_outbox");
    }

    static void apply(DataSource source, String resource) throws Exception {
        try (var stream = V1AccessTest.class.getResourceAsStream(resource);
             var conn = source.getConnection(); var stmt = conn.createStatement()) {
            conn.setAutoCommit(false);
            for (String sql : new String(stream.readAllBytes(),StandardCharsets.UTF_8).split("-- next transaction")) {
                stmt.execute(sql);
                conn.commit();
            }
        }
    }

    private UUID id(String sql) { return db.sql(sql).query(UUID.class).single(); }

    @AfterAll
    void close() throws Exception { if (pg!=null) pg.close(); }

    @AfterEach
    void unchanged() {
        for (var item : Map.of("payments",2,"payment_history",4,"result_outbox",1,"commands",3).entrySet()) {
            assertThat(db.sql("SELECT count(*) FROM payment_v1."+item.getKey()).query(Integer.class).single())
                    .isEqualTo(item.getValue());
        }
    }

    @Test
    void identityAndOrderBindingsArePermanent() {
        assertThat(game).isNotEqualTo(shop);
        assertThat(store.owned(GAME,game).orElseThrow().snapshot().amount()).isEqualTo(10000);
        assertThat(store.owned(SHOP,shop).orElseThrow().snapshot().amount()).isEqualTo(30000);
        for (String assignment : new String[]{"amount=1","owner_id=gen_random_uuid()","merchant_id=gen_random_uuid()"}) {
            assertThatThrownBy(() -> db.sql("UPDATE payment_v1.payments SET "+assignment).update())
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
        assertThatThrownBy(() -> db.sql("UPDATE payment_v1.owners SET member_ref='rejoined'").update())
                .isInstanceOf(DataIntegrityViolationException.class);
        for (String pgOrder : new String[]{"NEW","PG-SHOP"}) {
            String external = pgOrder.equals("NEW") ? "ORDER-001" : "ORDER-002";
            assertThatThrownBy(() -> db.sql("""
                    INSERT INTO payment_v1.payments(payment_id,project_id,owner_id,merchant_id,external_order_id,
                      pg_order_id,order_name,reservation_version,amount,currency,status,current_command_id)
                    SELECT gen_random_uuid(),project_id,owner_id,merchant_id,?,?,'Sample',1,10000,'KRW','READY',gen_random_uuid()
                    FROM payment_v1.payments WHERE project_id='GAME'
                    """).params(external,pgOrder).update()).isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        }
        var reader = JdbcClient.create(pg.getDatabase("jjs_v1_reader","jjs_payment_v1"));
        assertThatThrownBy(() -> reader.sql("DELETE FROM payment_v1.payments WHERE false").update())
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> reader.sql("SELECT pg_key_ref FROM payment_v1.payments").query().listOfRows())
                .isInstanceOf(DataAccessException.class);
    }

    @Test
    void onlyOwnWorkerAndProjectCanReadEvents() {
        assertThat(store.event(JOB,event).orElseThrow().eventType()).isEqualTo("PAYMENT_APPROVED");
        assertThat(store.event(OTHER,event)).isEmpty();
        assertThat(store.event(GAME,event)).isEmpty();
        assertThat(store.event(new PaymentCaller("GAME",ISSUER,"game-worker","other",WORKER),event)).isEmpty();
        assertThat(store.owned(JOB,game)).isEmpty();
        assertThat(store.resolve(ISSUER,"game-check")).isNull();
        assertThat(store.resolve(ISSUER+"2","game-web")).isNull();
        assertThat(store.resolve(ISSUER,"shop-web").project()).isEqualTo("SHOP");
    }

    @Test
    void foreignOrMissingPaymentsDoNotReachOrders() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var controller = new V1Reads(store, verifier(builder.build()));
        var trace = UUID.randomUUID();
        var absent = controller.payment(GAME,UUID.randomUUID().toString(),trace);
        assertThat(absent.getStatusCode()).isEqualTo(NOT_FOUND);
        var other = new PaymentCaller("GAME",ISSUER,"game-web","different-person",CUSTOMER);
        assertThat(controller.payment(GAME,shop.toString(),trace)).isEqualTo(absent);
        assertThat(controller.payment(other,game.toString(),trace)).isEqualTo(absent);
        assertThat(controller.payment(SHOP,game.toString(),trace)).isEqualTo(absent);
        assertThat(controller.event(OTHER,event.toString(),trace)).isEqualTo(absent);
        server.verify();
    }

    private static final String URL = "https://game.invalid/internal/v1/orders/verify";

    private OrderReadVerifier verifier(RestClient http) {
        return new OrderReadVerifier(Map.of("GAME", new OrderReadVerifier.Target(URL,"game-check",
                "game-orders","game-ref",UUID.randomUUID().toString())),http);
    }

    @Test
    void remoteProofAndAccessMustStillMatch() {
        var json = JsonMapper.builder().build();
        for (String scenario : new String[]{"ALLOW","REJOIN","INACTIVE","CALLER","MISMATCH","SUSPEND"}) {
            var builder = RestClient.builder();
            var server = MockRestServiceServer.bindTo(builder).build();
            String token = UUID.randomUUID().toString();
            server.expect(requestTo(ISSUER+"/protocol/openid-connect/token")).andRespond(withSuccess(
                    json.writeValueAsString(Map.of("access_token",token,"token_type","Bearer")),MediaType.APPLICATION_JSON));
            server.expect(requestTo(URL)).andRespond(request -> {
                assertThat(("Bearer "+token).equals(request.getHeaders().getFirst("Authorization"))).isTrue();
                var body = json.readTree(((MockClientHttpRequest)request).getBodyAsBytes()).deepCopy().asObject();
                assertThat(body.remove("memberRef").asString()).isEqualTo("game-member");
                assertThat(body.remove("customerIssuer").asString()).isEqualTo(ISSUER);
                assertThat(body.remove("customerSubject").asString()).isEqualTo("person");
                assertThat(body.path("action").asString()).isEqualTo("READ");
                assertThat(body.path("paymentId").asString()).isEqualTo(game.toString());
                body.put("decision","ALLOW");
                var trace = UUID.randomUUID().toString();
                var status = OK;
                if (scenario.equals("MISMATCH")) body.put("amount",30000);
                if (scenario.equals("SUSPEND")) db.sql("UPDATE payment_v1.projects SET enabled=false WHERE project_id='GAME'").update();
                if (scenario.equals("REJOIN") || scenario.equals("INACTIVE") || scenario.equals("CALLER")) {
                    status = scenario.equals("REJOIN") ? NOT_FOUND : FORBIDDEN;
                    body.removeAll();
                    body.put("traceId",trace);
                    body.put("code",scenario.equals("REJOIN") ? "NOT_FOUND" :
                            scenario.equals("INACTIVE") ? "MEMBER_INACTIVE" : "CALLER_FORBIDDEN");
                }
                return withStatus(status).header("Cache-Control","no-store").header("X-Trace-Id",trace)
                        .contentType(MediaType.APPLICATION_JSON).body(body.toString()).createResponse(request);
            });
            try {
                var result = new V1Reads(store,verifier(builder.build())).payment(GAME,game.toString(),UUID.randomUUID());
                assertThat(result.getStatusCode()).as(scenario).isEqualTo(switch (scenario) {
                    case "ALLOW" -> OK;
                    case "REJOIN","SUSPEND" -> NOT_FOUND;
                    case "INACTIVE" -> FORBIDDEN;
                    default -> SERVICE_UNAVAILABLE;
                });
                if (scenario.equals("ALLOW")) {
                    var snapshot = (V1Store.Snapshot)result.getBody();
                    assertThat(snapshot.outcome()).isEqualTo("APPROVED");
                    assertThat(snapshot.allowedActions()).isEmpty();
                }
                server.verify();
            } finally {
                db.sql("UPDATE payment_v1.projects SET enabled=true WHERE project_id='GAME'").update();
            }
        }
    }
}
