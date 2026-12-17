package com.atlas.order.dto.response;

import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.model.OrderRefundStatus;
import java.time.Instant;
import java.util.UUID;

public final class RefundResponse {
    private RefundResponse() {
    }

    public record Refund(UUID refundId, UUID orderId, long refundAmountWon, OrderRefundStatus status,
                                      OrderRefundPaymentStatus paymentStatus, String providerRefundId, Instant createdAt) {
    }

    public record RefundSummary(UUID orderId, OrderRefundStatus status, long totalRecordedAmountWon,
                                             Instant updatedAt) {
    }

    /** 환불 provider 실행 outbox가 Kafka로 내보내는 event 계약. */
    public record RefundEvent(UUID refundId, UUID paymentOperationId, UUID orderId, UUID checkoutId,
                              long amountWon, String paymentIdempotencyKey, Instant createdAt) {
    }
}
