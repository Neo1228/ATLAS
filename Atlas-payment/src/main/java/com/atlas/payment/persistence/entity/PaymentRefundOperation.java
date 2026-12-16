package com.atlas.payment.persistence.entity;

import com.atlas.payment.model.PaymentRefundState;
import java.time.Instant;
import java.util.UUID;

public record PaymentRefundOperation(
        UUID refundOperationId,
        UUID attemptId,
        String captureId,
        String idempotencyKey,
        long amountWon,
        String currency,
        Long providerAmountMinor,
        String providerCurrency,
        UUID providerRequestId,
        String providerRefundId,
        String providerStatus,
        PaymentRefundState state,
        Instant createdAt,
        Instant updatedAt,
        UUID providerCallClaimToken,
        Instant providerCallClaimUntil) {

    public PaymentRefundOperation(UUID refundOperationId, UUID attemptId, String captureId, String idempotencyKey,
            long amountWon, String currency, Long providerAmountMinor, String providerCurrency,
            UUID providerRequestId, String providerRefundId, String providerStatus, PaymentRefundState state,
            Instant createdAt, Instant updatedAt) {
        this(refundOperationId, attemptId, captureId, idempotencyKey, amountWon, currency, providerAmountMinor,
                providerCurrency, providerRequestId, providerRefundId, providerStatus, state, createdAt, updatedAt,
                null, null);
    }
}
