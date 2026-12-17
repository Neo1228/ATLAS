package com.atlas.order.persistence.projection;

import com.atlas.order.model.PaymentProcessOutcome;
import com.atlas.order.model.PaymentProcessStatus;
import java.time.Instant;
import java.util.UUID;

/** {@code checkout_payment_process}의 현재 단계와 lease 상태. */
public record CheckoutPaymentProcessRecord(UUID checkoutId, UUID attemptId, PaymentProcessOutcome outcome,
        int requiredSteps, int completedSteps, PaymentProcessStatus status, UUID leaseToken, Instant leaseUntil,
        int attempts, Instant nextAttemptAt, String lastErrorCode) {
}
