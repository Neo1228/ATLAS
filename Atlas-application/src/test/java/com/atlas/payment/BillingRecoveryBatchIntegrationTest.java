package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@EnabledIfEnvironmentVariable(named = "BILLING_BATCH", matches = "49|50|51|250")
@Testcontainers
@SpringBootTest
@Import(BillingRecoveryBatchIntegrationTest.FixedTime.class)
class BillingRecoveryBatchIntegrationTest extends BillingRecoveryFixtures {
    @Container static final PostgreSQLContainer POSTGRES = dedicatedDatabase();
    @Autowired private TestClock clock;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        configure(registry, POSTGRES);
    }

    @Test
    void limitAndPeriodAreIndependentOfTieOrderAtTheExactDueBoundary() {
        int size = Integer.parseInt(System.getenv("BILLING_BATCH"));
        var plan = plan();
        Instant due = clock.instant().plus(PERIOD);
        IntStream.range(0, size).forEach(i -> due(subscribe(plan, "ACTIVE"), due));
        clock.time = due.minusMillis(1);
        assertThat(subscriptions.generateDueInvoices(50)).isZero();
        clock.time = due;
        int sent = 0;
        while (sent < size) {
            int count = subscriptions.generateDueInvoices(50);
            assertThat(count).isEqualTo(Math.min(size - sent, 50));
            sent += count;
            clock.time = due.plusMillis(1);
        }
        assertThat(subscriptions.generateDueInvoices(50)).isZero();
        assertThat(count("SELECT count(*) FROM subscription_invoice")).isEqualTo(size);
        assertThat(count("""
                SELECT count(DISTINCT i.subscription_id) FROM subscription_invoice i JOIN subscription s
                  ON s.subscription_id=i.subscription_id
                 WHERE i.period_start=? AND i.period_end=? AND i.amount_won=78000 AND i.status='OPEN'
                   AND i.attempt_count=0 AND s.current_period_start=? AND s.current_period_end=?
                   AND s.next_billing_at=s.current_period_end AND s.failed_payment_count=0
                """, Timestamp.from(due.minus(PERIOD)), Timestamp.from(due),
                Timestamp.from(due), Timestamp.from(due.plus(PERIOD)))).isEqualTo(size);
        assertThat(providerCalls()).isEmpty();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedTime {
        @Bean @Primary TestClock billingClock() { return new TestClock(); }
    }

    static final class TestClock extends Clock {
        private Instant time = Instant.parse("2026-11-01T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Instant instant() { return time; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(time, zone); }
    }
}
