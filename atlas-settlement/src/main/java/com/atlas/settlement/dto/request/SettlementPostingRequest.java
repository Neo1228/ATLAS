package com.atlas.settlement.dto.request;

import java.util.List;
import java.util.UUID;

public final class SettlementPostingRequest {
    private SettlementPostingRequest() {
    }

    public record Capture(UUID orderId, UUID attemptId, UUID sellerId, long grossAmountWon) {
    }

    public record CheckoutSettlement(UUID checkoutId, UUID attemptId, long totalAmountWon,
                                                   List<SellerOrderAllocation> allocations) {
    }

    public record Refund(UUID orderId, UUID refundId, UUID sellerId, long amountWon) {
    }

    /**
     * 환불 분개 한 건({@code reversedRefundId} = 그 분개의 source_refund_id)을 되돌리는 재입금(ADR-0116).
     * {@code creditBackId}가 재입금 분개의 멱등 키다.
     */
    public record CreditBack(UUID orderId, UUID creditBackId, UUID reversedRefundId, UUID sellerId, long amountWon) {
    }

    public record SellerOrderAllocation(UUID orderId, UUID sellerId, long amountWon) {
    }
}
