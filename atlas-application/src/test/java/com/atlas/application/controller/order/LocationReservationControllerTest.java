package com.atlas.application.controller.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.order.dto.request.ReservationStatusesRequest;
import com.atlas.order.dto.response.ReservationWorkflowResponse;
import com.atlas.order.model.LocationReservationWorkflowState;
import com.atlas.order.service.LocationReservationService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

class LocationReservationControllerTest {

    @Test
    void statusReturnsHeaderOnlyPollingResponse() {
        LocationReservationService service = mock(LocationReservationService.class);
        UUID workflowId = UUID.randomUUID();
        ReservationWorkflowResponse.ReservationStatus status = new ReservationWorkflowResponse.ReservationStatus(
                workflowId, LocationReservationWorkflowState.RESERVED, Instant.now(), null);
        when(service.status(workflowId)).thenReturn(status);

        ReservationWorkflowResponse.ReservationStatus response =
                new LocationReservationController(service).status(workflowId);

        assertThat(response).isSameAs(status);
    }

    @Test
    void batchStatusReturnsAllRequestedWorkflows() {
        LocationReservationService service = mock(LocationReservationService.class);
        List<UUID> ids = List.of(UUID.randomUUID(), UUID.randomUUID());
        List<ReservationWorkflowResponse.ReservationStatus> statuses = ids.stream()
                .map(id -> new ReservationWorkflowResponse.ReservationStatus(
                        id, LocationReservationWorkflowState.PENDING, Instant.now(), null))
                .toList();
        when(service.statuses(ids)).thenReturn(statuses);

        List<ReservationWorkflowResponse.ReservationStatus> response =
                new LocationReservationController(service)
                        .statuses(new ReservationStatusesRequest(ids));

        assertThat(response).isSameAs(statuses);
    }

    @Test
    void pendingReservationReturns202WithPollingLocation() {
        LocationReservationService service = mock(LocationReservationService.class);
        UUID workflowId = UUID.randomUUID();
        ReservationWorkflowResponse.LocationReservation pending = new ReservationWorkflowResponse.LocationReservation(
                workflowId, UUID.randomUUID(), "key", LocationReservationWorkflowState.PENDING,
                List.of(), Instant.now(), Instant.now(), false);
        when(service.submit("key", null)).thenReturn(pending);

        ResponseEntity<ReservationWorkflowResponse.LocationReservation> response =
                new LocationReservationController(service).reserve("key", null, null);

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat(response.getHeaders().getLocation()).hasToString(
                "/api/internal/order-inventory/reservations/" + workflowId);
        assertThat(response.getBody()).isSameAs(pending);
    }
}
