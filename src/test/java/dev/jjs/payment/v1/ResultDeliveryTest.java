package dev.jjs.payment.v1;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import static org.assertj.core.api.Assertions.*;

class ResultDeliveryTest {
    @Test void policy() {
        for (int code : new int[]{0,401,429,500,503}) {
            assertThat(ResultDelivery.outcome(code,9)).isEqualTo("READY");
            assertThat(ResultDelivery.outcome(code,10)).isEqualTo("QUARANTINED");
        }
        for (int code : new int[]{200,301,400,403,409})
            assertThat(ResultDelivery.outcome(code,1)).isEqualTo("QUARANTINED");
        for (int code : new int[]{202,204})
            assertThat(ResultDelivery.outcome(code,10)).isEqualTo("DELIVERED");
    }

    @Test void leasesAndRecovery() throws Exception {
        try (var lab = new V1Lab()) {
            V1AccessTest.apply(lab.pg.getDatabase("jjs_v1_owner","jjs_payment_v1"),"/v1-ownership.sql");
            var db = lab.as("jjs_v1_deliverer");
            var sender = new ResultDelivery(db,V1AccessTest.ISSUER,Map.of(),OrderReadVerifier.client());
            assertThatThrownBy(()->db.sql("DELETE FROM payment_v1.result_outbox").update())
                    .isInstanceOf(DataAccessException.class);
            assertThatThrownBy(()->db.sql("SELECT count(*) FROM payment_v1.owners").query(Integer.class).single())
                    .isInstanceOf(DataAccessException.class);
            sender.enqueue();
            assertThat(lab.count("deliveries")).isZero();
            lab.db.sql("""
                INSERT INTO payment_v1.clients
                SELECT gen_random_uuid(),project_id,issuer,'payment-to-game','DELIVERY','game-events','game-ref',true,NULL
                FROM payment_v1.clients WHERE azp='game-web'
                """).update();
            lab.db.sql("""
                INSERT INTO payment_v1.client_scopes SELECT client_id,project_id,issuer,purpose,'payment-events:deliver'
                FROM payment_v1.clients WHERE purpose='DELIVERY'
                """).update();
            lab.db.sql("UPDATE payment_v1.projects SET delivery_enabled=true,revision=revision+1").update();
            sender.enqueue();
            var first = sender.claim().orElseThrow();
            assertThat(sender.claim()).isEmpty();
            assertThat(sender.send(first)).isZero();
            String expire = "UPDATE payment_v1.deliveries SET due_at=now()-interval '1 second'";
            lab.db.sql(expire).update();
            var next = sender.claim().orElseThrow();
            assertThat(next.attempt()).isEqualTo(2);
            assertThat(sender.finish(first,204)).isZero();
            assertThat(sender.finish(next,503)).isOne();
            assertThat(sender.claim()).isEmpty();
            for (int i=3;i<=10;i++) {
                lab.db.sql(expire).update();
                var job = sender.claim().orElseThrow();
                assertThat(job.attempt()).isEqualTo(i);
                if (i<10) sender.finish(job,429);
            }
            lab.db.sql(expire).update();
            sender.enqueue();
            assertThat(sender.claim()).isEmpty();
            assertThat(lab.db.sql("SELECT state FROM payment_v1.deliveries").query(String.class).single())
                    .isEqualTo("QUARANTINED");
            assertThat(lab.count("delivery_history")).isEqualTo(19);
            assertThat(lab.count("result_outbox")).isOne();
            assertThat(lab.count("payment_history")).isEqualTo(4);
        }
    }
}
