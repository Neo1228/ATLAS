package com.atlas.order.persistence.projection;

import java.time.Instant;
import java.util.UUID;

public record OrderAttributionRefundRow(UUID refundId, UUID orderItemId, int quantity, int orderedQuantity,
        long unitPriceWon, long couponDiscountWon, String paymentRefundStatus, Instant occurredAt) {
}
