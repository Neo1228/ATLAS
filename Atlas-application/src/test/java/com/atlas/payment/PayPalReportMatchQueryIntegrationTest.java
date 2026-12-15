package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.payment.dto.response.PayPalReportMatchResponse;
import com.atlas.payment.service.PayPalReportMatchQueryService;
import com.atlas.support.SharedPostgresContainer;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@Testcontainers
@SpringBootTest
class PayPalReportMatchQueryIntegrationTest extends PayPalIntegrationTestSupport {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        properties.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
    }

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PayPalReportMatchQueryService matchQuery;

    @Test
    void returnsOnlyReadOnlyProviderIdFactsAndConfirmationState() {
        String captureId = "capture-" + UUID.randomUUID();
        String pendingCaptureId = "pending-capture-" + UUID.randomUUID();
        String refundId = "refund-" + UUID.randomUUID();
        String pendingRefundId = "pending-refund-" + UUID.randomUUID();
        UUID attemptId = insertAttempt(captureId, "CAPTURED", 10_000L);
        UUID pendingAttemptId = insertAttempt(pendingCaptureId, "UNKNOWN", 2_000L);
        UUID refundOperationId = insertRefund(attemptId, captureId, refundId, 1_000L, "COMPLETED");
        UUID pendingRefundOperationId = insertRefund(pendingAttemptId, pendingCaptureId, pendingRefundId, 500L, "PENDING");

        List<PayPalReportMatchResponse.Candidate> result = matchQuery.findByRecordIds(
                Set.of(captureId, pendingCaptureId, refundId, pendingRefundId, "not-found"));

        assertThat(result).containsExactlyInAnyOrder(
                new PayPalReportMatchResponse.Candidate(captureId, PayPalReportMatchResponse.Kind.CAPTURE,
                        true, captureId, 10_000L, "USD", attemptId),
                new PayPalReportMatchResponse.Candidate(pendingCaptureId, PayPalReportMatchResponse.Kind.CAPTURE,
                        false, pendingCaptureId, 2_000L, "USD", pendingAttemptId),
                new PayPalReportMatchResponse.Candidate(refundId, PayPalReportMatchResponse.Kind.REFUND,
                        true, captureId, 1_000L, "USD", refundOperationId),
                new PayPalReportMatchResponse.Candidate(pendingRefundId, PayPalReportMatchResponse.Kind.REFUND,
                        false, pendingCaptureId, 500L, "USD", pendingRefundOperationId));
    }

    @Test
    void ownRefundUsesOrderRefundIdAsSettlementJournalSource() {
        String captureId = "capture-" + UUID.randomUUID();
        String refundId = "refund-" + UUID.randomUUID();
        UUID attemptId = insertAttempt(captureId, "CAPTURED", 10_000L);
        UUID orderRefundId = insertOrderRefund(attemptId, captureId, refundId);

        List<PayPalReportMatchResponse.Candidate> result = matchQuery.findByRecordIds(Set.of(refundId));

        assertThat(result).singleElement().satisfies(candidate -> {
            assertThat(candidate.kind()).isEqualTo(PayPalReportMatchResponse.Kind.REFUND);
            assertThat(candidate.ledgerSourceId()).isEqualTo(orderRefundId);
        });
    }

    private UUID insertOrderRefund(UUID attemptId, String captureId, String providerRefundId) {
        UUID orderId = UUID.randomUUID();
        UUID sellerId = UUID.randomUUID();
        UUID refundId = UUID.randomUUID();
        UUID checkoutId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO buyer_checkout
                    (checkout_id, buyer_ref, idempotency_key, state, total_won, created_at, updated_at)
                VALUES (?, 'reconciliation-test', ?, 'PAID', 1000, now(), now())
                """, checkoutId, "checkout-" + UUID.randomUUID());
        jdbc.update("""
                INSERT INTO purchase_order
                    (order_id, seller_id, buyer_ref, state, checkout_expires_at, created_at, updated_at,
                     order_source, checkout_id)
                VALUES (?, ?, 'reconciliation-test', 'PAID', now() + interval '1 hour', now(), now(),
                        'CART', ?)
                """, orderId, sellerId, checkoutId);
        UUID operationId = insertRefund(attemptId, captureId, providerRefundId, 1_000L, "COMPLETED");
        jdbc.update("""
                INSERT INTO order_refund_request
                    (refund_id, order_id, seller_id, idempotency_key, amount_won, refund_status,
                     created_at, payment_refund_operation_id, payment_refund_status)
                VALUES (?, ?, ?, ?, 1000, 'FULLY_RECORDED', now(), ?, 'COMPLETED')
                """, refundId, orderId, sellerId, "order-refund-" + UUID.randomUUID(), operationId);
        return refundId;
    }

    private UUID insertAttempt(String captureId, String state, long providerAmountMinor) {
        UUID attemptId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payment_attempt
                    (order_id, attempt_id, state, payment_phase, authorization_active, total_won,
                     provider_capture_id, provider_amount_minor, provider_currency,
                     fx_rate_won_per_usd, fx_rate_source, fx_rate_as_of)
                VALUES (?, ?, ?, 'CAPTURE', FALSE, ?, ?, ?, 'USD', 1300.0, 'integration-test', DATE '2026-11-16')
                """, UUID.randomUUID(), attemptId, state, providerAmountMinor, captureId, providerAmountMinor);
        return attemptId;
    }

    private UUID insertRefund(UUID attemptId, String captureId, String refundId,
            long providerAmountMinor, String state) {
        UUID refundOperationId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO payment_refund_operation
                    (refund_operation_id, attempt_id, capture_id, idempotency_key, amount_won, currency,
                     provider_amount_minor, provider_currency, provider_request_id, provider_refund_id,
                     provider_status, refund_state, created_at, updated_at)
                VALUES (?, ?, ?, ?, 1000, 'KRW', ?, 'USD', ?, ?, ?, ?, now(), now())
                """, refundOperationId, attemptId, captureId, "key-" + UUID.randomUUID(),
                providerAmountMinor, UUID.randomUUID(), refundId, state,
                "COMPLETED".equals(state) ? "COMPLETED" : "PENDING");
        return refundOperationId;
    }
}
