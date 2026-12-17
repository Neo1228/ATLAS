package com.atlas.payment.persistence.projection;

import java.time.Instant;
import java.util.UUID;

public record PaymentRefundResultOutboxRow(UUID refundOperationId, UUID attemptId, String resultStatus,
        String providerRefundId, long amountWon, String currency, int aggregateVersion, String status,
        int attempts, Instant occurredAt, UUID leaseToken, String lastErrorCode) {
}
