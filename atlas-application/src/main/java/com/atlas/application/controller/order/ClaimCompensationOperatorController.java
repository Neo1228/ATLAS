package com.atlas.application.controller.order;

import com.atlas.application.service.ClaimCompensationOperatorService;
import com.atlas.order.dto.response.CheckoutResponse;
import com.atlas.order.dto.response.ClaimCompensationResponse;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** claim 거절로 멈춘 checkout 보상 환불을 운영자가 다시 시도한다. */
@RestController
@RequestMapping("/api/internal/order-inventory/claim-compensations")
@ConditionalOnProperty(name = "atlas.order-inventory-reservation.enabled", havingValue = "true")
public class ClaimCompensationOperatorController {
    private final ClaimCompensationOperatorService service;

    public ClaimCompensationOperatorController(ClaimCompensationOperatorService service) {
        this.service = service;
    }

    @GetMapping
    public List<ClaimCompensationResponse> pending(@RequestParam(defaultValue = "20") int limit) {
        return service.pending(limit);
    }

    @PostMapping("/{checkoutId}/retry")
    public CheckoutResponse retry(@RequestHeader("X-Operator") String actor, @PathVariable UUID checkoutId) {
        if (actor == null || actor.isBlank() || actor.length() > 128) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "operator identity is required");
        }
        return service.retry(checkoutId, actor);
    }
}
