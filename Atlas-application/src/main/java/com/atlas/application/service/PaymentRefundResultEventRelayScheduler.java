package com.atlas.application.service;

import com.atlas.payment.service.PaymentRefundResultEventPublisher;
import com.atlas.payment.service.PaymentRefundResultOutboxService;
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

/** 환불 결과 event outbox를 Kafka로 내보내는 relay worker. */
@Component
@ConditionalOnProperty(name = "atlas.payment.outbox.relay.enabled", havingValue = "true")
public class PaymentRefundResultEventRelayScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentRefundResultEventRelayScheduler.class);
    private static final String PUBLISHED_METRIC = "atlas.payment.outbox.relay.published";
    private static final String FAILURES_METRIC = "atlas.payment.outbox.relay.failures";
    private final PaymentRefundResultOutboxService outbox;
    private final PaymentRefundResultEventPublisher publisher;
    private final MeterRegistry meters;
    private final int batchSize;
    private final Duration leaseDuration;

    public PaymentRefundResultEventRelayScheduler(PaymentRefundResultOutboxService outbox,
            PaymentRefundResultEventPublisher publisher, MeterRegistry meters,
            @Value("${atlas.payment.outbox.relay.batch-size:100}") int batchSize,
            @Value("${atlas.payment.outbox.relay.lease-duration:PT30S}") Duration leaseDuration) {
        if (batchSize < 1 || batchSize > 1000 || leaseDuration == null
                || leaseDuration.isNegative() || leaseDuration.isZero()) {
            throw new IllegalArgumentException("Invalid payment refund result event relay settings");
        }
        this.outbox = outbox;
        this.publisher = publisher;
        this.meters = meters;
        this.batchSize = batchSize;
        this.leaseDuration = leaseDuration;
        Gauge.builder("atlas.payment.outbox.pending", outbox,
                        PaymentRefundResultOutboxService::pendingCount)
                .description("Kafka relay를 기다리는 환불 결과 event outbox 수").register(meters);
        Gauge.builder("atlas.payment.outbox.oldest_age_seconds", outbox,
                        PaymentRefundResultOutboxService::oldestPendingAgeSeconds)
                .baseUnit("seconds").description("가장 오래된 환불 결과 event outbox 행의 나이").register(meters);
    }

    @Scheduled(fixedDelayString = "${atlas.payment.outbox.relay.poll-interval:PT0.1S}",
            scheduler = "paymentRefundResultEventTaskScheduler")
    public void relay() {
        try {
            int published = outbox.relay(batchSize, leaseDuration, publisher);
            if (published > 0) Counter.builder(PUBLISHED_METRIC).register(meters).increment(published);
        } catch (RuntimeException failure) {
            Counter.builder(FAILURES_METRIC).register(meters).increment();
            LOGGER.warn("Payment refund result event relay failed; failureType={}",
                    failure.getClass().getSimpleName());
        }
    }
}
