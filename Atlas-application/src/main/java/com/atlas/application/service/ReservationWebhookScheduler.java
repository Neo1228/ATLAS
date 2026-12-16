package com.atlas.application.service;

import com.atlas.order.dto.response.ReservationWebhookResponse;
import com.atlas.order.service.ReservationWebhookOutboxService;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** terminal workflow를 callback URL로 알린다. polling VU를 줄이는 대체 경로. */
@Component
@ConditionalOnProperty(name = "atlas.order-inventory-reservation.webhook.enabled",
        havingValue = "true", matchIfMissing = true)
public class ReservationWebhookScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(ReservationWebhookScheduler.class);
    private static final int MAX_ATTEMPTS = 8;
    private static final Duration RETRY_WINDOW = Duration.ofSeconds(1);
    private final ReservationWebhookOutboxService outbox;
    private final RestClient client;
    private final int claimSize;
    private final double retryBudgetRatio;
    private final Duration retryBase;
    private final Duration retryCap;
    private final Duration claimLease;
    private final Clock clock;

    public ReservationWebhookScheduler(ReservationWebhookOutboxService outbox,
            @Value("${atlas.order-inventory-reservation.webhook.connect-timeout:PT1S}") Duration connectTimeout,
            @Value("${atlas.order-inventory-reservation.webhook.read-timeout:PT3S}") Duration readTimeout,
            @Value("${atlas.order-inventory-reservation.webhook.claim-size:200}") int claimSize,
            @Value("${atlas.order-inventory-reservation.webhook.retry-budget-ratio:0.1}") double retryBudgetRatio,
            @Value("${atlas.order-inventory-reservation.webhook.retry-base:PT1S}") Duration retryBase,
            @Value("${atlas.order-inventory-reservation.webhook.retry-cap:PT1M}") Duration retryCap,
            Clock clock) {
        if (connectTimeout == null || connectTimeout.isZero() || connectTimeout.isNegative()
                || readTimeout == null || readTimeout.isZero() || readTimeout.isNegative()
                || claimSize < 1 || retryBudgetRatio < 0 || retryBudgetRatio > 1
                || retryBase.isNegative() || retryBase.isZero() || retryCap.compareTo(retryBase) < 0) {
            throw new IllegalArgumentException("Invalid reservation webhook retry policy");
        }
        this.outbox = outbox;
        this.claimSize = claimSize;
        this.retryBudgetRatio = retryBudgetRatio;
        this.retryBase = retryBase;
        this.retryCap = retryCap;
        // claim한 200건을 순차 HTTP로 처리하는 최악 시간(connect + read + 여유)보다 lease가 짧으면 다른 worker가 중복 claim한다.
        this.claimLease = connectTimeout.plus(readTimeout).plusSeconds(2).multipliedBy(claimSize);
        this.clock = clock;
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(readTimeout);
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    @Scheduled(initialDelayString = "${atlas.order-inventory-reservation.webhook.initial-delay:PT1S}",
            fixedDelayString = "${atlas.order-inventory-reservation.webhook.poll-interval:PT1S}",
            scheduler = "reservationWebhookTaskScheduler")
    public void deliverDue() {
        Instant now = clock.instant();
        UUID leaseToken = UUID.randomUUID();
        List<ReservationWebhookResponse.Delivery> deliveries = outbox.claim(claimSize, claimLease, leaseToken);
        int retryBudget = retryBudget(deliveries.size());
        int retries = 0;
        for (ReservationWebhookResponse.Delivery delivery : deliveries) {
            try {
                var response = client.post().uri(delivery.callbackUrl())
                        .header("Content-Type", "application/json")
                        .body(new Payload(delivery.workflowId(), delivery.workflowState(), delivery.lastErrorCode(),
                                now.toString()))
                        .retrieve().toBodilessEntity();
                // JdkClientHttpRequestFactory도 POST에서 redirect를 따르지 않는다. 3xx도 전달 실패로 본다.
                if (!response.getStatusCode().is2xxSuccessful()) {
                    throw new IllegalStateException("Reservation webhook returned HTTP "
                            + response.getStatusCode().value());
                }
                if (!outbox.delivered(delivery.outboxId(), leaseToken)) {
                    LOGGER.warn("Reservation webhook lease lost outboxId={} stage=delivered", delivery.outboxId());
                }
            } catch (RuntimeException failure) {
                int attempts = delivery.attempts() + 1;
                if (attempts >= MAX_ATTEMPTS) {
                    if (!outbox.retry(delivery.outboxId(), attempts, failure.getClass().getSimpleName(),
                            Duration.ZERO, true, leaseToken)) {
                        LOGGER.warn("Reservation webhook lease lost outboxId={} stage=dead", delivery.outboxId());
                    }
                    LOGGER.warn("Reservation webhook dead outboxId={} attempts={}", delivery.outboxId(), attempts);
                    continue;
                }
                if (retries >= retryBudget) {
                    if (!outbox.defer(delivery.outboxId(), RETRY_WINDOW, leaseToken)) {
                        LOGGER.warn("Reservation webhook lease lost outboxId={} stage=defer", delivery.outboxId());
                    }
                    LOGGER.warn("Reservation webhook deferred by retry budget outboxId={} budget={}",
                            delivery.outboxId(), retryBudget);
                    continue;
                }
                retries++;
                Duration delay = fullJitter(attempts);
                if (!outbox.retry(delivery.outboxId(), attempts, failure.getClass().getSimpleName(), delay, false,
                        leaseToken)) {
                    LOGGER.warn("Reservation webhook lease lost outboxId={} stage=retry", delivery.outboxId());
                }
                LOGGER.warn("Reservation webhook retry outboxId={} attempts={} delayMs={}",
                        delivery.outboxId(), attempts, delay.toMillis());
            }
        }
    }

    private int retryBudget(int claimed) {
        return Math.max(1, (int) Math.ceil(claimed * retryBudgetRatio));
    }

    /** Full jitter: 0..min(cap, base × 2^(attempt-1)). 같은 시각에 몰린 재시도를 분산한다. */
    private Duration fullJitter(int attempts) {
        long upper = Math.min(retryCap.toMillis(), retryBase.toMillis() << Math.min(attempts - 1, 10));
        if (upper <= 0) return Duration.ZERO;
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(upper + 1));
    }

    private record Payload(UUID workflowId, String status, String lastErrorCode, String occurredAt) {
    }
}
