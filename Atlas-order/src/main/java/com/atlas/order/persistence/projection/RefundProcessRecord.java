package com.atlas.order.persistence.projection;

import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.model.PaymentProcessStatus;
import java.time.Instant;
import java.util.UUID;

/** {@code refund_payment_process}의 현재 단계와 lease 상태. */
public record RefundProcessRecord(UUID refundId, UUID paymentOperationId, OrderRefundPaymentStatus outcome,
        int requiredSteps, int completedSteps, PaymentProcessStatus status, UUID leaseToken, Instant leaseUntil,
        int attempts, Instant nextAttemptAt, String lastErrorCode) {
}
