package dev.jjs.payment;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import org.springframework.boot.SpringApplication;

public class Demo {
    public static void main(String[] args) throws IOException {
        if (args.length > 1 || (args.length == 1 && !"normal".equals(args[0]))) {
            throw new IllegalArgumentException("Use demo for lost replies or demo --args=normal for immediate replies");
        }
        boolean loseReplies = args.length == 0;
        try (var postgres = database();
             var app = SpringApplication.run(PaymentApplication.class,
                     "--spring.profiles.active=mock", "--server.address=127.0.0.1",
                     "--spring.datasource.url=" + url(postgres),
                     "--spring.datasource.username=postgres", "--spring.datasource.password=",
                     "--payments.mock.lose-confirm-response=" + loseReplies,
                     "--payments.mock.lose-cancel-response=" + loseReplies)) {
            System.out.println("Press Enter to stop the API and temporary database.");
            System.in.read();
        }
    }

    static EmbeddedPostgres database() throws IOException {
        return EmbeddedPostgres.builder()
                .setServerConfig("listen_addresses", "127.0.0.1")
                .setServerConfig("log_error_verbosity", "terse")
                .setLocaleConfig("locale", "C")
                .setLocaleConfig("encoding", "UTF8")
                .start();
    }

    static String url(EmbeddedPostgres postgres) {
        return "jdbc:postgresql://127.0.0.1:" + postgres.getPort() + "/postgres";
    }
}
