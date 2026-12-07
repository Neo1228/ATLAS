package com.atlas.application.controller.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.order.dto.response.ReservationWorkflowResponse;
import com.atlas.order.service.ReservationEventService;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class ReservationEventOperatorControllerTest {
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
