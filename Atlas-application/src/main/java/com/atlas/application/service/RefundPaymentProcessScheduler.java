package com.atlas.application.service;

import com.atlas.order.service.RefundPaymentProcessService;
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

/** lease 만료나 단계 실패로 남은 환불 결제 process를 재개한다. */
@Component
@ConditionalOnProperty(name = "atlas.refund.payment-process.enabled", havingValue = "true")
public class RefundPaymentProcessScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(RefundPaymentProcessScheduler.class);

    private final RefundPaymentProcessService processes;
    private final MeterRegistry meters;
    private final int batchSize;

    public RefundPaymentProcessScheduler(RefundPaymentProcessService processes, MeterRegistry meters,
            @Value("${atlas.refund.payment-process.batch-size:50}") int batchSize) {
        if (batchSize < 1 || batchSize > 1000) throw new IllegalArgumentException("Invalid refund process batch size");
        this.processes = processes;
        this.meters = meters;
        this.batchSize = batchSize;
        Gauge.builder("atlas.refund.payment_process.pending", processes, RefundPaymentProcessService::pendingCount)
                .register(meters);
    }

    @Scheduled(fixedDelayString = "${atlas.refund.payment-process.poll-interval:PT1S}",
            scheduler = "refundPaymentProcessTaskScheduler")
    public void poll() {
        Timer.Sample sample = Timer.start(meters);
        try {
            int processed = processes.resumePending(batchSize);
            if (processed > 0) Counter.builder("atlas.refund.payment_process.resumed").register(meters).increment(processed);
            Counter.builder("atlas.refund.payment_process.polls").tag("result", "success").register(meters).increment();
        } catch (RuntimeException exception) {
            Counter.builder("atlas.refund.payment_process.polls").tag("result", "failure").register(meters).increment();
            LOGGER.warn("Refund process poll failed failureType={}", exception.getClass().getSimpleName());
        } finally {
            sample.stop(Timer.builder("atlas.refund.payment_process.duration").register(meters));
        }
    }
}
