package com.atlas.order.dto.request;

import java.util.List;
import java.util.UUID;

public record ReservationStatusesRequest(List<UUID> workflowIds) {
}
