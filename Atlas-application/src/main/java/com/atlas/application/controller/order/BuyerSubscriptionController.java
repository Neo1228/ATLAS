package com.atlas.application.controller.order;

import com.atlas.order.dto.request.SubscriptionRequest;
import com.atlas.order.dto.response.SubscriptionResponse;
import com.atlas.order.service.SubscriptionService;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/buyers/{buyerRef}/subscriptions")
public class BuyerSubscriptionController {
    private final SubscriptionService subscriptions;

    public BuyerSubscriptionController(SubscriptionService subscriptions) {
        this.subscriptions = subscriptions;
    }

    @PostMapping
    public SubscriptionResponse.SubscriptionView subscribe(@PathVariable String buyerRef,
            @Valid @RequestBody SubscriptionRequest.Subscribe request) {
        return subscriptions.subscribe(buyerRef, request);
    }

    @GetMapping
    public List<SubscriptionResponse.SubscriptionView> list(@PathVariable String buyerRef) {
        return subscriptions.listBuyerSubscriptions(buyerRef);
    }

    @PostMapping("/{subscriptionId}/pause")
    public SubscriptionResponse.SubscriptionView pause(@PathVariable String buyerRef,
            @PathVariable UUID subscriptionId) {
        return subscriptions.pause(buyerRef, subscriptionId);
    }

    @PostMapping("/{subscriptionId}/resume")
    public SubscriptionResponse.SubscriptionView resume(@PathVariable String buyerRef,
            @PathVariable UUID subscriptionId) {
        return subscriptions.resume(buyerRef, subscriptionId);
    }

    @PostMapping("/{subscriptionId}/skip")
    public SubscriptionResponse.SubscriptionView skip(@PathVariable String buyerRef,
            @PathVariable UUID subscriptionId,
            @RequestParam(name = "expectedPeriodStart", required = false) Instant expectedPeriodStart) {
        return subscriptions.skipNext(buyerRef, subscriptionId, expectedPeriodStart);
    }

    @PostMapping("/{subscriptionId}/cancel")
    public SubscriptionResponse.SubscriptionView cancel(@PathVariable String buyerRef,
            @PathVariable UUID subscriptionId) {
        return subscriptions.cancel(buyerRef, subscriptionId);
    }

    @GetMapping("/{subscriptionId}/invoices")
    public SubscriptionResponse.InvoiceList invoices(@PathVariable String buyerRef,
            @PathVariable UUID subscriptionId) {
        return subscriptions.listInvoices(buyerRef, subscriptionId);
    }
}
