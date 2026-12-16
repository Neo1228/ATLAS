package com.atlas.application.service;

import com.atlas.account.dto.response.AccountResponse;
import com.atlas.account.service.AccountNotificationService;
import com.atlas.application.exception.EventInFlightException;
import com.atlas.application.model.EventInboxClaim;
import com.atlas.application.repository.EventInboxRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 알림·감사 topic의 consumer group(ADR-0169, EXP-191). 기본은 꺼져 있고 별도 JVM에서 켠다.
 *
 * <p>한 record의 순서는 inbox 청구, 효과, inbox 완료, 그 뒤 offset commit이다. commit이 맨 마지막이라 효과 도중에 죽으면
 * 같은 record가 다시 오고, inbox가 이미 끝난 이벤트는 효과 없이 건너뛴다. 알림의 효과(SMTP 전송)는 inbox 완료 기록과 한
 * transaction일 수 없어서, SMTP가 받은 뒤 완료를 기록하기 전에 죽으면 임대 기한 뒤 한 통이 더 나간다(최소 한 번 전달의
 * 남은 창, 소비자 하나당 처리 중인 record 하나가 상한이다). 감사의 효과는 inbox 기록 자체라 한 문장으로 끝나 창이 없다.
 *
 * <p>예외는 호출자(container error handler)가 분류한다. {@link IllegalArgumentException}(깨진 payload, 없는 계정,
 * 모르는 schemaVersion)은 재시도 없이 DLQ, 나머지(SMTP·DB 장애)는 backoff 재시도 뒤 DLQ, {@link EventInFlightException}은
 * 임대가 끝날 때까지 고정 간격 대기다.
 */
@Component
@ConditionalOnProperty(name = "atlas.notification.consumer.enabled", havingValue = "true")
public class NotificationEventConsumer {
    static final String NOTIFICATION_CONSUMER = "account-notification";
    static final String AUDIT_CONSUMER = "domain-audit";
    private static final Logger LOGGER = LoggerFactory.getLogger(NotificationEventConsumer.class);
    private static final int SUPPORTED_SCHEMA_VERSION = 1;
    private static final String OUTCOMES_METRIC = "atlas.notification.consumer.outcomes";

    private final AccountNotificationService notifications;
    private final EventInboxRepository inbox;
    private final MeterRegistry meters;
    private final Duration inboxLease;
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final Map<String, Counter> outcomes = new ConcurrentHashMap<>();
    private final Timer notificationProcess;
    private final Timer auditProcess;
    private final Timer endToEnd;

