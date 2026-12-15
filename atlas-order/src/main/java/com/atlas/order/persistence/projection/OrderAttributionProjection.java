package com.atlas.order.persistence.projection;

import java.util.UUID;

public record OrderAttributionProjection(UUID orderId, UUID orderItemId, UUID sellerId, UUID productId,
        String skuId, long lineTotalWon, String attributionToken) {
}
