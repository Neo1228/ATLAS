package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.atlas.application.service.SubscriptionBillingScheduler;
import com.atlas.payment.dto.response.PaymentResponse;
import com.atlas.payment.model.PaymentState;
import com.atlas.payment.service.PaymentService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 검출기와 복구의 양성 대조. A/B 지연 표본에 합산하지 않는다. */
@EnabledIfEnvironmentVariable(named = "BILLING_CONTROLS", matches = "1")
@Testcontainers
@SpringBootTest
@Timeout(60)
class BillingRecoveryControlsIntegrationTest extends BillingRecoveryFixtures {
    @Container static final PostgreSQLContainer POSTGRES = dedicatedDatabase();
    @MockitoSpyBean private PaymentService paymentProbe;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        configure(registry, POSTGRES);
    }

    @Test
    void oneBadInsertRollsBackEveryPeriodAndAReplayAdvancesOnlyOnce() {
        UUID plan = plan();
        UUID first = subscribe(plan, "ACTIVE");
        UUID second = subscribe(plan, "ACTIVE");
        Instant d = dueNow();
        due(first, d.minusSeconds(1));
        due(second, d);
        Logger logger = (Logger) LoggerFactory.getLogger(SubscriptionBillingScheduler.class);
        ListAppender<ILoggingEvent> log = new ListAppender<>();
        log.start();
        logger.addAppender(log);
        try {
            // UUID는 이 시험이 생성한 값이며 다른 데이터베이스에는 연결하지 않는다.
            jdbc.execute("ALTER TABLE subscription_invoice ADD CONSTRAINT billing_reject_one "
                    + "CHECK (subscription_id <> '" + second + "'::uuid) NOT VALID");
            try {
                billing.billDue();
                assertThat(log.list).anyMatch(event -> event.getLevel() == Level.WARN
                        && event.getMessage().contains("Subscription billing failed"));
                assertThat(count("SELECT count(*) FROM subscription_invoice WHERE subscription_id IN (?,?)",
                        first, second)).isZero();
                assertThat(count("""
                        SELECT count(*) FROM subscription
                        WHERE (subscription_id=? AND next_billing_at=?) OR (subscription_id=? AND next_billing_at=?)
                        """, first, Timestamp.from(d.minusSeconds(1)), second, Timestamp.from(d))).isEqualTo(2);
            } finally {
                jdbc.execute("ALTER TABLE subscription_invoice DROP CONSTRAINT billing_reject_one");
            }
        } finally {
            logger.detachAppender(log);
            log.stop();
        }
        billing.billDue();
        assertAdvanced(first, d.minusSeconds(1));
        assertAdvanced(second, d);
        // 과거 기간 행은 이미 있지만 구독만 전진 전인 상태.
        due(second, d);
        assertThat(subscriptions.generateDueInvoices(50)).isOne();
        assertAdvanced(second, d);
    }

    @Test
    void aBlockedSecondBillingSeesOnlyTheCommittedPeriodEvenWhenItsTransactionStartedFirst() throws Exception {
        for (boolean reversed : List.of(false, true)) {
            UUID id = subscribe(plan(), "ACTIVE");
            Instant d = dueNow();
            due(id, d);
            var tx = new TransactionTemplate(transactions);
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch commit = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(2)) {
                Future<Integer> waiter = executor.submit(() -> {
                    if (!reversed) await(locked);
                    return tx.execute(status -> {
                        jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                        entered.countDown();
                        await(locked);
                        return subscriptions.generateDueInvoices(50);
                    });
                });
                Future<Integer> writer = executor.submit(() -> {
                    if (reversed) await(entered);
                    return tx.execute(status -> {
                        int handled = subscriptions.generateDueInvoices(50);
                        locked.countDown();
                        await(commit);
                        return handled;
                    });
                });
                try {
                    await(locked);
                    until(() -> blockedSessions() > 0);
                    assertThat(pool().getHikariPoolMXBean().getThreadsAwaitingConnection()).isZero();
                    assertThat(waiter.isDone()).isFalse();
                } finally {
                    commit.countDown();
                }
                assertThat(writer.get(10, TimeUnit.SECONDS)).isOne();
                assertThat(waiter.get(10, TimeUnit.SECONDS)).isZero();
            }
            assertAdvanced(id, d);
        }
    }

    @Test
    void connectionExhaustionShowsPendingWithoutDatabaseLocksAndTheNextTickCanRecover() throws Exception {
        UUID id = subscribe(plan(), "ACTIVE");
        Instant d = dueNow();
        due(id, d);
        var mx = pool().getHikariPoolMXBean();
        List<Connection> held = new ArrayList<>();
        try (var observer = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                var executor = Executors.newSingleThreadExecutor()) {
            try {
                for (int i = 0; i < 10; i++) held.add(dataSource.getConnection());
                var first = executor.submit(billing::billDue);
                until(() -> mx.getThreadsAwaitingConnection() > 0);
                try (var statement = observer.createStatement();
                        var result = statement.executeQuery(LOCKS)) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getInt(1)).isZero();
                }
                first.get(5, TimeUnit.SECONDS);
            } finally {
                for (Connection connection : held) connection.close();
            }
        }
        assertThat(count("SELECT count(*) FROM subscription_invoice WHERE subscription_id=?", id)).isZero();
        billing.billDue();
        assertAdvanced(id, d);
    }

    @Test
    void timeoutDoesNotReleaseOrCaptureBeforeARealLookupResolvesTheSameAttempt(TestReporter reporter) throws Exception {
        Approval a = parked();
        stageExpired(a);
        // DB에서 재개한 기한이 JVM 시계에서도 지났도록 시험용 경계만 앞당긴다.
        Instant jvmPast = Instant.now().minusSeconds(1);
        if (payments.findCheckout(a.checkout()).approvalExpiresAt().isAfter(jvmPast)) {
            expire(a, jvmPast);
        }
        delayNextOrderLookup(a.providerId(), Duration.ofSeconds(12));
        AtomicBoolean sawUnknown = new AtomicBoolean();
        doAnswer(invocation -> {
            PaymentResponse result = (PaymentResponse) invocation.callRealMethod();
            if (sawUnknown.compareAndSet(false, true)) {
                assertThat(result.state()).isEqualTo(PaymentState.UNKNOWN);
                assertThat(result.attemptId()).isEqualTo(a.attempt());
                assertThat(inventory.find(a.seller(), a.sku()).reserved()).isOne();
                assertThat(captureRequestCount()).isZero();
                assertThat(jobStatus(a.attempt())).isEqualTo("PENDING");
                reporter.publishEntry("uncertain", jdbc.queryForMap("""
                        SELECT status, attempt_count, available_at FROM payment_recovery_job
                        WHERE payment_attempt_id=?
                        """, a.attempt()).toString());
            }
            return result;
        }).when(paymentProbe).resolveExpiredApproval(eq(a.attempt()), anyString());
        long start = System.nanoTime();
        recoveryWorker.poll();
        assertThat(System.nanoTime() - start).isGreaterThanOrEqualTo(TimeUnit.SECONDS.toNanos(9));
        assertThat(sawUnknown.get()).isTrue();
        assertThat(providerCalls().get(a.route())).isEqualTo(1);
        assertThat(payments.findCheckout(a.checkout()).state()).isEqualTo(PaymentState.UNKNOWN);
        assertThat(inventory.find(a.seller(), a.sku()).reserved()).isOne();
        assertThat(authorizationOrderIds()).doesNotContainValue(a.providerId());

        // 시간 초과 뒤에는 구매자 대기만으로 종료하지 않고, 사업자의 확정 만료를 다음 조회에서 확인한다.
        exposeProviderRecoveryEvidence(a.providerId(), true);
        for (int tick = 0; tick < 5 && !"COMPLETED".equals(jobStatus(a.attempt())); tick++) {
            Thread.sleep(1000);
            recoveryWorker.poll();
        }
        assertThat(allLookupDelaysConsumed()).isTrue();
        assertThat(providerCalls().get(a.route())).isGreaterThanOrEqualTo(2);
        assertThat(payments.findCheckout(a.checkout()).attemptId()).isEqualTo(a.attempt());
        assertThat(payments.findCheckout(a.checkout()).state()).isEqualTo(PaymentState.VOIDED);
        assertThat(jobStatus(a.attempt())).isEqualTo("COMPLETED");
        assertThat(inventory.find(a.seller(), a.sku()).available()).isOne();
        assertThat(captureRequestCount()).isZero();
        assertThat(count("SELECT count(*) FROM settlement_journal")).isZero();
    }

    private static final String LOCKS = """
            SELECT count(*) FROM pg_stat_activity
            WHERE datname=current_database() AND wait_event_type='Lock'
            """;

    private int blockedSessions() {
        return count(LOCKS);
    }

    private static Instant dueNow() {
        return Instant.now().minusSeconds(1).truncatedTo(ChronoUnit.MILLIS);
    }

    private void assertAdvanced(UUID id, Instant d) {
        assertThat(count("SELECT count(*) FROM subscription_invoice WHERE subscription_id=?", id)).isOne();
        assertThat(count("""
                SELECT count(*) FROM subscription s JOIN subscription_invoice i
                ON i.subscription_id=s.subscription_id
                WHERE s.subscription_id=? AND s.current_period_start=? AND s.current_period_end=?
                AND s.next_billing_at=s.current_period_end AND i.period_start=? AND i.period_end=?
                AND i.amount_won=78000 AND i.status='OPEN' AND i.attempt_count=0
                """, id, Timestamp.from(d), Timestamp.from(d.plus(PERIOD)),
                Timestamp.from(d.minus(PERIOD)), Timestamp.from(d))).isOne();
    }

    private static void until(BooleanSupplier condition) throws InterruptedException {
        long stop = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < stop) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(5);
        }
        throw new AssertionError("Detector did not see a blocked worker");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError("Missing transaction barrier");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
