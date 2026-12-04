package com.atlas.order.service.impl;

import com.atlas.order.dto.response.ReservationWorkflowResponse;
import com.atlas.order.dto.response.ReservationWorkflowResponse.LocationReservation.LocationResult;
import com.atlas.order.persistence.projection.ReservationWorkflowSnapshot;
import java.util.List;

final class ReservationWorkflowResponses {
    private ReservationWorkflowResponses() {
    }

    static ReservationWorkflowResponse.LocationReservation response(
            ReservationWorkflowSnapshot workflow, boolean replayed) {
        List<LocationResult> locations = workflow.locations().stream()
                .map(location -> new LocationResult(location.fulfillmentLocationId(), location.state(),
                        location.reservationId(), location.remoteExpiresAt(), location.lastErrorCode(),
                        location.items().stream().map(item -> new ReservationWorkflowResponse.LocationReservation.Item(
                                item.sellerId(), item.skuId(), item.quantity())).toList()))
                .toList();
        return new ReservationWorkflowResponse.LocationReservation(workflow.workflowId(), workflow.orderId(),
                workflow.idempotencyKey(), workflow.state(), locations, workflow.createdAt(),
                workflow.updatedAt(), replayed);
    }
}
