package com.atlas.order.persistence.projection;

import com.atlas.order.model.LocationReservationState;
import com.atlas.order.model.LocationReservationWorkflowState;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ReservationWorkflowSnapshot(UUID workflowId, UUID orderId, String idempotencyKey, LocationReservationWorkflowState state,
                               int attemptCount, Instant nextAttemptAt, Instant createdAt,
                               Instant updatedAt, String lastErrorCode, List<Location> locations) {
    public record WorkflowItem(UUID sellerId, String skuId, int quantity) {
    }

    public record Location(UUID fulfillmentLocationId, String idempotencyKey, LocationReservationState state,
                           UUID reservationId, Instant remoteExpiresAt, String lastErrorCode,
                           Instant updatedAt, List<WorkflowItem> items) {
    }

    public record LocationPlan(UUID fulfillmentLocationId, List<WorkflowItem> items) {
    }

    public record Lease(UUID workflowId, UUID leaseToken, Instant leaseUntil) {
    }

    public record Status(UUID workflowId, LocationReservationWorkflowState status, Instant updatedAt,
                         String lastErrorCode) {
    }
}
