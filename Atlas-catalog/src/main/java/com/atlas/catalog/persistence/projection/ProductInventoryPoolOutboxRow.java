package com.atlas.catalog.persistence.projection;

import java.util.UUID;

public record ProductInventoryPoolOutboxRow(UUID sellerId, String skuId, int initialStock, int attempts,
        UUID leaseToken, String lastErrorCode) {
}
