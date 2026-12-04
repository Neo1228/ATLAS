package com.atlas.application.service;

import com.atlas.application.repository.ReservationWebhookOutboxRepository;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** terminal workflow를 callback URL로 알린다. polling VU를 줄이는 대체 경로. */
@Component
@ConditionalOnProperty(name = "atlas.order-inventory-reservation.webhook.enabled",
        havingValue = "true", matchIfMissing = true)
public class ReservationWebhookWorker {
    private static final Logger LOGGER = LoggerFactory.getLogger(ReservationWebhookWorker.class);
    private final ReservationWebhookOutboxRepository outbox;
    private final RestClient client;

    public ReservationWebhookWorker(ReservationWebhookOutboxRepository outbox,
            @Value("${atlas.order-inventory-reservation.webhook.connect-timeout:PT1S}") Duration connectTimeout,
            @Value("${atlas.order-inventory-reservation.webhook.read-timeout:PT3S}") Duration readTimeout) {
        this.outbox = outbox;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout);
        factory.setReadTimeout(readTimeout);
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    @Scheduled(initialDelayString = "${atlas.order-inventory-reservation.webhook.initial-delay:PT1S}",
            fixedDelayString = "${atlas.order-inventory-reservation.webhook.poll-interval:PT1S}")
    public void deliverDue() {
        Instant now = Instant.now();
        List<ReservationWebhookDelivery> deliveries = outbox.claim(20, now, now.plus(Duration.ofSeconds(30)));
        for (ReservationWebhookDelivery delivery : deliveries) {
            try {
                client.post().uri(delivery.callbackUrl())
                        .header("Content-Type", "application/json")
                        .body(new Payload(delivery.workflowId(), delivery.workflowState(), delivery.lastErrorCode(),
                                now.toString()))
                        .retrieve().toBodilessEntity();
                outbox.delivered(delivery.outboxId(), Instant.now());
            } catch (RuntimeException failure) {
                int attempts = delivery.attempts() + 1;
                boolean dead = attempts >= 8;
                Duration delay = Duration.ofSeconds(Math.min(60, 1L << Math.min(attempts, 6)));
                outbox.retry(delivery.outboxId(), attempts, failure.getClass().getSimpleName(),
                        Instant.now().plus(delay), dead);
                LOGGER.warn("Reservation webhook failed outboxId={} attempts={} dead={}",
                        delivery.outboxId(), attempts, dead);
            }
        }
    }

    private record Payload(UUID workflowId, String status, String lastErrorCode, String occurredAt) {
    }
}
