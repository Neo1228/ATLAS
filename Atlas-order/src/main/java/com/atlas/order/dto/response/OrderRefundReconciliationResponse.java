package com.atlas.order.dto.response;

import com.atlas.order.model.OrderRefundPaymentStatus;
import java.util.UUID;

public final class OrderRefundReconciliationResponse {
    private OrderRefundReconciliationResponse() {
    }

    /** 결제 환불·정산 분개 대사에 쓰는 완료된 주문 환불 사실. */
    public record CompletedPaymentRefund(UUID refundId, UUID sellerId, long amountWon,
            UUID paymentRefundOperationId) {
    }

    /** payment 환불 결과 event 대사에 쓰는 주문 환불 결제 상태 사실. */
    public record PaymentRefundFact(UUID refundId, long amountWon, OrderRefundPaymentStatus paymentStatus) {
    }
}
