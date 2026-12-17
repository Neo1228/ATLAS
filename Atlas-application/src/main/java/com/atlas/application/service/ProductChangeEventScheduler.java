package com.atlas.application.service;

import com.atlas.catalog.service.ProductChangeEventService;
import com.atlas.catalog.service.ProductChangePublisher;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 상품 변경 outbox를 읽어 publisher로 내보내는 relay worker(ADR-0168). 기본은 꺼져 있다.
 * 전송이 실패하면 outbox 표시가 롤백되어 다음 poll이 같은 묶음을 다시 보낸다(중복은 있어도 유실은 없다).
 */
@Component
@ConditionalOnProperty(name = "atlas.catalog.change-event-relay.enabled", havingValue = "true")
public class ProductChangeEventScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProductChangeEventScheduler.class);
    private static final Duration FAILURE_LOG_INTERVAL = Duration.ofMinutes(1);
    private static final Duration PURGE_INTERVAL = Duration.ofMinutes(1);
    private static final int MAX_BATCHES_PER_POLL = 20;
    private static final int PURGE_LIMIT = 5000;

    private final ProductChangeEventService events;
    private final ProductChangePublisher publisher;
    private final MeterRegistry meters;
    private final int batchSize;
    private final Duration publishedRetention;
    private final Duration leaseDuration;
    private final AtomicLong nextFailureLogNanos = new AtomicLong();
    private final AtomicLong nextPurgeNanos = new AtomicLong();

    public ProductChangeEventScheduler(ProductChangeEventService events, ProductChangePublisher publisher,
            MeterRegistry meters,
            @Value("${atlas.catalog.change-event-relay.batch-size:200}") int batchSize,
            @Value("${atlas.catalog.change-event-relay.published-retention:PT72H}") Duration publishedRetention,
            @Value("${atlas.catalog.change-event-relay.lease-duration:PT30S}") Duration leaseDuration,
            @Value("${atlas.catalog.change-event-relay.send-timeout:PT10S}") Duration sendTimeout) {
        if (batchSize < 1 || batchSize > 5000) throw new IllegalArgumentException("Invalid catalog change batch size");
        if (leaseDuration.compareTo(sendTimeout.multipliedBy(2).plusSeconds(5)) < 0) {
            throw new IllegalArgumentException("Catalog change relay lease must exceed twice the send timeout by 5s");
        }
        this.events = events;
        this.publisher = publisher;
        this.meters = meters;
        this.batchSize = batchSize;
        this.publishedRetention = publishedRetention;
        this.leaseDuration = leaseDuration;
        Gauge.builder("atlas.catalog.change.relay.unpublished", events, ProductChangeEventService::unpublishedCount)
                .description("Kafka로 아직 나가지 않은 상품 변경 outbox 행 수").register(meters);
        Gauge.builder("atlas.catalog.change.relay.oldest_unpublished_age_seconds", events,
                        ProductChangeEventService::oldestUnpublishedAgeSeconds)
                .baseUnit("seconds")
                .description("Kafka로 아직 나가지 않은 상품 변경 중 가장 오래된 행의 나이").register(meters);
    }

    @Scheduled(fixedDelayString = "${atlas.catalog.change-event-relay.poll-interval:PT0.2S}",
            scheduler = "catalogChangeTaskScheduler")
    public void poll() {
        try {
            for (int batches = 0; batches < MAX_BATCHES_PER_POLL; batches++) {
                int relayed = events.relay(batchSize, leaseDuration, publisher);
                if (relayed > 0) {
                    Counter.builder("atlas.catalog.change.relay.published").register(meters).increment(relayed);
                }
                if (relayed < batchSize) break;
            }
            purgeIfDue();
        } catch (RuntimeException exception) {
            Counter.builder("atlas.catalog.change.relay.failed").register(meters).increment();
            warnFailure(exception);
        }
    }

    /** outbox가 무한히 자라지 않도록 보관 기간(기본 72시간, ADR-0143의 broker 보관과 같다)이 지난 행을 지운다. */
    private void purgeIfDue() {
        long now = System.nanoTime();
        long next = nextPurgeNanos.get();
        if ((next == 0 || now - next >= 0) && nextPurgeNanos.compareAndSet(next, now + PURGE_INTERVAL.toNanos())) {
            events.purgePublished(publishedRetention, PURGE_LIMIT);
        }
    }

    private void warnFailure(RuntimeException exception) {
        long now = System.nanoTime();
        long next = nextFailureLogNanos.get();
        if ((next == 0 || now - next >= 0) && nextFailureLogNanos.compareAndSet(next,
                now + FAILURE_LOG_INTERVAL.toNanos())) {
            LOGGER.warn("Catalog change relay failed failureType={}", exception.getClass().getSimpleName());
        }
    }
}
