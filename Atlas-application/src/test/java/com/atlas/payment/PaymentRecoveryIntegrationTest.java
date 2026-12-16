package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.atlas.payment.dto.response.PaymentRecoveryResponse;
import com.atlas.application.exception.ApplicationException.Code;
import com.atlas.application.exception.ApplicationException;
import com.atlas.application.service.PaymentRecoveryOperatorService;
import com.atlas.application.service.ReconciliationFindingService;
import com.atlas.payment.model.PaymentRecoveryJobStatus;
import com.atlas.payment.model.PaymentRecoveryOperationType;
import com.atlas.payment.service.PaymentRecoveryService;
import com.atlas.support.AppendOnlyTestReset;
import com.atlas.support.SharedPostgresContainer;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.springframework.test.web.servlet.MockMvc;

@Testcontainers
@SpringBootTest
@AutoConfigureMockMvc
class PaymentRecoveryIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PaymentRecoveryService recovery;

    @Autowired
    private PaymentRecoveryOperatorService operator;
    @Autowired
    private ReconciliationFindingService findings;
    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.payment.paypal.webhook-retry.worker.enabled", () -> "false");
        properties.add("atlas.payment.recovery.worker.enabled", () -> "false");
        properties.add("atlas.payment.recovery.operator.enabled", () -> "true");
        properties.add("atlas.payment.recovery.operator.username", () -> "recovery-operator");
        properties.add("atlas.payment.recovery.operator.password",
                () -> "local-test-operator-secret-at-least-32-characters");
    }

    @BeforeEach
    void clearRecoveryFixtures() {
        AppendOnlyTestReset.clear(jdbc, "payment_recovery_operator_action");
        jdbc.update("DELETE FROM payment_recovery_job");
        jdbc.update("DELETE FROM payment_refund_operation");
        jdbc.update("DELETE FROM payment_attempt");
        jdbc.update("DELETE FROM reconciliation_finding");
    }

    @Test
    void operatorReviewEndpointRequiresDedicatedBasicAuthentication() throws Exception {
        mockMvc.perform(get("/api/internal/payment/recovery/needs-review"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/internal/payment/recovery/needs-review")
                        .with(httpBasic("recovery-operator", "local-test-operator-secret-at-least-32-characters")))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/internal/payment/recovery/reconciliation-findings")
                        .with(httpBasic("recovery-operator", "local-test-operator-secret-at-least-32-characters")))
                .andExpect(status().isOk());
    }

    @Test
    void reconciliationScannerCreatesAnOpenFindingAndReopensAfterAResolvedDriftIsDetectedAgain() {
        UUID attemptId = createAttempt();
        jdbc.update("UPDATE payment_attempt SET state = 'CAPTURED' WHERE attempt_id = ?", attemptId);

        assertThat(findings.scan()).isPositive();
        var open = findings.list(100, 0).items().stream()
                .filter(item -> item.sourceId().equals(attemptId.toString()))
                .findFirst().orElseThrow();
        assertThat(open.check()).isEqualTo("CAPTURE_WITHOUT_SETTLEMENT_JOURNAL");
        assertThat(open.status()).isEqualTo("OPEN");

        findings.resolve(open.findingId(), "operator-7", "reviewed missing capture journal");
        assertThat(findings.list(100, 0).items().stream()
                .filter(item -> item.findingId().equals(open.findingId()))
                .findFirst().orElseThrow().status()).isEqualTo("RESOLVED");

        findings.scan();
        assertThat(findings.list(100, 0).items().stream()
                .filter(item -> item.findingId().equals(open.findingId()))
                .findFirst().orElseThrow().status()).isEqualTo("OPEN");
    }

    @Test
    void subscriptionInvoiceOperatorRouteRequiresDedicatedAuthentication() throws Exception {
        mockMvc.perform(post("/api/internal/payment/recovery/subscription-invoices/{invoiceId}/paid",
                        UUID.randomUUID()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void onlyOneConcurrentWorkerClaimsAnOperationAndExpiredLeaseFencesStaleCompletion() throws Exception {
        UUID attemptId = createAttempt();
        recovery.enqueueAttempt(attemptId, Duration.ZERO);
        recovery.markAttemptForApplication(attemptId);
        UUID firstToken = UUID.randomUUID();
        UUID secondToken = UUID.randomUUID();
        CountDownLatch start = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<List<PaymentRecoveryResponse.Job>> first = executor.submit(() -> {
                start.await();
                return recovery.claimDue(1, firstToken, Duration.ofMinutes(1), 8, 8, Duration.ofHours(24));
            });
            Future<List<PaymentRecoveryResponse.Job>> second = executor.submit(() -> {
                start.await();
                return recovery.claimDue(1, secondToken, Duration.ofMinutes(1), 8, 8, Duration.ofHours(24));
            });
            start.countDown();
            List<PaymentRecoveryResponse.Job> firstResult = first.get();
            List<PaymentRecoveryResponse.Job> secondResult = second.get();
            List<PaymentRecoveryResponse.Job> claimed = firstResult.isEmpty() ? secondResult : firstResult;

            assertThat(firstResult.size() + secondResult.size()).isEqualTo(1);
            PaymentRecoveryResponse.Job original = claimed.getFirst();
            assertThat(original.operationType()).isEqualTo(PaymentRecoveryOperationType.PAYMENT_ATTEMPT);
            assertThat(original.operationId()).isEqualTo(attemptId);
            jdbc.update("""
                    UPDATE payment_recovery_job
                    SET lease_until = CURRENT_TIMESTAMP - INTERVAL '1 second'
                    WHERE recovery_job_id = ?
                    """, original.recoveryJobId());

            UUID reclaimedToken = UUID.randomUUID();
            PaymentRecoveryResponse.Job reclaimed = recovery.claimDue(
                    1, reclaimedToken, Duration.ofMinutes(1), 8, 8, Duration.ofHours(24)).getFirst();
            assertThat(reclaimed.recoveryJobId()).isEqualTo(original.recoveryJobId());
            assertThat(reclaimed.leaseToken()).isEqualTo(reclaimedToken);
            assertThat(reclaimed.attemptCount()).isEqualTo(2);
            assertThat(recovery.complete(original)).isFalse();
            assertThat(recovery.complete(reclaimed)).isTrue();
        }
    }

    @Test

    void buyerCallbackKeepsTheLeaseButPreventsStaleParkingOfAnActiveClaim() {
        UUID attemptId = createAttempt();
        jdbc.update("""
                UPDATE payment_attempt
                SET state = 'AUTHORIZATION_PENDING',
                    payment_phase = 'AUTHORIZATION',
                    authorization_active = FALSE,
                    provider_order_id = 'paypal-order-callback-race',
                    approval_expires_at = CURRENT_TIMESTAMP + INTERVAL '30 minutes',
                    provider_call_claim_token = ?,
                    provider_call_claim_until = CURRENT_TIMESTAMP + INTERVAL '41 seconds',
                    approval_url = 'https://provider.test/approve'
                WHERE attempt_id = ?
                """, UUID.randomUUID(), attemptId);
        recovery.enqueueAttempt(attemptId, Duration.ZERO);
        PaymentRecoveryResponse.Job claimed = recovery.claimDue(
                1, UUID.randomUUID(), Duration.ofMinutes(1), 8, 8, Duration.ofHours(24)).getFirst();

        var before = jdbc.queryForMap("""
                SELECT lease_token, lease_until, attempt_count, retry_window_started_at, available_at
                FROM payment_recovery_job WHERE recovery_job_id = ?
                """, claimed.recoveryJobId());
        recovery.activateAttemptFromBuyer(attemptId, Duration.ZERO);
        assertThat(jdbc.queryForMap("""
                SELECT lease_token, lease_until, attempt_count, retry_window_started_at, available_at
                FROM payment_recovery_job WHERE recovery_job_id = ?
                """, claimed.recoveryJobId())).isEqualTo(before);
        assertThat(recovery.waitForBuyer(claimed)).isFalse();
        assertThat(recovery.canResumeInterruptedApproval(claimed)).isFalse();
        jdbc.update("""
                UPDATE payment_attempt SET provider_call_claim_until = CURRENT_TIMESTAMP - INTERVAL '1 second'
                WHERE attempt_id = ?
                """, attemptId);
        assertThat(recovery.canResumeInterruptedApproval(claimed)).isTrue();
        jdbc.update("UPDATE payment_recovery_job SET lease_token = ? WHERE recovery_job_id = ?",
                UUID.randomUUID(), claimed.recoveryJobId());
        assertThat(recovery.canResumeInterruptedApproval(claimed)).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT status FROM payment_recovery_job WHERE recovery_job_id = ?
                """, String.class, claimed.recoveryJobId())).isEqualTo("PENDING");
    }

    @Test
    void staleApprovalWaitCannotHideAProgressedCaptureOperation() {
        UUID attemptId = createAttempt();
        jdbc.update("""
                UPDATE payment_attempt
                SET state = 'AUTHORIZATION_PENDING',
                    payment_phase = 'AUTHORIZATION',
                    authorization_active = FALSE,
                    provider_order_id = 'paypal-order-phase-race',
                    approval_url = 'https://provider.test/approve'
                WHERE attempt_id = ?
                """, attemptId);
        recovery.enqueueAttempt(attemptId, Duration.ZERO);
        PaymentRecoveryResponse.Job claimed = recovery.claimDue(
                1, UUID.randomUUID(), Duration.ofMinutes(1), 8, 8, Duration.ofHours(24)).getFirst();
        jdbc.update("""
                UPDATE payment_attempt
                SET state = 'CAPTURE_PENDING', payment_phase = 'CAPTURE', authorization_active = TRUE
                WHERE attempt_id = ?
                """, attemptId);

        assertThat(recovery.waitForBuyer(claimed)).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT status FROM payment_recovery_job WHERE recovery_job_id = ?
                """, String.class, claimed.recoveryJobId())).isEqualTo("PENDING");
    }
    @Test
    void refundWorkIsDurableAndOperatorRequeueIsBoundedAndIdempotent() {
        UUID attemptId = createAttempt();
        UUID refundId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payment_refund_operation (
                    refund_operation_id, attempt_id, capture_id, idempotency_key, amount_won,
                    currency, provider_request_id, refund_state, created_at, updated_at
                ) VALUES (?, ?, 'capture-id', 'refund-key', 100, 'KRW', ?, 'UNKNOWN',
                    CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, refundId, attemptId, UUID.randomUUID());
        recovery.enqueueAttempt(attemptId, Duration.ZERO);
        recovery.enqueueRefund(refundId, Duration.ZERO);

        List<PaymentRecoveryResponse.Job> claimed = recovery.claimDue(
                10, UUID.randomUUID(), Duration.ofMinutes(1), 8, 8, Duration.ofHours(24));
        assertThat(claimed).extracting(PaymentRecoveryResponse.Job::operationType)
                .containsExactlyInAnyOrder(
                        PaymentRecoveryOperationType.PAYMENT_ATTEMPT,
                        PaymentRecoveryOperationType.PAYMENT_REFUND);
        PaymentRecoveryResponse.Job exhausted = claimed.stream()
                .filter(job -> job.operationType() == PaymentRecoveryOperationType.PAYMENT_REFUND)
                .findFirst().orElseThrow();
        assertThat(recovery.reschedule(
                exhausted, Duration.ZERO, 1, Duration.ofHours(24), "MAX_ATTEMPTS")).isTrue();
        assertThat(recovery.count(PaymentRecoveryJobStatus.NEEDS_REVIEW)).isEqualTo(1);

        String idempotencyKey = "operator-requeue-1";
        PaymentRecoveryResponse.Requeue accepted = operator.requeue(
                exhausted.recoveryJobId(), idempotencyKey, "ops-user", "Provider state reviewed");
        PaymentRecoveryResponse.Requeue duplicate = operator.requeue(
                exhausted.recoveryJobId(), idempotencyKey, "ops-user", "Provider state reviewed");

        assertThat(accepted.status()).isEqualTo(PaymentRecoveryJobStatus.PENDING);
        assertThat(accepted.manualRequeueCount()).isEqualTo(1);
        assertThat(accepted.duplicate()).isFalse();
        assertThat(duplicate.duplicate()).isTrue();
        assertThatThrownBy(() -> operator.requeue(
                exhausted.recoveryJobId(), idempotencyKey, "another-user", "Provider state reviewed"))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(Code.CONFLICT));
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM payment_recovery_operator_action WHERE recovery_job_id = ?",
                Integer.class, exhausted.recoveryJobId())).isEqualTo(1);
    }

    @Test
    void operatorRequeueRejectsJobsThatAreNotWaitingForReviewAndUnknownJobs() {
        UUID attemptId = createAttempt();
        recovery.enqueueAttempt(attemptId, Duration.ZERO);
        PaymentRecoveryResponse.Job leased = recovery.claimDue(
                10, UUID.randomUUID(), Duration.ofMinutes(1), 8, 8, Duration.ofHours(24)).getFirst();

        assertThatThrownBy(() -> operator.requeue(leased.recoveryJobId(), "key-not-review", "ops-user", "premature"))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(Code.CONFLICT));
        assertThatThrownBy(() -> operator.requeue(UUID.randomUUID(), "key-unknown", "ops-user", "unknown job"))
                .isInstanceOfSatisfying(ApplicationException.class,
                        exception -> assertThat(exception.code()).isEqualTo(Code.CONFLICT));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM payment_recovery_operator_action", Integer.class))
                .isZero();
    }

    private UUID createAttempt() {
        UUID attemptId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payment_attempt (
                    order_id, attempt_id, state, payment_phase, authorization_active, total_won
                ) VALUES (?, ?, 'UNKNOWN', 'CAPTURE', TRUE, 1000)
                """, UUID.randomUUID(), attemptId);
        return attemptId;
    }
}
