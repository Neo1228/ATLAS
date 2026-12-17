package com.atlas.payment.dto.response;

import com.atlas.payment.model.PaymentRefundResultStatus;
import java.time.Instant;
import java.util.UUID;

/** 환불 결과 outbox가 payment 밖으로 내보내는 event 계약. */
public final class PaymentRefundResultResponse {
    private PaymentRefundResultResponse() {
    }

    public record Event(UUID refundOperationId, UUID attemptId, PaymentRefundResultStatus status,
                        String providerRefundId, long amountWon, String currency, int aggregateVersion,
                        Instant occurredAt) {
    }
}
