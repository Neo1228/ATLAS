package com.atlas.application.service;

import com.atlas.order.service.RefundPaymentEventPublisher;
import com.atlas.order.service.RefundPaymentOutboxService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 환불 provider 실행 event outbox를 Kafka로 내보내는 relay worker. */
@Component
@ConditionalOnProperty(name = "atlas.refund.outbox.relay.enabled", havingValue = "true")
public class RefundPaymentEventRelayScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(RefundPaymentEventRelayScheduler.class);
    private static final String PUBLISHED_METRIC = "atlas.refund.outbox.relay.published";
    private static final String FAILURES_METRIC = "atlas.refund.outbox.relay.failures";
    private final RefundPaymentOutboxService outbox;
    private final RefundPaymentEventPublisher publisher;
    private final MeterRegistry meters;
    private final int batchSize;
    private final Duration leaseDuration;

    public RefundPaymentEventRelayScheduler(RefundPaymentOutboxService outbox,
            RefundPaymentEventPublisher publisher, MeterRegistry meters,
            @Value("${atlas.refund.outbox.relay.batch-size:100}") int batchSize,
            @Value("${atlas.refund.outbox.relay.lease-duration:PT30S}") Duration leaseDuration) {
        if (batchSize < 1 || batchSize > 1000 || leaseDuration == null
                || leaseDuration.isNegative() || leaseDuration.isZero()) {
            throw new IllegalArgumentException("Invalid refund event relay settings");
        }
        this.outbox = outbox;
        this.publisher = publisher;
        this.meters = meters;
        this.batchSize = batchSize;
        this.leaseDuration = leaseDuration;
        Gauge.builder("atlas.refund.outbox.pending", outbox,
                        RefundPaymentOutboxService::pendingCount)
                .description("Kafka relay를 기다리는 환불 event outbox 수").register(meters);
        Gauge.builder("atlas.refund.outbox.oldest_age_seconds", outbox,
                        RefundPaymentOutboxService::oldestPendingAgeSeconds)
                .baseUnit("seconds").description("가장 오래된 환불 event outbox 행의 나이").register(meters);
    }

    @Scheduled(fixedDelayString = "${atlas.refund.outbox.relay.poll-interval:PT0.1S}",
            scheduler = "refundPaymentEventTaskScheduler")
    public void relay() {
        try {
            int published = outbox.relay(batchSize, leaseDuration, publisher);
            if (published > 0) Counter.builder(PUBLISHED_METRIC).register(meters).increment(published);
        } catch (RuntimeException failure) {
            Counter.builder(FAILURES_METRIC).register(meters).increment();
            LOGGER.warn("Refund payment event relay failed; failureType={}",
                    failure.getClass().getSimpleName());
        }
    }
}
