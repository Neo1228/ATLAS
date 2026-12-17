package com.atlas.application.service;

import com.atlas.account.service.AccountNotificationPublisher;
import com.atlas.account.service.AccountNotificationService;
import com.atlas.application.persistence.projection.DomainAuditEventRow;
import com.atlas.application.repository.DomainAuditEventRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 알림 outbox와 감사 로그를 Kafka로 내보내는 relay worker(ADR-0169, EXP-191). 기본은 꺼져 있다.
 *
 * <p>알림은 outbox 행을 청구해 보낸 뒤 지우고, 감사는 xmin 안전 cursor를 lease를 쥔 relay 하나만 옮긴다. 둘 다 Kafka 전송은
 * DB transaction 밖에서 하고, 전송 실패나 cursor 전진 전 종료는 중복(같은 eventId)으로만 나타나며 유실은 없다. 켜는 JVM에서는
 * DB 알림 worker({@code atlas.account.notification.worker.enabled})를 꺼서 같은 행을 둘이 가져가지 않게 한다.
 */
@Component
@ConditionalOnProperty(name = "atlas.notification.relay.enabled", havingValue = "true")
public class NotificationEventRelayScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger(NotificationEventRelayScheduler.class);
    /** 감사 topic payload {@code schemaVersion}. 이름·형식·뜻을 바꾸거나 필드를 지울 때만 올린다. */
    public static final int SCHEMA_VERSION = 1;
    private static final String AUDIT_GROUP = "kafka-relay";
    private static final String PUBLISHED_METRIC = "atlas.notification.relay.published";
    private static final String FAILURES_METRIC = "atlas.notification.relay.failures";
    private static final Duration FAILURE_LOG_INTERVAL = Duration.ofMinutes(1);
    /** 한 poll에서 연속으로 비울 수 있는 묶음 수. 밀린 행을 따라잡되 scheduler thread를 독점하지 않는다. */
    private static final int MAX_BATCHES_PER_POLL = 20;

    private final AccountNotificationService notifications;
    private final DomainAuditEventRepository auditEvents;
    private final AccountNotificationPublisher notificationPublisher;
    private final AuditEventPublisher auditPublisher;
    private final MeterRegistry meters;
    private final int batchSize;
    private final Duration auditLease;
    private final AtomicLong nextFailureLogNanos = new AtomicLong();
    private final JsonMapper mapper = JsonMapper.builder().build();

    public NotificationEventRelayScheduler(AccountNotificationService notifications,
            DomainAuditEventRepository auditEvents, AccountNotificationPublisher notificationPublisher,
            AuditEventPublisher auditPublisher, MeterRegistry meters,
            @Value("${atlas.notification.relay.batch-size:200}") int batchSize,
            @Value("${atlas.notification.relay.lease-duration:PT30S}") Duration auditLease,
            @Value("${atlas.notification.relay.send-timeout:PT10S}") Duration sendTimeout) {
        if (batchSize < 1 || batchSize > 2000) throw new IllegalArgumentException("Invalid notification relay batch size");
        // 전송이 lease보다 오래 걸리면 다른 replica가 같은 묶음을 겹쳐 보낸다. 중복은 소비자가 거르지만 의도한 경로가 아니다.
        // BatchSender는 덩어리마다 awaitTimeout을 기다린 뒤 경과를 확인하므로 마지막 덩어리까지 최악 두 배가 걸린다.
        if (auditLease.compareTo(sendTimeout.multipliedBy(2).plusSeconds(5)) < 0) {
            throw new IllegalArgumentException(
                    "Notification relay lease must exceed twice the send timeout by 5 seconds");
        }
        this.notifications = notifications;
        this.auditEvents = auditEvents;
        this.notificationPublisher = notificationPublisher;
        this.auditPublisher = auditPublisher;
        this.meters = meters;
        this.batchSize = batchSize;
        this.auditLease = auditLease;
        Gauge.builder("atlas.domain.audit.relay.lag_events", auditEvents,
                        repository -> repository.lagEvents(AUDIT_GROUP))
                .description("감사 relay cursor 뒤에 남은 이벤트 수").register(meters);
        Gauge.builder("atlas.domain.audit.relay.oldest_lag_seconds", auditEvents,
                        repository -> repository.oldestLagSeconds(AUDIT_GROUP))
                .baseUnit("seconds").description("감사 relay backlog 중 가장 오래된 이벤트의 나이").register(meters);
        Gauge.builder("atlas.notification.relay.oldest_pending_age_seconds", notifications,
                        service -> service.backlog().oldestPendingAge().toSeconds())
                .baseUnit("seconds")
                .description("Kafka relay를 기다리는 알림 outbox 중 가장 오래된 행의 나이")
                .register(meters);
        Gauge.builder("atlas.domain.audit.relay.stalled_seconds", auditEvents,
                        DomainAuditEventRepository::stalledSeconds)
                .baseUnit("seconds")
                .description("커밋됐지만 오래 열린 transaction의 xmin horizon 때문에 읽지 못하는 감사 이벤트 나이")
                .register(meters);
    }

    @Scheduled(fixedDelayString = "${atlas.notification.relay.poll-interval:PT0.1S}",
            scheduler = "notificationEventTaskScheduler")
    public void relayNotifications() {
        try {
            for (int batches = 0; batches < MAX_BATCHES_PER_POLL; batches++) {
                int published = notifications.relayDue(batchSize, notificationPublisher);
                if (published > 0) {
                    Counter.builder(PUBLISHED_METRIC).tag("kind", "notification").register(meters).increment(published);
                }
                if (published < batchSize) return;
            }
        } catch (RuntimeException exception) {
            failed("notification", exception);
        }
    }

    @Scheduled(fixedDelayString = "${atlas.notification.relay.poll-interval:PT0.1S}",
            scheduler = "notificationEventTaskScheduler")
    public void relayAudit() {
        try {
            for (int batches = 0; batches < MAX_BATCHES_PER_POLL; batches++) {
                int published = relayAuditBatch();
                if (published > 0) {
                    Counter.builder(PUBLISHED_METRIC).tag("kind", "audit").register(meters).increment(published);
                }
                if (published < batchSize) return;
            }
        } catch (RuntimeException exception) {
            failed("audit", exception);
        }
    }

    /** lease 선점, 읽기, 전송, fenced cursor 전진. 전송이 실패하면 cursor가 그대로라 같은 묶음을 다시 보낸다. */
    private int relayAuditBatch() {
        UUID leaseToken = UUID.randomUUID();
        if (!auditEvents.claimLease(AUDIT_GROUP, leaseToken, auditLease)) return 0;
        try {
            List<DomainAuditEventRow> batch = auditEvents.readNext(AUDIT_GROUP, batchSize);
            if (batch.isEmpty()) {
                auditEvents.releaseLease(AUDIT_GROUP, leaseToken);
                return 0;
            }
            auditPublisher.publishAudit(batch.stream().map(this::toKeyedPayload).toList());
            return auditEvents.advanceFenced(AUDIT_GROUP, batch.get(batch.size() - 1), leaseToken) ? batch.size() : 0;
        } catch (RuntimeException exception) {
            try {
                auditEvents.releaseLease(AUDIT_GROUP, leaseToken);
            } catch (RuntimeException releaseFailure) {
                // lease는 만료로도 풀리므로 반납 실패는 원래 실패에 덧붙이기만 한다.
                exception.addSuppressed(releaseFailure);
            }
            throw exception;
        }
    }

    private Map.Entry<String, String> toKeyedPayload(DomainAuditEventRow row) {
        return Map.entry(row.aggregateId(), mapper.writeValueAsString(new AuditPayload(SCHEMA_VERSION, row.eventId(),
                row.txId(), row.occurredAt(), row.sourceTable(), row.sourceId(), row.eventType(), row.aggregateType(),
                row.aggregateId(), row.actor(), row.payloadJson())));
    }

    private void failed(String kind, RuntimeException exception) {
        Counter.builder(FAILURES_METRIC).tag("kind", kind).register(meters).increment();
        long now = System.nanoTime();
        long next = nextFailureLogNanos.get();
        if ((next == 0 || now - next >= 0) && nextFailureLogNanos.compareAndSet(next, now + FAILURE_LOG_INTERVAL.toNanos())) {
            LOGGER.warn("Notification event relay failed; kind={}, failureType={}", kind,
                    exception.getClass().getSimpleName());
        }
    }

    /** 감사 topic의 JSON 계약. {@code payload}는 원본 행 jsonb의 원문이다. */
    public record AuditPayload(int schemaVersion, String eventId, String txId, String occurredAt, String sourceTable,
            String sourceId, String eventType, String aggregateType, String aggregateId, String actor, String payload) {
    }
}
