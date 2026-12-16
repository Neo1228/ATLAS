package com.atlas.order.service;

import com.atlas.order.model.LocationReservationWorkflowState;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** polling status read 계약. order repository 구현체가 전용 read pool을 소유한다. */
public interface ReservationStatusReader {
    Status find(UUID workflowId);

    List<Status> findAll(List<UUID> workflowIds);

    record Status(UUID workflowId, LocationReservationWorkflowState state, Instant updatedAt, String lastErrorCode) {
    }
}
