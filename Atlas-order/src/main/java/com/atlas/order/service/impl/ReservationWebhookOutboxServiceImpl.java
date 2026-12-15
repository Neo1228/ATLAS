package com.atlas.order.service.impl;

import com.atlas.order.dto.response.ReservationWebhookResponse;
import com.atlas.order.persistence.projection.ReservationWebhookDelivery;
import com.atlas.order.repository.ReservationWebhookOutboxRepository;
import com.atlas.order.service.ReservationWebhookOutboxService;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class ReservationWebhookOutboxServiceImpl implements ReservationWebhookOutboxService {
    private final ReservationWebhookOutboxRepository outbox;

    public ReservationWebhookOutboxServiceImpl(ReservationWebhookOutboxRepository outbox) {
        this.outbox = Objects.requireNonNull(outbox);
    }

    @Override
    public List<ReservationWebhookResponse.Delivery> claim(int limit, Instant now, Instant leaseUntil, UUID leaseToken) {
        return outbox.claim(limit, now, leaseUntil, leaseToken).stream()
                .map(ReservationWebhookOutboxServiceImpl::toDelivery)
                .toList();
    }

    @Override
    public void delivered(long outboxId, Instant now, UUID leaseToken) {
        outbox.delivered(outboxId, now, leaseToken);
    }

    @Override
    public void retry(long outboxId, int attempts, String error, Instant nextAttemptAt, boolean dead, UUID leaseToken) {
        outbox.retry(outboxId, attempts, error, nextAttemptAt, dead, leaseToken);
    }

    @Override
    public void defer(long outboxId, Instant nextAttemptAt, UUID leaseToken) {
        outbox.defer(outboxId, nextAttemptAt, leaseToken);
    }

    private static ReservationWebhookResponse.Delivery toDelivery(ReservationWebhookDelivery delivery) {
        return new ReservationWebhookResponse.Delivery(delivery.outboxId(), delivery.workflowId(),
                delivery.callbackUrl(), delivery.workflowState(), delivery.lastErrorCode(), delivery.attempts());
    }
}
