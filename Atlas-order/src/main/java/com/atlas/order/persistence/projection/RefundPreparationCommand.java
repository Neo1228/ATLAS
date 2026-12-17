package com.atlas.order.persistence.projection;

import java.util.UUID;

/** 환불 요청과 주문에서 payment operation 준비에 필요한 값. */
public record RefundPreparationCommand(UUID refundId, UUID orderId, UUID checkoutId, UUID sellerId,
        long amountWon, String paymentIdempotencyKey) {
}
