package com.atlas.application.controller.order;

import com.atlas.application.dto.request.PaymentHttpRequest;
import com.atlas.order.dto.response.SubscriptionResponse;
import com.atlas.order.service.SubscriptionService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** provider 결과를 확인한 운영자가 subscription invoice를 닫는 경로. 자금 이동은 하지 않는다. */
@RestController
@RequestMapping("/api/internal/payment/recovery/subscription-invoices")
@ConditionalOnProperty(name = "atlas.payment.recovery.operator.enabled", havingValue = "true")
public class SubscriptionInvoiceOperatorController {
    private final SubscriptionService subscriptions;

    public SubscriptionInvoiceOperatorController(SubscriptionService subscriptions) {
        this.subscriptions = subscriptions;
    }

    @PostMapping("/{invoiceId}/paid")
    public SubscriptionResponse.Invoice markPaid(@PathVariable UUID invoiceId,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        return subscriptions.markInvoicePaid(invoiceId, idempotencyKey);
    }

    @PostMapping("/{invoiceId}/failed")
    public SubscriptionResponse.Invoice markFailed(@PathVariable UUID invoiceId,
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody PaymentHttpRequest.SubscriptionInvoiceFailure request) {
        return subscriptions.recordInvoiceFailure(invoiceId, request.failureCode(), idempotencyKey);
    }
}
