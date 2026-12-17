package com.atlas.application.service;

import com.atlas.settlement.service.SettlementEntryEventPublisher;
import com.atlas.settlement.service.SettlementEntryEventService;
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
 * 원장 항목 이벤트 로그를 읽어 publisher 로 내보내는 relay worker(ADR-0167). 기본은 꺼져 있다.
 *
 * <p>replica 가 여러 개여도 cursor 행의 lease 로 한 번에 하나만 relay 한다. 순서는 lease 선점, 읽기, 전송, fenced cursor
 * 전진이고 Kafka 전송은 DB 트랜잭션 밖에서 실행된다. 전송이 실패하면 cursor 가 남아 다음 poll 이 같은 묶음을 다시 보낸다
 * (중복은 있어도 유실은 없다). 이 relay 를 켜기 전에 V41 트리거를 켜야 이벤트가 생긴다.
 */
@Component
@ConditionalOnProperty(name = "atlas.settlement.entry-event-relay.enabled", havingValue = "true")
public class SettlementEntryEventScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(SettlementEntryEventScheduler.class);
    private static final Duration FAILURE_LOG_INTERVAL = Duration.ofMinutes(1);
    /** 한 poll 에서 연속으로 비울 수 있는 묶음 수. 밀린 로그를 따라잡되 scheduler thread 를 독점하지 않는다. */
    private static final int MAX_BATCHES_PER_POLL = 20;
    /** 묶음 하나가 producer 덩어리 하나에 담기도록 하는 상한(항목 JSON 약 400 B). */
    private static final int MAX_BATCH_SIZE = 100;

    private final SettlementEntryEventService eventLog;
    private final SettlementEntryEventPublisher publisher;
    private final MeterRegistry meters;
    private final int batchSize;
    private final Duration leaseDuration;
    private final Duration checksumInterval;
    private final Duration auditMargin;
    private final Duration auditOverlap;
    private final AtomicLong unevented = new AtomicLong();
    private final AtomicLong nextFailureLogNanos = new AtomicLong();

    public SettlementEntryEventScheduler(SettlementEntryEventService eventLog, SettlementEntryEventPublisher publisher,
            MeterRegistry meters,
            @Value("${atlas.settlement.entry-event-relay.batch-size:100}") int batchSize,
            @Value("${atlas.settlement.entry-event-relay.lease-duration:PT30S}") Duration leaseDuration,
            @Value("${atlas.settlement.entry-event-relay.send-timeout:PT10S}") Duration sendTimeout,
            @Value("${atlas.settlement.entry-event-relay.checksum-interval:PT30S}") Duration checksumInterval,
            @Value("${atlas.settlement.entry-event-relay.audit-margin:PT60S}") Duration auditMargin,
            @Value("${atlas.settlement.entry-event-relay.audit-overlap:PT5M}") Duration auditOverlap) {
        if (batchSize < 1 || batchSize > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("Invalid entry event relay batch size");
        }
        // lease 가 전송 소요보다 짧으면 전송 중에 만료돼 다른 replica 가 같은 묶음을 겹쳐 전송한다(ADR-0067과 같은 규칙).
        if (leaseDuration.compareTo(sendTimeout.multipliedBy(2).plusSeconds(5)) < 0) {
            throw new IllegalArgumentException("Entry event relay lease must exceed twice the send timeout by at least 5 seconds");
        }
        if (checksumInterval.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("Entry event relay checksum interval must be at least one second");
        }
        this.eventLog = eventLog;
        this.publisher = publisher;
        this.meters = meters;
        this.batchSize = batchSize;
        this.leaseDuration = leaseDuration;
        this.checksumInterval = checksumInterval;
        this.auditMargin = auditMargin;
        this.auditOverlap = auditOverlap;
        Gauge.builder("atlas.settlement.entry.event.unevented_entries", unevented, AtomicLong::get)
                .description("직전 대조에서 이벤트 없이 원장에 들어간 항목 수(0이어야 한다)").register(meters);
        Gauge.builder("atlas.settlement.entry.event.relay.lag_events", eventLog, SettlementEntryEventService::lagEvents)
                .description("relay cursor 뒤에 쌓인 원장 항목 이벤트 수").register(meters);
        Gauge.builder("atlas.settlement.entry.event.relay.oldest_lag_seconds", eventLog,
                        SettlementEntryEventService::oldestLagSeconds)
                .baseUnit("seconds")
                .description("relay cursor 뒤에 남은 가장 오래된 원장 항목 이벤트의 나이")
                .register(meters);
        Gauge.builder("atlas.settlement.entry.event.relay.stalled_seconds", eventLog,
                        SettlementEntryEventService::stalledSeconds)
                .baseUnit("seconds")
                .description("커밋됐지만 오래 열린 트랜잭션의 xmin horizon 때문에 읽지 못하는 가장 오래된 항목 이벤트의 나이")
                .register(meters);
    }

    @Scheduled(fixedDelayString = "${atlas.settlement.entry-event-relay.poll-interval:PT0.2S}",
            scheduler = "settlementEntryEventTaskScheduler")
    public void poll() {
        try {
            for (int batches = 0; batches < MAX_BATCHES_PER_POLL; batches++) {
                int published = eventLog.relay(batchSize, leaseDuration, checksumInterval, publisher);
                if (published > 0) {
                    Counter.builder("atlas.settlement.entry.event.relay.published").register(meters)
                            .increment(published);
                }
                if (published < batchSize) return;
            }
        } catch (RuntimeException exception) {
            Counter.builder("atlas.settlement.entry.event.relay.failed").register(meters).increment();
            warnFailure(exception);
        }
    }

    /** 원장 항목마다 이벤트가 있는지 대조한다. 이벤트 없는 항목이 있으면 값이 0이 아니게 되고 WARN 을 남긴다. */
    @Scheduled(initialDelayString = "${atlas.settlement.entry-event-relay.audit-interval:PT1M}",
            fixedDelayString = "${atlas.settlement.entry-event-relay.audit-interval:PT1M}",
            scheduler = "settlementEntryEventTaskScheduler")
    public void audit() {
        try {
            long missing = eventLog.auditCoverage(auditMargin, auditOverlap);
            unevented.set(missing);
            if (missing > 0) LOGGER.warn("Settlement entries without event: count={}", missing);
        } catch (RuntimeException exception) {
            Counter.builder("atlas.settlement.entry.event.audit.failed").register(meters).increment();
            warnFailure(exception);
        }
    }

    private void warnFailure(RuntimeException exception) {
        long now = System.nanoTime();
        long next = nextFailureLogNanos.get();
        if ((next == 0 || now - next >= 0) && nextFailureLogNanos.compareAndSet(next,
                now + FAILURE_LOG_INTERVAL.toNanos())) {
            LOGGER.warn("Settlement entry event relay failed failureType={}", exception.getClass().getSimpleName());
        }
    }
}
