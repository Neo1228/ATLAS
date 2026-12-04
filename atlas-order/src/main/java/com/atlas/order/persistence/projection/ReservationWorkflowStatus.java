package com.atlas.order.persistence.projection;

import com.atlas.order.model.LocationReservationWorkflowState;
import java.time.Instant;
import java.util.UUID;

public record ReservationWorkflowStatus(
        UUID workflowId,
        LocationReservationWorkflowState status,
        Instant updatedAt,
        String lastErrorCode) {
}
