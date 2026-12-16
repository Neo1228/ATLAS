package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.payment.dto.response.PaymentRecoveryResponse;
import com.atlas.payment.model.PaymentState;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** DB는 유지하고 실제 Spring 컨텍스트만 닫는다. 두 단계를 반드시 한 클래스로 실행한다. */
@EnabledIfEnvironmentVariable(named = "BILLING_CONTROLS", matches = "1")
@Testcontainers
@SpringBootTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BillingRecoveryRestartIntegrationTest extends BillingRecoveryFixtures {
    @Container static final PostgreSQLContainer POSTGRES = dedicatedDatabase();
    private record Snapshot(Approval approval, PaymentRecoveryResponse.Job claim, UUID subscriber,
                            Instant due, Object oldWorker) { }
    private static final AtomicReference<Snapshot> CRASH = new AtomicReference<>();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        configure(registry, POSTGRES);
    }

    @Test
    @Order(1)
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.AFTER_METHOD)
    void stopAfterTheProviderOutcomeBeforeApplyingItToTheCheckout() {
        UUID id = subscribe(plan(), "ACTIVE");
        Instant d = jdbc.queryForObject("SELECT clock_timestamp() - INTERVAL '1 second'", Timestamp.class)
                .toInstant().truncatedTo(ChronoUnit.MILLIS);
        due(id, d);
        billing.billDue();
        assertThat(count("SELECT count(*) FROM subscription_invoice WHERE subscription_id=?", id)).isOne();
        Approval a = parked();
        stageExpired(a);
        PaymentRecoveryResponse.Job old = claim();
        assertThat(old.operationId()).isEqualTo(a.attempt());
        assertThat(payments.resolveExpiredApproval(a.attempt(), "expired-before-restart").state())
                .isEqualTo(PaymentState.VOIDED);
        assertThat(inventory.find(a.seller(), a.sku()).reserved()).isOne();
        assertThat(count("""
                SELECT count(*) FROM payment_recovery_job WHERE payment_attempt_id=? AND status='PENDING'
                  AND work_stage='APPLY' AND lease_token=?
                """, a.attempt(), old.leaseToken())).isOne();
        CRASH.set(new Snapshot(a, old, id, d, recoveryWorker));
    }

    @Test
    @Order(2)
    void newOwnerRejectsLateCompletionAndReplaysNeitherMoneyNorInvoice() {
        Snapshot state = CRASH.getAndSet(null);
        assertThat(state).isNotNull();
        assertThat(recoveryWorker).isNotSameAs(state.oldWorker());
        Approval a = state.approval();
        assertThat(jdbc.update("""
                UPDATE payment_recovery_job SET lease_until=clock_timestamp()-interval '1 second'
                WHERE payment_attempt_id=? AND lease_token=?
                """, a.attempt(), state.claim().leaseToken())).isOne();
        PaymentRecoveryResponse.Job current = claim();
        assertThat(current.leaseToken()).isNotEqualTo(state.claim().leaseToken());
        assertThat(current.operationId()).isEqualTo(a.attempt());
        // 정상 APPLY 완료 뒤에는 complete가 멱등 true를 돌려준다. 반드시 새 점유 중에 검증한다.
        assertThat(recovery.complete(state.claim())).isFalse();
        assertThat(jobStatus(a.attempt())).isEqualTo("PENDING");
        checkouts.reconcile(a.checkout(), "payment-recovery-" + a.attempt());
        assertThat(recovery.complete(current)).isTrue();
        recoveryWorker.poll();
        billing.billDue();
        assertThat(jobStatus(a.attempt())).isEqualTo("COMPLETED");
        assertThat(inventory.find(a.seller(), a.sku()).available()).isOne();
        assertThat(count("SELECT count(*) FROM buyer_checkout WHERE checkout_id=? AND state='FAILED'",
                a.checkout())).isOne();
        assertThat(count("SELECT count(*) FROM purchase_order WHERE order_id=? AND state='FAILED'", a.order()))
                .isOne();
        assertThat(count("SELECT count(*) FROM subscription_invoice WHERE subscription_id=?", state.subscriber()))
                .isOne();
        assertThat(count("SELECT count(*) FROM subscription WHERE subscription_id=? AND next_billing_at=?",
                state.subscriber(), Timestamp.from(state.due().plus(PERIOD)))).isOne();
        assertThat(count("SELECT count(*) FROM settlement_journal")).isZero();
        assertThat(providerCalls()).isEmpty();
    }

    private PaymentRecoveryResponse.Job claim() {
        var claims = recovery.claimNextDue(1, UUID.randomUUID(), Duration.ofSeconds(60), 202, Duration.ofHours(24));
        assertThat(claims).hasSize(1);
        return claims.getFirst();
    }
}
