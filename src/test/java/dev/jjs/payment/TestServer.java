package dev.jjs.payment;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

// A separate JVM lets the test discard all application memory without restarting the PG ledger.
final class TestServer implements AutoCloseable {
    private static final Pattern PORT = Pattern.compile("Tomcat started on port (\\d+)");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newHttpClient();
    private final Process process;
    private final String base;

    TestServer(EmbeddedPostgres postgres, Path log, boolean loseResponse) throws Exception {
        this(postgres, log, loseResponse, false);
    }

    TestServer(EmbeddedPostgres postgres, Path log, boolean loseResponse, boolean loseCancel) throws Exception {
        this(postgres, log, loseResponse, loseCancel, "mock");
    }

    TestServer(EmbeddedPostgres postgres, Path log, boolean loseResponse, boolean loseCancel, String profile, String... options)
            throws Exception {
        this(postgres, log, loseResponse, loseCancel, profile, List.of("-jar", System.getProperty("payment.jar")), options);
    }

    static TestServer sharedDatabase(EmbeddedPostgres pg, Path log, String profile) throws Exception {
        var classes = Path.of(SharedDatabaseApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return new TestServer(pg, log, false, false, profile, List.of(
                "-Dloader.path=" + classes, "-Dloader.main=" + SharedDatabaseApplication.class.getName(),
                "-cp", System.getProperty("payment.jar"), "org.springframework.boot.loader.launch.PropertiesLauncher"),
                "--spring.datasource.url=" + Demo.url(pg, "postgres"), "--spring.datasource.username=postgres");
    }

    static TestServer pauseAfterClaim(EmbeddedPostgres postgres, Path log) throws Exception {
        var classes = Path.of(ClaimPauseApplication.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return new TestServer(postgres, log, false, false, "mock", List.of(
                "-Dloader.path=" + classes, "-Dloader.main=" + ClaimPauseApplication.class.getName(),
                "-cp", System.getProperty("payment.jar"), "org.springframework.boot.loader.launch.PropertiesLauncher"));
    }

    private TestServer(EmbeddedPostgres postgres, Path log, boolean loseResponse, boolean loseCancel,
                       String profile, List<String> launcher, String... options) throws Exception {
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        builder.command().addAll(launcher);
        builder.command().addAll(List.of("--spring.profiles.active=" + profile,
                "--server.port=0", "--server.address=127.0.0.1", "--spring.output.ansi.enabled=never",
                "--payments.mock.lose-confirm-response=" + loseResponse,
                "--payments.mock.lose-cancel-response=" + loseCancel));
        builder.command().addAll(List.of(options));
        builder.redirectErrorStream(true).redirectOutput(log.toFile());
        var env = builder.environment();
        env.keySet().removeIf(name -> name.startsWith("JJS_") || name.startsWith("TOSS_")
                || name.startsWith("SPRING_") || name.startsWith("PAYMENTS_"));
        // Both profiles and stale legacy variables coexist, just as in a developer shell.
        env.put("JJS_MOCK_DB_URL", Demo.url(postgres, "jjs_payment_mock"));
        env.put("JJS_MOCK_DB_PASSWORD", java.util.UUID.randomUUID().toString());
        env.put("JJS_TOSS_TEST_DB_URL", Demo.url(postgres, "jjs_payment_toss_test"));
        env.put("JJS_TOSS_TEST_DB_PASSWORD", java.util.UUID.randomUUID().toString());
        env.put("JJS_TOSS_TEST_CLIENT_KEY", "test_gck_" + java.util.UUID.randomUUID());
        env.put("JJS_TOSS_TEST_SECRET_KEY", "test_gsk_" + java.util.UUID.randomUUID());
        env.put("JJS_DB_URL", Demo.url(postgres, "postgres"));
        env.put("JJS_DB_USER", "postgres");
        env.put("TOSS_CLIENT_KEY", "invalid");
        env.put("TOSS_SECRET_KEY", "invalid");
        process = builder.start();
        try {
            await().atMost(Duration.ofSeconds(60)).until(() -> !process.isAlive() || port(log) != null);
            assertThat(process.isAlive()).as("Startup log: %s", log).isTrue();
            base = "http://127.0.0.1:" + port(log);
        } catch (Exception | AssertionError failure) {
            close();
            throw failure;
        }
    }

    private String port(Path log) throws IOException {
        var match = PORT.matcher(Files.readString(log, java.nio.charset.StandardCharsets.ISO_8859_1));
        return match.find() ? match.group(1) : null;
    }

    JsonNode post(String path, int status) throws Exception {
        return request(path, "", status);
    }

    JsonNode get(String path) throws Exception {
        return request(path, null, 200);
    }

    JsonNode request(String path, String body, int... statuses) throws Exception {
        var response = send(path, body, null);
        assertThat(statuses).as("%s %s %s", path, response.statusCode(), response.body()).contains(response.statusCode());
        var json = JSON.readTree(response.body());
        assertThat(json.has("paymentKey")).isFalse();
        if (response.statusCode() >= 400) {
            assertThat(json.get("traceId").asString()).isEqualTo(response.headers().firstValue("X-Trace-Id").orElseThrow());
        }
        return json;
    }

    HttpResponse<String> send(String path, String body, String authorization) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20));
        if (authorization != null) builder.header("Authorization", authorization);
        if (body != null) {
            builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Override
    public void close() throws InterruptedException {
        process.destroyForcibly();
        assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
    }
}
