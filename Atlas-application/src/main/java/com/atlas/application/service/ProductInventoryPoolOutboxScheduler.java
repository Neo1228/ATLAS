package com.atlas.application.service;

import com.atlas.catalog.service.ProductInventoryPoolOutboxService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** SKU 등록 뒤 inventory pool 생성 outbox를 재개하는 worker. */
@Component
@ConditionalOnProperty(name = "atlas.catalog.inventory-pool-outbox.worker-enabled", havingValue = "true")
public class ProductInventoryPoolOutboxScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProductInventoryPoolOutboxScheduler.class);
    private final ProductInventoryPoolOutboxService outbox;
    private final MeterRegistry meters;
    private final int batchSize;
    private final Duration leaseDuration;

    public ProductInventoryPoolOutboxScheduler(ProductInventoryPoolOutboxService outbox, MeterRegistry meters,
            @Value("${atlas.catalog.inventory-pool-outbox.batch-size:50}") int batchSize,
            @Value("${atlas.catalog.inventory-pool-outbox.lease-duration:PT30S}") Duration leaseDuration) {
        if (batchSize < 1 || batchSize > 1000 || leaseDuration == null
                || leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("Invalid inventory pool outbox settings");
        }
        this.outbox = outbox;
        this.meters = meters;
        this.batchSize = batchSize;
        this.leaseDuration = leaseDuration;
        Gauge.builder("atlas.catalog.inventory_pool_outbox.pending", outbox,
                        ProductInventoryPoolOutboxService::pendingCount).register(meters);
        Gauge.builder("atlas.catalog.inventory_pool_outbox.oldest_age_seconds", outbox,
                        ProductInventoryPoolOutboxService::oldestPendingAgeSeconds)
                .baseUnit("seconds").register(meters);
    }

    @Scheduled(fixedDelayString = "${atlas.catalog.inventory-pool-outbox.poll-interval:PT1S}")
    public void poll() {
        Timer.Sample sample = Timer.start(meters);
        try {
            int completed = outbox.processDue(batchSize, leaseDuration);
            if (completed > 0) {
                Counter.builder("atlas.catalog.inventory_pool_outbox.completed").register(meters).increment(completed);
            }
            Counter.builder("atlas.catalog.inventory_pool_outbox.polls").tag("result", "success")
                    .register(meters).increment();
        } catch (RuntimeException exception) {
            Counter.builder("atlas.catalog.inventory_pool_outbox.polls").tag("result", "failure")
                    .register(meters).increment();
            LOGGER.warn("Inventory pool outbox poll failed failureType={}",
                    exception.getClass().getSimpleName());
        } finally {
            sample.stop(Timer.builder("atlas.catalog.inventory_pool_outbox.duration").register(meters));
        }
    }
}
