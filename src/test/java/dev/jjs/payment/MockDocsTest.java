package dev.jjs.payment;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.context.support.TestPropertySourceUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

class MockDocsTest {
    private static final String ENABLE = "--payments.docs.enabled=true";
    private static final String[] FORCE = {ENABLE, "--springdoc.api-docs.enabled=true",
            "--springdoc.swagger-ui.enabled=true"};
    private static final String DOCS = "/v3/api-docs";
    private static final String CONFIG = DOCS + "/swagger-config";
    private static final String PAYMENTS = "/api/payments";
    private static final String DETAIL = PAYMENTS + "/{id}";
    private static final String CONFIRM = PAYMENTS + "/confirm";
    private static final String CANCEL = DETAIL + "/cancel";
    private static final String RECONCILE = DETAIL + "/reconcile";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void onlyTheLocalMockProfileCanOptIn() {
        for (String profiles : List.of("prod", "production", "mock,prod", "mock,toss-test", "toss-test", "mock")) {
            for (String address : List.of("0.0.0.0", "127.0.0.1")) {
                try (var context = new GenericApplicationContext()) {
                    var env = context.getEnvironment();
                    env.setActiveProfiles(profiles.split(","));
                    TestPropertySourceUtils.addInlinedPropertiesToEnvironment(
                            context, "payments.docs.enabled=true", "server.address=" + address);
                    new MockDocsInitializer().initialize(context);
                    boolean local = profiles.equals("mock") && address.equals("127.0.0.1");
                    for (String part : List.of("api-docs", "swagger-ui")) {
                        assertThat(env.getProperty("springdoc." + part + ".enabled", Boolean.class))
                                .as("%s %s %s", profiles, address, part).isEqualTo(local);
                    }
                }
            }
        }
    }

    @Test
    void noDocsByDefaultOrOutsideMockEvenWithSpringdocOverrides(@TempDir Path dir) throws Exception {
        try (var pg = Demo.database()) {
            for (String profile : List.of("", "mock", "toss-test", "mock,prod")) {
                String[] options = switch (profile) {
                    case "" -> new String[0];
                    case "mock" -> new String[] {FORCE[1], FORCE[2]};
                    default -> FORCE;
                };
                try (var server = new TestServer(pg, dir.resolve(profile + ".log"), false, false, profile, options)) {
                    assertThat(server.get("/api/checkout").path("mode").asString())
                            .isEqualTo(profile.equals("toss-test") ? "toss-test" : "mock");
                    assertThat(server.send("/", null, null).body()).contains("JJS Payments");
                    for (String url : List.of(DOCS, DOCS + ".yaml", CONFIG, "/swagger-ui.html",
                            "/swagger-ui/index.html", "/swagger-ui/swagger-initializer.js",
                            "/swagger-ui/swagger-ui-bundle.js", "/webjars/swagger-ui/index.html",
                            "/webjars/swagger-ui/swagger-ui-bundle.js",
                            "/webjars/swagger-ui/5.36.0/index.html", "/v1/payments")) {
                        assertThat(server.send(url, null, null).statusCode()).as("%s %s", profile, url).isEqualTo(404);
                    }
                }
            }
        }
    }

    @Test
    void enabledMockPublishesOnlySixLocalOperationsAndLocalAssets(@TempDir Path dir) throws Exception {
        try (var pg = Demo.database();
             var server = new TestServer(pg, dir.resolve("ui.log"), true, false, "mock", ENABLE)) {
            var spec = server.get(DOCS);
            assertThat(spec.path("servers").size()).isOne();
            assertThat(spec.at("/servers/0/url").asString()).isEqualTo("/");
            assertThat(spec.toString()).doesNotContain("test_gsk_", "test_gck_", "Authorization",
                    "securitySchemes", "/v1/", "localhost:", "https://", "http://");
            var paths = spec.path("paths");
            assertThat(paths.propertyNames()).containsExactlyInAnyOrder(
                    "/api/checkout", PAYMENTS, DETAIL, CONFIRM, CANCEL, RECONCILE);
            for (String path : paths.propertyNames()) {
                String method = path.equals(DETAIL) || path.equals("/api/checkout") ? "get" : "post";
                assertThat(paths.path(path).propertyNames()).containsExactly(method);
                var op = paths.path(path).path(method);
                assertThat(op.has("requestBody")).as(path).isEqualTo(path.equals(CONFIRM) || path.equals(CANCEL));
                var parameters = op.path("parameters");
                assertThat(parameters.size()).as(path).isEqualTo(path.contains("{id}") ? 1 : 0);
                if (parameters.size() == 1) {
                    assertThat(parameters.at("/0/name").asString()).isEqualTo("id");
                    assertThat(parameters.at("/0/in").asString()).isEqualTo("path");
                }
            }
            verifyContract(server, spec);
            assertThat(server.send("/v1/payments", null, null).statusCode()).isEqualTo(404);
            var yaml = server.send(DOCS + ".yaml", null, null);
            assertThat(yaml.statusCode()).isEqualTo(200);
            assertThat(yaml.body()).contains("/api/checkout", CANCEL).doesNotContain("/v1/", "test_gsk_");
            var config = server.get(CONFIG);
            assertThat(config.path("supportedSubmitMethods").toString()).isEqualTo("[\"get\",\"post\"]");
            assertThat(config.path("url").asString()).isEqualTo(DOCS);
            assertThat(config.path("validatorUrl").asString()).isEqualTo("none");
            assertThat(config.path("persistAuthorization").asBoolean(false)).isFalse();
            assertThat(config.path("queryConfigEnabled").asBoolean(false)).isFalse();
            assertThat(config.has("urls")).isFalse();
            assertThat(config.path("layout").asString()).isEqualTo("BaseLayout");
            assertThat(server.send("/swagger-ui.html", null, null).statusCode()).isIn(302, 307);
            assertThat(server.send("/swagger-ui/index.html", null, null).body()).contains("swagger-ui-bundle.js");
            assertThat(server.send("/swagger-ui/swagger-initializer.js", null, null).body())
                    .contains(CONFIG).doesNotContain("petstore.swagger.io");
            assertThat(server.send("/swagger-ui/swagger-ui-bundle.js", null, null).statusCode()).isEqualTo(200);
            assertThat(server.send("/webjars/swagger-ui/5.36.0/index.html", null, null).statusCode()).isEqualTo(404);
            assertThat(server.send("/webjars/swagger-ui/index.html", null, null).statusCode()).isEqualTo(404);
            assertThat(server.send("/", null, null).body()).contains("JJS Payments", "checkout.js");
            assertThat(server.send("/checkout.js", null, null).statusCode()).isEqualTo(200);
        }
    }

