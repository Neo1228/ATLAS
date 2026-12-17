package com.atlas.order.subscription;

import static com.atlas.order.exception.SubscriptionException.Code.CONFLICT;
import static com.atlas.order.subscription.SubscriptionRows.DUE;
import static com.atlas.order.subscription.SubscriptionRows.PERIOD;
import static com.atlas.order.subscription.SubscriptionRows.START;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.order.dto.response.SubscriptionResponse;
import com.atlas.order.exception.SubscriptionException;
import com.atlas.order.model.SubscriptionInvoiceStatus;
import com.atlas.order.service.SubscriptionService;
import com.atlas.order.service.SubscriptionTransitionObserver;
import com.atlas.support.SharedPostgresContainer;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** EXP-226. 일시정지·해지·청구 결과를 같은 구독의 커밋 순서와 대조한다. */
@Testcontainers
@SpringBootTest(properties = {"atlas.subscription.strict-transitions=true", "atlas.subscription.billing.enabled=false"})
@Import(SubscriptionRaceIntegrationTest.ClockConfiguration.class)
class SubscriptionRaceIntegrationTest {
    private static final String BUYER = "race-fixture";

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("atlas.subscription.strict-transitions", SubscriptionRaceMeasurement::strict);
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "10");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "500");
        registry.add("spring.datasource.hikari.connection-init-sql",
                () -> "SET lock_timeout TO '5s'; SET statement_timeout TO '30s'");
        registry.add("atlas.payment.recovery.worker.enabled", () -> "false");
    }

    @Autowired private SubscriptionService service;
    @Autowired private JdbcTemplate jdbc;
    @PersistenceContext private EntityManager entityManager;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private AdjustableClock clock;
    @Autowired private SubscriptionRaceMeasurement.Acquisitions acquisitions;
    private TransactionTemplate tx;
    private SubscriptionRows rows;
    private SubscriptionRaceHarness races;

    @BeforeEach
    void setUp() {
        clock.set(DUE);
        tx = new TransactionTemplate(transactions);
        rows = new SubscriptionRows(jdbc);
        races = new SubscriptionRaceHarness(tx, jdbc, entityManager, POSTGRES);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo(POSTGRES.getDatabaseName());
    }

    @Test
    void theDueMicrosecondBelongsToExactlyOneBillingWorker() throws Exception {
        UUID id = rows.create(BUYER, START);
        clock.set(DUE.minusNanos(1_000));
        assertThat(service.generateDueInvoices(1)).isZero();
        clock.set(DUE);
        var both = races.simultaneous(() -> service.generateDueInvoices(1), () -> service.generateDueInvoices(1));
        assertThat(List.of(both.first(), both.second())).containsExactlyInAnyOrder(1, 0);
        clock.set(DUE.plusNanos(1_000));
        assertThat(service.generateDueInvoices(1)).isZero();
        assertThat(rows.issued(id)).isOne();
        assertThat(nextBilling(id)).isEqualTo(DUE.plus(PERIOD));
        var invoice = service.listInvoices(BUYER, id).items().getFirst();
        assertThat(invoice.periodStart()).isEqualTo(START);
        assertThat(invoice.periodEnd()).isEqualTo(DUE);
        assertThat(invoice.amountWon()).isEqualTo(78_000);
        for (int n = 1; n <= 3; n++) {
            var result = fail(invoice.invoiceId(), "attempt-" + n);
            assertThat(result.attemptCount()).isEqualTo(n);
            assertThat(result.status()).isEqualTo(n == 3 ? SubscriptionInvoiceStatus.FAILED : SubscriptionInvoiceStatus.OPEN);
            assertThat(result.nextAttemptAt()).isEqualTo(n == 3 ? null : clock.instant().plus(Duration.ofDays(1)));
            assertThat(rows.status(id)).isEqualTo(n == 3 ? "PAST_DUE" : "ACTIVE");
        }
    }

    @Test
    void lateThirdFailureCannotReopenCancelledOrPausedSubscriptions() {
        for (boolean cancel : List.of(true, false)) {
            UUID id = rows.create(BUYER, START);
            UUID invoice = afterTwoFailures(id);
            if (cancel) service.cancel(BUYER, id);
            else service.pause(BUYER, id);
            fail(invoice, "third");
            assertThat(rows.status(id)).isEqualTo(cancel ? "CANCELLED" : "PAUSED");
            assertThat(rows.failures(id)).isEqualTo(3);
            assertThat(nextBilling(id)).isEqualTo(DUE);
            assertThat(service.generateDueInvoices(100)).isZero();
            assertThat(rows.issued(id)).isOne();
            conflict(() -> service.resume(BUYER, id));
            service.cancel(BUYER, id);
            assertThat(rows.status(id)).isEqualTo("CANCELLED");
        }
    }

    @Test
    void cancellationAndSkipCannotEraseOrDuplicateAnIssuedPeriod() throws Exception {
        for (boolean skip : List.of(false, true)) {
            for (boolean buyerFirst : List.of(false, true)) {
                buyerAndBilling(skip, buyerFirst);
            }
        }
    }

    private SubscriptionRaceHarness.Results buyerAndBilling(boolean skip, boolean buyerFirst) throws Exception {
        UUID id = rows.create(BUYER, START);
        Supplier<?> buyer = () -> skip ? service.skipNext(BUYER, id, START) : service.cancel(BUYER, id);
        Supplier<?> billing = () -> service.generateDueInvoices(1);
        var result = buyerFirst ? races.ordered(buyer, billing) : races.ordered(billing, buyer);
        assertThat(buyerFirst ? result.second() : result.first()).isEqualTo(buyerFirst ? 0 : 1);
        if (!buyerFirst && skip) assertThat(result.second()).isEqualTo(CONFLICT);
        if (skip) conflict(() -> service.skipNext(BUYER, id, START));
        assertThat(rows.issued(id)).isEqualTo(buyerFirst ? 0 : 1);
        assertThat(rows.status(id)).isEqualTo(skip ? "ACTIVE" : "CANCELLED");
        assertThat(nextBilling(id)).isEqualTo(buyerFirst && !skip ? DUE : DUE.plus(PERIOD));
        return result;
    }

    @Test
    void oneTerminalResultWinsAndTheLoserCannotReserveItsKey() throws Exception {
        terminalRace(true);
        terminalRace(false);
    }

    private SubscriptionRaceHarness.Results terminalRace(boolean paidFirst) throws Exception {
        UUID id = rows.create(BUYER, DUE);
        UUID invoice = afterTwoFailures(id);
        Supplier<?> paid = () -> service.markInvoicePaid(invoice, "paid");
        Supplier<?> failed = () -> fail(invoice, "third");
        var result = paidFirst ? races.ordered(paid, failed) : races.ordered(failed, paid);
        assertThat(result.second()).isEqualTo(CONFLICT);
        assertThat(rows.attempts(invoice)).isEqualTo(3);
        assertThat(rows.status(id)).isEqualTo(paidFirst ? "ACTIVE" : "PAST_DUE");
        var current = service.listInvoices(BUYER, id).items().getFirst();
        assertThat(current.status()).isEqualTo(paidFirst ? SubscriptionInvoiceStatus.PAID : SubscriptionInvoiceStatus.FAILED);
        assertThat(current.attemptCount()).isEqualTo(paidFirst ? 2 : 3);
        assertThat(result.first()).isEqualTo(current);
        return result;
    }

    @Test
    void sameKeyReplaysTheOriginalResponseEvenAfterLaterResults() throws Exception {
        UUID id = rows.create(BUYER, DUE);
        UUID invoice = rows.open(id, 1);
        clock.set(DUE.plusNanos(123_456_789));
        var both = races.simultaneous(() -> fail(invoice, "one"), () -> fail(invoice, "one"));
        assertThat(both.first()).isEqualTo(both.second());
        assertThat(rows.attempts(invoice)).isOne();
        clock.set(DUE.plus(Duration.ofDays(1)));
        fail(invoice, "two");
        assertThat(fail(invoice, "one")).isEqualTo(both.first());
        assertThat(rows.failures(id)).isEqualTo(2);
        conflict(() -> service.markInvoicePaid(invoice, "one"));
        conflict(() -> service.recordInvoiceFailure(invoice, "DIFFERENT", "one"));
        fail(invoice, "three");
        assertThat(fail(invoice, "one")).isEqualTo(both.first());
        assertThat(rows.attempts(invoice)).isEqualTo(3);
        assertThat(rows.status(id)).isEqualTo("PAST_DUE");
    }

    private UUID afterTwoFailures(UUID id) {
        UUID invoice = rows.open(id, 1);
        fail(invoice, "first");
        fail(invoice, "second");
        return invoice;
    }

    private SubscriptionResponse.Invoice fail(UUID invoice, String key) {
        return service.recordInvoiceFailure(invoice, "DECLINED", key);
    }

    private Instant nextBilling(UUID id) {
        return jdbc.queryForObject("SELECT next_billing_at FROM subscription WHERE subscription_id = ?",
                Timestamp.class, id).toInstant();
    }

    private static void conflict(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(SubscriptionException.class,
                error -> assertThat(error.code()).isEqualTo(CONFLICT));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ATLAS_RACE_1341_OUT", matches = ".+")
    void measureOrderedRacesAndContention() throws Exception {
        new SubscriptionRaceMeasurement(jdbc, service, races, POSTGRES, acquisitions).run();
    }

    @TestConfiguration
    static class ClockConfiguration {
        @Bean
        @Primary
        SubscriptionRaceMeasurement.Acquisitions acquisitions(
                @Qualifier("subscriptionTransitionMetrics") SubscriptionTransitionObserver observer) {
            return new SubscriptionRaceMeasurement.Acquisitions(observer);
        }

        @Bean
        @Primary
        AdjustableClock adjustableClock() {
            return new AdjustableClock();
        }
    }

    static final class AdjustableClock extends Clock {
        private final AtomicReference<Instant> current = new AtomicReference<>(DUE);

        void set(Instant instant) { current.set(instant); }
        @Override public Instant instant() { return current.get(); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
    }
}
