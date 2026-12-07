package com.atlas.application.controller.subscription;

import com.atlas.order.dto.request.SubscriptionRequest;
import com.atlas.order.dto.response.SubscriptionResponse;
import com.atlas.order.service.SubscriptionService;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/sellers/{sellerId}/subscription-plans")
public class SellerSubscriptionPlanController {
    private final SubscriptionService subscriptions;

    public SellerSubscriptionPlanController(SubscriptionService subscriptions) {
        this.subscriptions = subscriptions;
    }

    @PostMapping
    public SubscriptionResponse.Plan create(@PathVariable UUID sellerId,
            @Valid @RequestBody SubscriptionRequest.CreatePlan request) {
        return subscriptions.createPlan(sellerId, request);
    }

    @GetMapping
    public List<SubscriptionResponse.Plan> list(@PathVariable UUID sellerId) {
        return subscriptions.listSellerPlans(sellerId);
    }

    @PutMapping("/{planId}")
    public SubscriptionResponse.Plan update(@PathVariable UUID sellerId, @PathVariable UUID planId,
            @Valid @RequestBody SubscriptionRequest.UpdatePlan request) {
        return subscriptions.updatePlan(sellerId, planId, request);
    }

    @DeleteMapping("/{planId}")
    public SubscriptionResponse.Plan deactivate(@PathVariable UUID sellerId, @PathVariable UUID planId) {
        return subscriptions.deactivatePlan(sellerId, planId);
    }
}