    private void verifyContract(TestServer server, JsonNode spec) throws Exception {
        var paths = spec.path("paths");
        var schemas = spec.at("/components/schemas");
        assertThat(schemas.propertyNames()).containsExactlyInAnyOrder(
                "View", "Event", "ErrorBody", "Checkout", "Confirm", "Cancel");
        assertThat(schemas.at("/Confirm/required").toString()).contains("orderId", "amount", "paymentKey");
        assertThat(schemas.at("/Confirm/properties/amount/const").asInt()).isEqualTo(10000);
        assertThat(schemas.at("/Checkout/properties/clientKey/type").asString()).isEqualTo("null");
        assertThat(schemas.at("/View/properties/events/anyOf/1/type").asString()).isEqualTo("null");
        assertThat(schemas.at("/Event/properties/previousStatus/anyOf/1/type").asString()).isEqualTo("null");
        var checkout = server.get("/api/checkout");
        assertThat(checkout.path("clientKey").isNull()).isTrue();
        assertFields(schemas.path("Checkout"), checkout);
        var created = server.post(PAYMENTS, 201);
        String path = created.get("lookupUrl").asString();
        assertFields(schemas.path("View"), created);
        var detail = server.get(path);
        assertFields(schemas.path("View"), detail);
        assertFields(schemas.path("Event"), detail.at("/events/0"));
        assertThat(paths.path(PAYMENTS).at("/post/responses").propertyNames()).containsExactlyInAnyOrder("201", "503");
        assertThat(paths.path(DETAIL).at("/get/responses").propertyNames()).containsExactlyInAnyOrder("200", "400", "404", "503");
        for (String route : List.of(CONFIRM, CANCEL, RECONCILE)) {
            var responses = paths.path(route).at("/post/responses");
            assertThat(responses.propertyNames()).as(route).containsExactlyInAnyOrder("200", "202", "400", "404", "409", "503");
            assertThat(responses.at("/202/content/application~1json/schema/$ref").asString()).endsWith("/View");
            assertThat(responses.at("/409/content/application~1json/schema/$ref").asString()).endsWith("/ErrorBody");
        }
        assertThat(schemas.at("/Confirm/properties").propertyNames()).containsExactlyInAnyOrder("orderId", "amount", "paymentKey");
        assertThat(paths.path(CONFIRM).at("/post/requestBody/content/application~1json/schema/$ref").asString())
                .endsWith("/Confirm");
        assertThat(paths.path(CANCEL).at("/post/requestBody/content/application~1json/schema/$ref").asString())
                .endsWith("/Cancel");
        assertThat(schemas.at("/Cancel/additionalProperties").isBoolean()).isTrue();
        assertThat(schemas.at("/Cancel/additionalProperties").asBoolean()).isFalse();
        var invalid = server.request(CONFIRM, "{}", 400);
        assertFields(schemas.path("ErrorBody"), invalid);
        assertThat(invalid.get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(server.post(path + "/reconcile", 409).get("code").asString()).isEqualTo("PAYMENT_CONFLICT");
        server.request(PAYMENTS + "/" + UUID.randomUUID(), null, 404);
        var body = JSON.createObjectNode().put("orderId", created.path("orderId").asString())
                .put("amount", 10000).put("paymentKey", UUID.randomUUID().toString());
        assertThat(server.request(CONFIRM, body.toString(), 202).path("status").asString()).isEqualTo("UNKNOWN");
        assertThat(server.post(path + "/reconcile", 200).path("status").asString()).isEqualTo("PAID");
        assertThat(server.request(CONFIRM, body.toString(), 200).path("status").asString()).isEqualTo("PAID");
        assertThat(server.request(path + "/cancel", "{\"cancelReason\":\"mock\"}", 200)
                .path("status").asString()).isEqualTo("CANCELED");
    }

    private void assertFields(JsonNode schema, JsonNode actual) {
        assertThat(schema.path("properties").propertyNames()).containsExactlyInAnyOrderElementsOf(actual.propertyNames());
    }
}
