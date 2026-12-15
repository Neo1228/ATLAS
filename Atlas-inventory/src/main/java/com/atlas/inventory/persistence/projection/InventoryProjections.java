package com.atlas.inventory.persistence.projection;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public final class InventoryProjections {
    private InventoryProjections() {
    }

    public record CapacityAdjustmentRecord(UUID sellerId, String skuId, String idempotencyKey, int delta,
                                           String reason, Instant createdAt, InventoryPoolState pool) { }

    public record InventoryLocationRecord(
            UUID locationId,
            UUID sellerId,
            String code,
            String name,
            int priority,
            boolean active) {
    }

    public record InventoryPoolState(int initialCapacity, int available, int reserved, int claimed) { }

    public record InventoryPoolSummary(
            UUID sellerId,
            String skuId,
            long initialCapacity,
            long available,
            long reserved,
            long claimed) {
    }

    public record InventoryTransferRecord(
            UUID transferId,
            UUID sellerId,
            String skuId,
            UUID sourceLocationId,
            UUID destinationLocationId,
            String idempotencyKey,
            int quantity,
            String reason,
            Instant createdAt) {
    }

    public record InventoryTransferResult(InventoryTransferRecord transfer, Failure failure) {
        public InventoryTransferResult {
            Objects.requireNonNull(failure, "failure is required");
            if ((failure == Failure.NONE) != (transfer != null)) {
                throw new IllegalArgumentException("successful transfers require a record; failures cannot include one");
            }
        }

        public static InventoryTransferResult success(InventoryTransferRecord transfer) {
            return new InventoryTransferResult(Objects.requireNonNull(transfer), Failure.NONE);
        }

        public static InventoryTransferResult failure(Failure failure) {
            if (failure == Failure.NONE) {
                throw new IllegalArgumentException("failure must describe a non-success outcome");
            }
            return new InventoryTransferResult(null, failure);
        }

        public enum Failure {
            NONE,
            IDEMPOTENCY_CONFLICT,
            SOURCE_UNAVAILABLE,
            DESTINATION_UNAVAILABLE
        }
    }
}
