package com.atlas.order.persistence.projection;

import java.util.UUID;

public record RefundItemLocation(UUID orderItemId, int quantity, UUID fulfillmentLocationId) {
}
