package com.atlas.order.service.impl;

import com.atlas.order.dto.response.ReservationWebhookResponse;
import com.atlas.order.persistence.projection.ReservationWebhookDelivery;
import com.atlas.order.repository.ReservationWebhookOutboxRepository;
import com.atlas.order.service.ReservationWebhookOutboxService;
import java.time.Duration;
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
    public List<ReservationWebhookResponse.Delivery> claim(int limit, Duration leaseDuration, UUID leaseToken) {
        return outbox.claim(limit, leaseDuration, leaseToken).stream()
                .map(ReservationWebhookOutboxServiceImpl::toDelivery)
                .toList();
    }

    @Override
    public boolean delivered(long outboxId, UUID leaseToken) {
        return outbox.delivered(outboxId, leaseToken);
    }

    @Override
    public boolean retry(long outboxId, int attempts, String error, Duration delay, boolean dead, UUID leaseToken) {
        return outbox.retry(outboxId, attempts, error, delay, dead, leaseToken);
    }

    @Override
    public boolean defer(long outboxId, Duration delay, UUID leaseToken) {
        return outbox.defer(outboxId, delay, leaseToken);
    }

    private static ReservationWebhookResponse.Delivery toDelivery(ReservationWebhookDelivery delivery) {
        return new ReservationWebhookResponse.Delivery(delivery.outboxId(), delivery.workflowId(),
                delivery.callbackUrl(), delivery.workflowState(), delivery.lastErrorCode(), delivery.attempts());
    }
}
