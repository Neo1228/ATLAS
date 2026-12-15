package com.atlas.order.persistence.projection;

import com.atlas.order.model.OrderRefundStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record RefundRecord(UUID refundId, UUID orderId, UUID sellerId, String idempotencyKey,
                           long recordedAmountWon, OrderRefundStatus status, Instant createdAt,
                           List<Item> items) {
    public RefundRecord {
        items = List.copyOf(items);
    }

    public record Item(UUID orderItemId, int quantity) {
    }

    public record ItemLocation(UUID orderItemId, int quantity, UUID fulfillmentLocationId) {
    }

    public record Summary(UUID orderId, UUID sellerId, long recordedAmountWon,
                          OrderRefundStatus status, Instant updatedAt) {
    }
}
