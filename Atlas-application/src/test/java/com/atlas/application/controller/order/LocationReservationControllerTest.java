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
import com.atlas.application.service.ClaimCompensationOperatorService;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.service.ReservationEventService;
import org.junit.jupiter.api.Nested;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

    @Nested
    static class ClaimCompensationOperatorControllerTest {

        @Test
        void retryUsesAuthenticatedOperatorIdentity() {
            ClaimCompensationOperatorService service = mock(ClaimCompensationOperatorService.class);
            CheckoutResponse expected = mock(CheckoutResponse.class);
            UUID checkoutId = UUID.randomUUID();
            when(service.retry(checkoutId, "operator-7")).thenReturn(expected);
            CheckoutResponse response = new ClaimCompensationOperatorController(service)
                    .retry("operator-7", checkoutId);

            assertThat(response).isSameAs(expected);
        }

        @Test
        void retryRejectsMissingOperatorIdentity() {
            ClaimCompensationOperatorController controller =
                    new ClaimCompensationOperatorController(mock(ClaimCompensationOperatorService.class));

            assertThatThrownBy(() -> controller.retry(null, UUID.randomUUID()))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("operator identity");
        }

    }

    @Nested
    static class ReservationEventOperatorControllerTest {

        @Test
        void quarantineReturnsSkippedEvent() {
            ReservationEventService events = mock(ReservationEventService.class);
            ReservationWorkflowResponse.QuarantinedEvent expected = new ReservationWorkflowResponse.QuarantinedEvent(
                    new ReservationWorkflowResponse.ReservationEvent(7, 1, UUID.randomUUID(), UUID.randomUUID(),
                            1, "RESERVED", null, Instant.now()), "operator-7", "poison", Instant.now(), null);
            when(events.quarantineNext("operator-7", "poison")).thenReturn(expected);

            ReservationWorkflowResponse.QuarantinedEvent response =
                    new ReservationEventOperatorController(events).quarantineNext("operator-7", "poison");

            assertThat(response).isSameAs(expected);
        }

        @Test
        void replayReturnsExistingReplayResult() {
            ReservationEventService events = mock(ReservationEventService.class);
            ReservationWorkflowResponse.QuarantinedEvent expected = new ReservationWorkflowResponse.QuarantinedEvent(
                    new ReservationWorkflowResponse.ReservationEvent(8, 1, UUID.randomUUID(), UUID.randomUUID(),
                            1, "RESERVED", null, Instant.now()), "operator-7", "poison", Instant.now(), Instant.now());
            when(events.replayQuarantined(8, "operator-7")).thenReturn(expected);

            ReservationWorkflowResponse.QuarantinedEvent response =
                    new ReservationEventOperatorController(events).replay("operator-7", 8);

            assertThat(response).isSameAs(expected);
        }

        @Test
        void quarantineRejectsMissingReason() {
            ReservationEventOperatorController controller =
                    new ReservationEventOperatorController(mock(ReservationEventService.class));

            assertThatThrownBy(() -> controller.quarantineNext("operator-7", " "))
                    .isInstanceOf(ResponseStatusException.class)
                    .hasMessageContaining("operator and reason");
        }

    }
}
