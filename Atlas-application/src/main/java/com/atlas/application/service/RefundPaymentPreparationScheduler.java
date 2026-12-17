package com.atlas.application.service;

import com.atlas.order.service.RefundPaymentPreparationService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 환불 요청 뒤 payment operation 준비와 settlement 예약을 재개하는 worker. */
@Component
@ConditionalOnProperty(name = "atlas.refund.preparation.worker-enabled", havingValue = "true")
public class RefundPaymentPreparationScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(RefundPaymentPreparationScheduler.class);
    private final RefundPaymentPreparationService preparations;
    private final MeterRegistry meters;
    private final int batchSize;

    public RefundPaymentPreparationScheduler(RefundPaymentPreparationService preparations, MeterRegistry meters,
            @Value("${atlas.refund.preparation.batch-size:50}") int batchSize) {
        if (batchSize < 1 || batchSize > 1000) throw new IllegalArgumentException("Invalid refund preparation batch size");
        this.preparations = preparations;
        this.meters = meters;
        this.batchSize = batchSize;
        Gauge.builder("atlas.refund.preparation.pending", preparations,
                        RefundPaymentPreparationService::pendingCount).register(meters);
        Gauge.builder("atlas.refund.preparation.oldest_age_seconds", preparations,
                        RefundPaymentPreparationService::oldestPendingAgeSeconds)
                .baseUnit("seconds").register(meters);
    }

    @Scheduled(fixedDelayString = "${atlas.refund.preparation.poll-interval:PT1S}")
    public void poll() {
        Timer.Sample sample = Timer.start(meters);
        try {
            int processed = preparations.resumePending(batchSize);
            if (processed > 0) {
                Counter.builder("atlas.refund.preparation.resumed").register(meters).increment(processed);
            }
            Counter.builder("atlas.refund.preparation.polls").tag("result", "success").register(meters).increment();
        } catch (RuntimeException exception) {
            Counter.builder("atlas.refund.preparation.polls").tag("result", "failure").register(meters).increment();
            LOGGER.warn("Refund preparation poll failed failureType={}", exception.getClass().getSimpleName());
        } finally {
            sample.stop(Timer.builder("atlas.refund.preparation.duration").register(meters));
        }
    }
}
