package com.atlas.order.dto.response;

import java.util.UUID;

public final class OrderRefundReconciliationResponse {
    private OrderRefundReconciliationResponse() {
    }

    /** 결제 환불·정산 분개 대사에 쓰는 완료된 주문 환불 사실. */
    public record CompletedPaymentRefund(UUID refundId, UUID sellerId, long amountWon,
            UUID paymentRefundOperationId) {
    }
}
