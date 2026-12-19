package dev.jjs.payment;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;

import static dev.jjs.payment.Payment.Status.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaymentReconcileRaceTest {
    private EmbeddedPostgres postgres;
    private ConfigurableApplicationContext context;
    private JdbcClient db;
    private PaymentStore store;
    private PaymentService service;

    @BeforeAll
    void start() throws Exception {
        postgres = Demo.database();
        db = JdbcClient.create(postgres.getPostgresDatabase());
        context = SpringApplication.run(PaymentApplication.class,
                "--spring.main.web-application-type=none", "--spring.profiles.active=mock",
                "--spring.datasource.url=" + Demo.url(postgres), "--spring.datasource.username=postgres",
                "--spring.datasource.password=", "--payments.mock.lose-confirm-response=true",
                "--payments.mock.lose-cancel-response=true");
        store = context.getBean(PaymentStore.class);
        service = context.getBean(PaymentService.class);
    }

    @AfterAll
    void stop() throws Exception {
        try (var cluster = postgres; var app = context) {}
    }

    private Payment lost(Payment.Operation operation) {
        var order = service.create(UUID.randomUUID());
        var approval = service.confirm(order.orderId(), UUID.randomUUID().toString(), 10000, UUID.randomUUID());
        assertThat(approval.status()).isEqualTo(UNKNOWN);
        if (operation == Payment.Operation.CONFIRM) return approval;
        assertThat(service.reconcile(order.id(), UUID.randomUUID()).status()).isEqualTo(PAID);
        var cancel = service.cancel(order.id(), "test", UUID.randomUUID());
        assertThat(cancel.status()).isEqualTo(UNKNOWN);
        return cancel;
    }

    // Both callers have read the same local version before either can write a result.
    private static class HeldLookup extends MockPaymentGateway {
        final CountDownLatch captured = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        HeldLookup(JdbcClient db) { super(db, false, false); }

        @Override
        public Result lookup(String key, UUID operationId) {
            var snapshot = super.lookup(key, operationId);
            captured.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Lookup release timed out");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return snapshot;
        }
    }

    private PaymentService with(HeldLookup gate) {
        return new PaymentService(store, gate, Clock.systemUTC(), Duration.ofSeconds(90));
    }

    @ParameterizedTest
    @EnumSource(Payment.Operation.class)
    void simultaneousFinalLookupsAppendOneEvent(Payment.Operation operation) throws Exception {
        var lost = lost(operation);
        var terminal = operation == Payment.Operation.CONFIRM ? PAID : CANCELED;
        if (operation == Payment.Operation.CANCEL) {
            // Consume the mock's one stale snapshot so both competing reads observe the final result.
            assertThat(service.reconcile(lost.id(), UUID.randomUUID()).status()).isEqualTo(UNKNOWN);
        }
        var before = store.byId(lost.id());
        var first = new HeldLookup(db);
        var second = new HeldLookup(db);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> with(first).reconcile(lost.id(), UUID.randomUUID()));
            var b = pool.submit(() -> with(second).reconcile(lost.id(), UUID.randomUUID()));
            assertThat(first.captured.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(second.captured.await(5, TimeUnit.SECONDS)).isTrue();
            first.release.countDown();
            second.release.countDown();
            assertThat(a.get(5, TimeUnit.SECONDS).status()).isEqualTo(terminal);
            assertThat(b.get(5, TimeUnit.SECONDS).status()).isEqualTo(terminal);
            assertThat(store.byId(lost.id()).version()).isEqualTo(before.version() + 1);
            assertSingleFinal(lost, terminal, operation == Payment.Operation.CONFIRM ? 2 : 3);
        } finally {
            pool.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void confirmedCancellationSurvivesEitherReplyOrder(boolean pendingFirst) throws Exception {
        var lost = lost(Payment.Operation.CANCEL);
        var stale = new HeldLookup(db);
        var confirmed = new HeldLookup(db);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> with(stale).reconcile(lost.id(), UUID.randomUUID()));
            assertThat(stale.captured.await(5, TimeUnit.SECONDS)).isTrue();
            var b = pool.submit(() -> with(confirmed).reconcile(lost.id(), UUID.randomUUID()));
            assertThat(confirmed.captured.await(5, TimeUnit.SECONDS)).isTrue();
            (pendingFirst ? stale : confirmed).release.countDown();
            assertThat((pendingFirst ? a : b).get(5, TimeUnit.SECONDS).status())
                    .isEqualTo(pendingFirst ? UNKNOWN : CANCELED);
            (pendingFirst ? confirmed : stale).release.countDown();
            assertThat((pendingFirst ? b : a).get(5, TimeUnit.SECONDS).status()).isEqualTo(CANCELED);
            assertSingleFinal(lost, CANCELED, 2);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void verifiedLookupSurvivesTwoVersionChangesAndALatePendingReply() throws Exception {
        var lost = lost(Payment.Operation.CONFIRM);
        var verified = new HeldLookup(db);
        var stale = new HeldLookup(db);
        var pool = Executors.newFixedThreadPool(3);
        try (var lock = postgres.getPostgresDatabase().getConnection()) {
            var finalResult = pool.submit(() -> with(verified).reconcile(lost.id(), UUID.randomUUID()));
            assertThat(verified.captured.await(5, TimeUnit.SECONDS)).isTrue();
            // Simulate lagging snapshots for the next three lookups.
            db.sql("UPDATE mock_pg.approvals SET status = 'IN_PROGRESS' WHERE operation_id = ?")
                    .param(lost.operationId()).update();
            var late = pool.submit(() -> with(stale).reconcile(lost.id(), UUID.randomUUID()));
            assertThat(stale.captured.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(service.reconcile(lost.id(), UUID.randomUUID()).status()).isEqualTo(UNKNOWN);

            // Freeze the second pending transaction between its row update and event insert.
            lock.setAutoCommit(false);
            lock.createStatement().execute("LOCK TABLE payment_mock.payment_events IN SHARE MODE");
            var pending = pool.submit(() -> service.reconcile(lost.id(), UUID.randomUUID()));
            awaitBlockedWrites(1);
            db.sql("UPDATE mock_pg.approvals SET status = 'DONE' WHERE operation_id = ?")
                    .param(lost.operationId()).update();
            verified.release.countDown();
            awaitBlockedWrites(2);
            lock.commit();
            assertThat(pending.get(5, TimeUnit.SECONDS).status()).isEqualTo(UNKNOWN);
            assertThat(finalResult.get(5, TimeUnit.SECONDS).status()).isEqualTo(PAID);
            stale.release.countDown();
            assertThat(late.get(5, TimeUnit.SECONDS).status()).isEqualTo(PAID);
            assertSingleFinal(lost, PAID, 4);
            assertThat(store.detail(lost.id()).events()).extracting(Payment.Event::resultCode)
                    .containsExactly("CREATED", "CLAIMED", "RESPONSE_LOST", "PG_PENDING", "PG_PENDING", "APPROVED");
        } finally {
            pool.shutdownNow();
        }
    }

    private void awaitBlockedWrites(int count) {
        await().atMost(5, TimeUnit.SECONDS).until(() -> db.sql("""
                SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()
                AND wait_event_type = 'Lock' AND cardinality(pg_blocking_pids(pid)) > 0
                """).query(Integer.class).single() == count);
    }

    @Test
    void originalApprovalIsStillConclusiveAfterAnEarlyNotFound() {
        var order = service.create(UUID.randomUUID());
        var delayed = new MockPaymentGateway(db, false, false) {
            @Override
            public Result confirm(Approval approval) {
                assertThat(service.reconcile(order.id(), UUID.randomUUID()).status()).isEqualTo(UNKNOWN);
                return super.confirm(approval);
            }
        };
        var caller = new PaymentService(store, delayed, Clock.offset(Clock.systemUTC(), Duration.ofMinutes(-2)),
                Duration.ofSeconds(90));
        var reply = caller.confirm(order.orderId(), UUID.randomUUID().toString(), 10000, UUID.randomUUID());
        assertThat(reply.status()).isEqualTo(PAID);
        assertThat(store.detail(order.id()).events()).extracting(Payment.Event::resultCode)
                .containsExactly("CREATED", "CLAIMED", "NOT_FOUND", "APPROVED");
        assertThat(db.sql("SELECT operation FROM mock_pg.requests WHERE operation_id = ? ORDER BY id")
                .param(reply.operationId()).query(String.class).list()).containsExactly("LOOKUP", "CONFIRM");
    }

    @Test
    void lateRejectionDoesNotResolveANewerPendingCancellation() throws Exception {
        var approval = lost(Payment.Operation.CONFIRM);
        var id = approval.id();
        service.reconcile(id, UUID.randomUUID());
        db.sql("UPDATE mock_pg.approvals SET reject_cancel = true WHERE operation_id = ?")
                .param(approval.operationId()).update();
        var rejected = service.cancel(id, "first", UUID.randomUUID());
        var delayed = new HeldLookup(db);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var late = worker.submit(() -> with(delayed).reconcile(id, UUID.randomUUID()));
            assertThat(delayed.captured.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(service.reconcile(id, UUID.randomUUID()).status()).isEqualTo(PAID);
            db.sql("UPDATE mock_pg.approvals SET reject_cancel = false WHERE operation_id = ?")
                    .param(approval.operationId()).update();
            var second = service.cancel(id, "second", UUID.randomUUID());
            assertThat(second.operationId()).isNotEqualTo(rejected.operationId());
            assertThat(second.status()).isEqualTo(UNKNOWN);
            delayed.release.countDown();
            assertThat(late.get(5, TimeUnit.SECONDS).status()).isEqualTo(UNKNOWN);
            assertThat(store.byId(id).version()).isEqualTo(second.version());
            assertThat(service.reconcile(id, UUID.randomUUID()).status()).isEqualTo(UNKNOWN);
            assertThat(service.reconcile(id, UUID.randomUUID()).status()).isEqualTo(CANCELED);
            assertSingleFinal(second, CANCELED, 2);
        } finally {
            worker.shutdownNow();
        }
    }

    private void assertSingleFinal(Payment lost, Payment.Status terminal, int lookups) {
        var detail = store.detail(lost.id());
        assertThat(detail.payment().status()).isEqualTo(terminal);
        assertThat(detail.events()).filteredOn(event -> event.nextStatus() == terminal)
                .singleElement().satisfies(event -> {
                    assertThat(event.operation()).isEqualTo("RECONCILE");
                    assertThat(event.operationId()).isEqualTo(lost.operationId());
                });
        assertThat(db.sql("SELECT operation FROM mock_pg.requests WHERE operation_id = ? ORDER BY id")
                .param(lost.operationId()).query(String.class).list())
                .hasSize(lookups + 1).startsWith(lost.operation().name())
                .containsOnlyOnce(lost.operation().name()).containsOnly(lost.operation().name(), "LOOKUP");
    }
}
