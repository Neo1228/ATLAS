package com.atlas.payment.service.impl;

import com.atlas.payment.dto.response.WebhookRetryResponse;
import com.atlas.payment.dto.response.PaymentWebhookEventResponse;
import com.atlas.payment.persistence.projection.ClaimedWebhookRetry;
import com.atlas.payment.persistence.projection.WebhookRetryPollResult;
import com.atlas.payment.persistence.projection.WebhookRetryEvent;
import com.atlas.payment.model.WebhookRetryFailure;
import com.atlas.payment.repository.PayPalWebhookRetryRepository;
import com.atlas.payment.service.PayPalWebhookRetryService;
import java.util.Objects;
import org.springframework.stereotype.Service;

@Service
public class PayPalWebhookRetryServiceImpl implements PayPalWebhookRetryService {
    private final PayPalWebhookRetryRepository retries;

    public PayPalWebhookRetryServiceImpl(PayPalWebhookRetryRepository retries) {
        this.retries = Objects.requireNonNull(retries, "retries");
    }

    @Override
    public void enqueue(PaymentWebhookEventResponse event) {
        retries.enqueue(new WebhookRetryEvent(event.eventId(), event.eventType(), event.resourceId(),
                event.resourceStatus(), event.providerOrderId(), event.relatedCaptureId(), event.resourceAmount(),
                event.resourceCurrency()));
    }

    @Override
    public WebhookRetryResponse.RetryPoll pollDue() {
        return pollDue(1);
    }

    @Override
    public WebhookRetryResponse.RetryPoll pollDue(int batchSize) {
        WebhookRetryPollResult poll = retries.pollDue(batchSize);
        return new WebhookRetryResponse.RetryPoll(poll.claimed().stream().map(PayPalWebhookRetryServiceImpl::toResponse).toList(),
                poll.reapedCount());
    }

    @Override
    public boolean complete(String eventId, String leaseOwner) {
        return retries.complete(eventId, leaseOwner);
    }

    @Override
    public boolean reschedule(String eventId, int attempt, String leaseOwner, WebhookRetryFailure failure,
            String reason) {
        return retries.reschedule(eventId, attempt, leaseOwner, failure, reason);
    }

    @Override
    public boolean reject(String eventId, int attempt, String leaseOwner, String reason) {
        return retries.reject(eventId, attempt, leaseOwner, reason);
    }

    @Override
    public boolean defer(String eventId, int attempt, String leaseOwner, String reason) {
        return retries.defer(eventId, attempt, leaseOwner, reason);
    }

    @Override
    public Double oldestPendingAgeSeconds() {
        return retries.oldestPendingAgeSeconds();
    }

    private static WebhookRetryResponse.ClaimedWebhookRetry toResponse(ClaimedWebhookRetry claimed) {
        WebhookRetryEvent e = claimed.event();
        return new WebhookRetryResponse.ClaimedWebhookRetry(new PaymentWebhookEventResponse(e.eventId(), e.eventType(),
                e.resourceId(), e.resourceStatus(), e.providerOrderId(), e.relatedCaptureId(), e.resourceAmount(),
                e.resourceCurrency()), claimed.attempt(), claimed.leaseOwner());
    }
}
