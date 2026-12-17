package com.atlas.order.service;

import com.atlas.order.dto.response.OrderRefundReconciliationResponse;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** PayPal report·원장 대사가 쓰는 주문 환불 읽기 전용 계약. */
public interface OrderRefundReconciliationQueryService {
    /** payment 환불 작업 id -> 주문 환불 id. 연결된 주문 환불이 없는 작업 id는 결과에 없다. */
    Map<UUID, UUID> refundIdsByPaymentOperationIds(Collection<UUID> paymentOperationIds);

    /** payment_refund_status가 COMPLETED인 주문 환불 사실. */
    List<OrderRefundReconciliationResponse.CompletedPaymentRefund> completedPaymentRefunds();

    /** payment 환불 작업 id -> 주문 환불 결제 상태와 금액. 연결되지 않은 작업 id는 결과에 없다. */
    Map<UUID, OrderRefundReconciliationResponse.PaymentRefundFact> paymentRefundFactsByOperationIds(
            Collection<UUID> paymentOperationIds);
}
