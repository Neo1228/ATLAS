package com.atlas.order.service.impl;

import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.persistence.entity.PurchaseOrder;
import com.atlas.order.repository.OrderRefundRepository;
import com.atlas.order.repository.OrderRepository;
import com.atlas.payment.dto.response.PaymentDisputeHoldResponse;
import com.atlas.payment.dto.response.PaymentProviderAdjustmentResponse;
import com.atlas.payment.model.ProviderAdjustmentKind;
import com.atlas.payment.model.ProviderAdjustmentStatus;
import com.atlas.payment.service.PaymentService;
import com.atlas.settlement.dto.request.SettlementPostingRequest;
import com.atlas.settlement.service.SettlementService;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.transaction.support.TransactionTemplate;

/** provider adjustment와 dispute hold를 seller ledger에 반영합니다. */
class ProviderAdjustmentService {
    private final OrderRepository orders;
    private final OrderRefundRepository refunds;
    private final PaymentService payments;
    private final SettlementService settlement;
    private final TransactionTemplate transactions;

    ProviderAdjustmentService(OrderRepository orders, OrderRefundRepository refunds, PaymentService payments,
            SettlementService settlement, TransactionTemplate transactions) {
        this.orders = orders;
        this.refunds = refunds;
        this.payments = payments;
        this.settlement = settlement;
        this.transactions = transactions;
    }

    public void applyProviderAdjustment(UUID adjustmentId) {
        if (adjustmentId == null) throw OrderRefundErrors.invalidRequest("Provider adjustment id is required");
        transactions.executeWithoutResult(transaction -> {
            PaymentProviderAdjustmentResponse adjustment = payments.findProviderAdjustment(adjustmentId);
            if (adjustment.status() != ProviderAdjustmentStatus.POSTING) return;
            List<PurchaseOrder> owners = adjustment.orderId() != null
                    ? orders.findById(adjustment.orderId()).map(List::of).orElse(List.of())
                    : orders.findAllByCheckoutIdOrderBySellerIdAsc(adjustment.checkoutId());
            if (owners.size() != 1) {
                // 여러 판매자가 한 capture 를 나눠 가졌으면 provider 금액을 누구에게서 뺄지 정할 근거가 사건에 없다.
                payments.markProviderAdjustmentForReview(adjustmentId,
                        owners.isEmpty() ? "OWNER_ORDER_MISSING" : "MULTI_SELLER_CAPTURE");
                return;
            }
            PurchaseOrder order = owners.getFirst();
            if (adjustment.kind() == ProviderAdjustmentKind.CREDIT_BACK) {
                // 되돌리는 역전의 환불 분개를 반대 방향으로 옮긴다. 그 분개의 원천 id 가 역전 adjustment id 다.
                settlement.recordCreditBack(new SettlementPostingRequest.CreditBack(order.orderId(), adjustmentId,
                        adjustment.creditedAdjustmentId(), order.sellerId(), adjustment.amountWon()));
                payments.markProviderAdjustmentPosted(adjustmentId);
                return;
            }
            // 우리 환불과 같은 분개를 쓴다: 예약이 미지급 송금을 취소하고, 기록이 보류금 먼저 차감한다(V7 균형).
            SettlementPostingRequest.Refund posting = new SettlementPostingRequest.Refund(
                    order.orderId(), adjustmentId, order.sellerId(), adjustment.amountWon());
            settlement.reserveRefund(posting);
            settlement.recordRefund(posting);
            payments.markProviderAdjustmentPosted(adjustmentId);
        });
    }

    public PaymentProviderAdjustmentResponse creditBackProviderReversal(UUID reversalAdjustmentId,
            String providerTransactionId, String actor) {
        return Objects.requireNonNull(transactions.execute(transaction -> {
            UUID creditBackId = payments.recordReversalCreditBack(reversalAdjustmentId, providerTransactionId, actor);
            applyProviderAdjustment(creditBackId);
            PaymentProviderAdjustmentResponse creditBack = payments.findProviderAdjustment(creditBackId);
            if (creditBack.status() != ProviderAdjustmentStatus.POSTED) {
                // 역전이 원장에 들어간 이상 주인 주문은 하나다. 여기 오면 원장과 adjustment 가 어긋난 것이라 되돌린다.
                throw OrderRefundErrors.conflict("Reversal credit-back could not be posted to the seller ledger");
            }
            return creditBack;
        }));
    }

    /**
     * 진행 중 분쟁을 한 번 읽고, 그 주인 주문 중 이 판매자 것인지는 한 문장으로 거른다(ADR-0116 측정: 분쟁마다 주문을
     * 따로 찾으면 송금 worker 한 시도의 문장 수가 진행 중 분쟁 수에 비례했다).
     */
    public long disputeHoldWon(UUID sellerId) {
        if (sellerId == null) throw OrderRefundErrors.invalidRequest("Seller is required");
        List<PaymentDisputeHoldResponse> holds = payments.heldDisputes();
        if (holds.isEmpty()) return 0;
        return refunds.heldWonOwnedBySeller(sellerId,
                holds.stream().map(PaymentDisputeHoldResponse::orderId).toArray(UUID[]::new),
                holds.stream().map(PaymentDisputeHoldResponse::checkoutId).toArray(UUID[]::new),
                holds.stream().mapToLong(PaymentDisputeHoldResponse::amountWon).toArray());
    }
}