    public NotificationEventConsumer(AccountNotificationService notifications, EventInboxRepository inbox,
            MeterRegistry meters,
            @Value("${atlas.notification.consumer.inbox-lease:PT2M}") Duration inboxLease) {
        if (inboxLease == null || inboxLease.isZero() || inboxLease.isNegative()) {
            throw new IllegalArgumentException("Invalid notification inbox lease");
        }
        this.notifications = notifications;
        this.inbox = inbox;
        this.meters = meters;
        this.inboxLease = inboxLease;
        this.notificationProcess = processTimer(NOTIFICATION_CONSUMER);
        this.auditProcess = processTimer(AUDIT_CONSUMER);
        this.endToEnd = Timer.builder("atlas.notification.consumer.end_to_end").publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(10)).maximumExpectedValue(Duration.ofMinutes(10))
                .register(meters);
        Gauge.builder("atlas.event.inbox.claimed", inbox, EventInboxRepository::claimedCount)
                .description("처리 중인 event_inbox CLAIMED 행 수").register(meters);
        Gauge.builder("atlas.event.inbox.done", inbox, EventInboxRepository::doneCount)
                .description("중복 제거 완료 event_inbox DONE 행 수").register(meters);
        Gauge.builder("atlas.event.inbox.expired_leases", inbox,
                        repository -> repository.expiredLeaseCount(inboxLease))
                .description("임대가 끝났지만 CLAIMED로 남은 event_inbox 행 수").register(meters);
        Gauge.builder("atlas.event.inbox.oldest_claimed_age_seconds", inbox,
                        EventInboxRepository::oldestClaimedAgeSeconds)
                .baseUnit("seconds").description("가장 오래된 CLAIMED inbox 청구의 나이").register(meters);
        Gauge.builder("atlas.event.inbox.oldest_done_age_seconds", inbox,
                        EventInboxRepository::oldestDoneAgeSeconds)
                .baseUnit("seconds").description("가장 오래된 DONE inbox 행의 나이").register(meters);
    }

    @KafkaListener(id = "atlas-notification-listener", topics = "${atlas.notification.topic:atlas.notification.events}",
            groupId = "${atlas.notification.consumer.notification-group:atlas-notification-consumer}",
            containerFactory = "notificationEventListenerFactory")
    public void onNotification(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        Timer.Sample sample = Timer.start(meters);
        JsonNode event = parse(record.value());
        String eventId = required(event, "eventId");
        EventEnvelopeHeaders.verify(record, eventId, SUPPORTED_SCHEMA_VERSION);
        UUID accountId = uuid(required(event, "accountId"));
        String purpose = required(event, "purpose");
        Instant requestedAt = instant(required(event, "requestedAt"));

        UUID claimant = UUID.randomUUID();
        EventInboxClaim claim = inbox.claim(NOTIFICATION_CONSUMER, eventId, claimant, inboxLease);
        if (claim == EventInboxClaim.IN_FLIGHT) {
            outcome(NOTIFICATION_CONSUMER, "in_flight");
            throw new EventInFlightException("event is being processed by another consumer");
        }
        if (claim == EventInboxClaim.DUPLICATE) {
            outcome(NOTIFICATION_CONSUMER, "duplicate");
            acknowledgment.acknowledge();
            return;
        }
        AccountResponse.NotificationDelivery delivery;
        try {
            delivery = notifications.deliver(accountId, purpose, requestedAt);
        } catch (RuntimeException failure) {
            try {
                inbox.release(NOTIFICATION_CONSUMER, eventId, claimant);
            } catch (RuntimeException releaseFailure) {
                failure.addSuppressed(releaseFailure);
            }
            outcome(NOTIFICATION_CONSUMER, "failed");
            throw failure;
        }
        boolean completed = inbox.complete(NOTIFICATION_CONSUMER, eventId, claimant, delivery.outcome());
        outcome(NOTIFICATION_CONSUMER, completed ? delivery.outcome() : "completion_lost");
        if (!completed) {
            // 완료를 기록하지 못했는데 offset까지 커밋하면 현재 청구자가 죽었을 때 이벤트가 유실된다.
            // 다른 소비자가 임대를 이어받도록 acknowledgement 없이 재시도 대기로 돌린다.
            LOGGER.warn("Notification inbox lease lost before completion eventId={}", eventId);
            throw new EventInFlightException("notification inbox lease was lost before completion");
        }
        if (delivery.sent()) endToEnd.record(delivery.sinceRequested());
        sample.stop(notificationProcess);
        acknowledgment.acknowledge();
    }

    @KafkaListener(id = "atlas-audit-listener", topics = "${atlas.audit.topic:atlas.audit.events}",
            groupId = "${atlas.notification.consumer.audit-group:atlas-audit-consumer}",
            concurrency = "${atlas.notification.consumer.audit-concurrency:1}",
            containerFactory = "notificationEventListenerFactory")
    public void onAudit(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        Timer.Sample sample = Timer.start(meters);
        JsonNode event = parse(record.value());
        String eventId = required(event, "eventId");
        EventEnvelopeHeaders.verify(record, eventId, SUPPORTED_SCHEMA_VERSION);
        required(event, "eventType");
        required(event, "aggregateId");
        boolean recorded = inbox.recordDone(AUDIT_CONSUMER, eventId, "recorded");
        outcome(AUDIT_CONSUMER, recorded ? "recorded" : "duplicate");
        sample.stop(auditProcess);
        acknowledgment.acknowledge();
    }

    private void outcome(String consumer, String outcome) {
        outcomes.computeIfAbsent(consumer + "|" + outcome, ignored -> Counter.builder(OUTCOMES_METRIC)
                .tag("consumer", consumer).tag("outcome", outcome).register(meters)).increment();
    }

    private Timer processTimer(String consumer) {
        return Timer.builder("atlas.notification.consumer.process").tag("consumer", consumer)
                .publishPercentileHistogram().minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofSeconds(30)).register(meters);
    }

    private JsonNode parse(String value) {
        JsonNode event;
        try {
            event = mapper.readTree(value);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("event payload is not valid JSON");
        }
        if (event == null || !event.isObject() || !event.path("schemaVersion").isInt()
                || event.get("schemaVersion").asInt() != SUPPORTED_SCHEMA_VERSION) {
            throw new IllegalArgumentException("event schemaVersion is missing or unsupported");
        }
        return event;
    }

    private static String required(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || !value.isString() || value.asString().isBlank()) {
            throw new IllegalArgumentException("event field is missing: " + field);
        }
        return value.asString();
    }

    private static UUID uuid(String value) {
        return UUID.fromString(value);
    }

    private static Instant instant(String value) {
        try {
            return Instant.parse(value);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("event timestamp is invalid");
        }
    }
}
