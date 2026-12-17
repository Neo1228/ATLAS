package com.atlas.order.service;

import com.atlas.order.dto.response.RefundResponse;
import com.atlas.order.dto.request.OrderRequest;
import com.atlas.order.model.OrderRefundPaymentStatus;
import java.util.List;
import com.atlas.payment.dto.response.PaymentProviderAdjustmentResponse;
import java.util.UUID;

public interface OrderRefundService {
    /** 출고 전 주문에서 지정한 fulfillment location 수량만 취소한다. */
    RefundResponse.Refund cancelAtLocations(OrderRequest.Cancellation request);

    RefundResponse.Refund refund(OrderRequest.Refund request);

    /**
     * claim이 거절된 CAPTURED checkout의 seller order별 전액 환불을 준비한다. PAID가 아닌 주문이라
     * 일반 환불 게이트를 쓰지 않지만, 재고 복원 없이 결제·정산 환불만 기록한다.
     */
    List<UUID> prepareClaimRejectedRefunds(UUID checkoutId);

    /** 운영자가 FAILED claim 보상 환불을 새 idempotency key로 다시 준비한다. */
    List<UUID> retryClaimRejectedRefunds(UUID checkoutId, String actor);

    /** claim 거절 보상 환불들의 결제 상태. 이 checkout의 모든 seller order에 대해 한 건씩 돌려준다. */
    List<OrderRefundPaymentStatus> claimRejectedRefundStatuses(UUID checkoutId);

    /** 이 checkout의 claim 거절 보상 환불 행이 하나라도 있는지 확인한다. */
    boolean hasClaimRejectedRefund(UUID checkoutId);

    /**
     * 정지·폐쇄된 Seller의 결제 완료·출고 전 주문을 운영자가 남은 수량 전부 환불한다.
     *
     * <p>Seller 환불({@link #refund})과 같은 예약·PSP 환불·정산 경로를 쓰고, 운영자 식별자만
     * {@code domain_audit_event}에 더 남긴다. 활성 Seller의 주문은 거절한다(ADR-0112).
     */
    RefundResponse.Refund refundForDisabledSeller(OrderRequest.OperatorRefund request);
    RefundResponse.Refund processInspectedReturnRefund(UUID returnId);
    RefundResponse.Refund prepareInspectedReturnRefund(UUID returnId);
    RefundResponse.Refund reconcilePayPalRefund(UUID paymentOperationId);

    /** provider 결과 뒤 자동 반영. 결과 event 비동기 전달이 켜지면 동기 반영을 생략한다. */
    void reconcilePayPalRefundResult(UUID paymentOperationId);
    /**
     * PayPal 쪽에서 시작된 환불·역전을 판매자 원장에서 차감한다(ADR-0111). 결제 시도가 한 판매자 주문에만
     * 속하면 기존 환불 분개(보류금 먼저, 그다음 지급 가능액)를 쓰고, 여러 판매자에 걸치면 돈을 움직이지 않고 검토로 넘긴다.
     * 재입금({@code CREDIT_BACK})은 되돌리는 역전의 환불 분개를 반대 방향으로 옮긴다(ADR-0116).
     */
    void applyProviderAdjustment(UUID adjustmentId);
    /**
     * 차지백에서 판매자가 이겨 PayPal 이 돌려준 역전 금액을 운영자가 확인한 PayPal 거래 id 로 판매자에게 다시 넣는다
     * (ADR-0116). 기록과 원장 반영이 한 트랜잭션이고, 같은 거래 id 의 재요청은 같은 재입금을 돌려준다.
     */
    PaymentProviderAdjustmentResponse creditBackProviderReversal(UUID reversalAdjustmentId,
            String providerTransactionId, String actor);
    /**
     * 이 판매자의 송금에서 남겨 둬야 할 진행 중 분쟁 원화 합(ADR-0115). 분쟁 결제 시도가 여러 판매자 주문을 담았으면
     * 누구 몫인지 정할 근거가 없어 담긴 판매자 모두에게 분쟁 금액 전부를 센다.
     */
    long disputeHoldWon(UUID sellerId);
    RefundResponse.RefundSummary find(UUID sellerId, UUID orderId);
}
