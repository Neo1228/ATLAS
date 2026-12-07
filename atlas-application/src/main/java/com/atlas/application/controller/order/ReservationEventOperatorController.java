package com.atlas.application.controller.order;

import com.atlas.order.dto.response.ReservationWorkflowResponse;
import com.atlas.order.service.ReservationEventService;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** 예약 이벤트 relay가 멈췄을 때 운영자가 다음 이벤트를 격리한다. */
@RestController
@RequestMapping("/api/internal/order-inventory/events")
@ConditionalOnProperty(name = "atlas.order-inventory-reservation.event-relay.enabled", havingValue = "true")
public class ReservationEventOperatorController {
    private final ReservationEventService events;

    public ReservationEventOperatorController(ReservationEventService events) {
        this.events = events;
    }

    @GetMapping("/quarantined")
    public List<ReservationWorkflowResponse.QuarantinedEvent> quarantined(
            @RequestParam(defaultValue = "20") int limit) {
        return events.quarantined(limit);
    }

    @PostMapping("/quarantined/{eventSeq}/replay")
    public ReservationWorkflowResponse.QuarantinedEvent replay(
            @RequestHeader("X-Operator") String actor, @PathVariable long eventSeq) {
        if (actor == null || actor.isBlank() || actor.length() > 128) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "operator is required");
        }
        try {
            return events.replayQuarantined(eventSeq, actor);
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, exception.getMessage());
        }
    }

    @PostMapping("/quarantine-next")
    public ReservationWorkflowResponse.QuarantinedEvent quarantineNext(
            @RequestHeader("X-Operator") String actor,
            @RequestParam String reason) {
        if (actor == null || actor.isBlank() || actor.length() > 128
                || reason == null || reason.isBlank() || reason.length() > 500) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "operator and reason are required");
        }
        try {
            return events.quarantineNext(actor, reason);
        } catch (IllegalStateException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, exception.getMessage());
        }
    }
}
