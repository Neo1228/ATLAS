package com.atlas.order.persistence.projection;

import java.time.Instant;
import java.util.UUID;

/** {@code refund_payment_outbox}에서 relay가 읽는 환불 event 행. */
public record RefundPaymentOutboxRow(UUID refundId, UUID paymentOperationId, UUID orderId, UUID checkoutId,
        long amountWon, String paymentIdempotencyKey, String status, int attempts, Instant createdAt,
        UUID leaseToken, String lastErrorCode) {
}
