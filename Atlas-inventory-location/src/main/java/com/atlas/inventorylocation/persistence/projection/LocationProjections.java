package com.atlas.inventorylocation.persistence.projection;

import com.atlas.inventorylocation.model.LocationReservationStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class LocationProjections {
    private LocationProjections() {
    }

    public record LocationReservationItemRecord(UUID sellerId, String skuId, int quantity) { }

    public record LocationReservationRecord(UUID reservationId, UUID fulfillmentLocationId, UUID orderId,
            String idempotencyKey, LocationReservationStatus status, Instant createdAt, Instant expiresAt,
            List<LocationReservationItemRecord> items) { }

    public record LocationStockRecord(UUID fulfillmentLocationId, UUID sellerId, String skuId, long initialCapacity,
            long availableQuantity, long reservedQuantity, long claimedQuantity) { }
}
