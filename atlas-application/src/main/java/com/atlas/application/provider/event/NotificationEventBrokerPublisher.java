package com.atlas.application.provider.event;

import com.atlas.account.dto.response.AccountResponse;
import com.atlas.account.service.AccountNotificationPublisher;
import com.atlas.application.service.AuditEventPublisher;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 알림 요청과 감사 이벤트를 Kafka topic에 보낸다(ADR-0169, EXP-191). 한 묶음을 전부 보낸 뒤 모든 broker ack를 기다리고,
 * 하나라도 실패하거나 시간이 지나면 예외를 던져 호출자가 행을 지우거나 cursor를 옮기지 못하게 한다.
 *
 * <p>알림의 key는 accountId라 같은 계정의 요청은 같은 파티션에서 순서가 유지되고, 감사의 key는 aggregateId다(감사 payload
 * 계약은 {@code NotificationEventRelayScheduler}가 만든다). 이벤트 식별은
 * header가 아니라 payload의 {@code eventId}로 한다. DLQ topic에서 console 도구로 되돌려 보내도 식별이 남기 위해서다.
 * 소비자는 모르는 {@code schemaVersion}을 건너뛰지 말고 멈춰야 한다.
 */
@Component
@ConditionalOnProperty(name = "atlas.notification.relay.enabled", havingValue = "true")
public class NotificationEventBrokerPublisher implements AccountNotificationPublisher, AuditEventPublisher {
    /** payload {@code schemaVersion}. 이름·형식·뜻을 바꾸거나 필드를 지울 때만 올린다. */
    public static final int SCHEMA_VERSION = 1;

    private final KafkaTemplate<String, String> kafka;
    private final String notificationTopic;
    private final String auditTopic;
    private final Duration awaitTimeout;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public NotificationEventBrokerPublisher(
            @Qualifier("notificationEventKafkaTemplate") KafkaTemplate<String, String> kafka,
            @Value("${atlas.notification.topic:atlas.notification.events}") String notificationTopic,
            @Value("${atlas.audit.topic:atlas.audit.events}") String auditTopic,
            @Value("${atlas.notification.relay.send-timeout:PT10S}") Duration sendTimeout) {
        if (notificationTopic.isBlank() || auditTopic.isBlank()) throw new IllegalArgumentException("Invalid topic");
        this.kafka = kafka;
        this.notificationTopic = notificationTopic;
        this.auditTopic = auditTopic;
        // producer의 delivery timeout이 먼저 실패를 알리도록 조금 더 기다린다.
        this.awaitTimeout = sendTimeout.plusSeconds(1);
    }

    @Override
    public void publish(List<AccountResponse.NotificationRequest> batch) {
        List<CompletableFuture<?>> sends = new ArrayList<>(batch.size());
        for (AccountResponse.NotificationRequest request : batch) {
            String payload = mapper.writeValueAsString(new NotificationPayload(SCHEMA_VERSION, request.eventId(),
                    request.accountId().toString(), request.purpose(), request.requestedAt().toString()));
            sends.add(kafka.send(new ProducerRecord<>(notificationTopic, request.accountId().toString(), payload)));
        }
        await(sends);
    }

    @Override
    public void publishAudit(List<Map.Entry<String, String>> keyedPayloads) {
        List<CompletableFuture<?>> sends = new ArrayList<>(keyedPayloads.size());
        for (Map.Entry<String, String> keyed : keyedPayloads) {
            sends.add(kafka.send(new ProducerRecord<>(auditTopic, keyed.getKey(), keyed.getValue())));
        }
        await(sends);
    }

    private void await(List<CompletableFuture<?>> sends) {
        kafka.flush();
        try {
            CompletableFuture.allOf(sends.toArray(new CompletableFuture<?>[0]))
                    .get(awaitTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Notification event publish interrupted", exception);
        } catch (ExecutionException | TimeoutException exception) {
            throw new IllegalStateException("Notification event publish failed", exception);
        }
    }

    /** 알림 topic의 JSON 계약. 토큰·수신 주소는 싣지 않는다(ADR-0102 결정 3). */
    public record NotificationPayload(int schemaVersion, String eventId, String accountId, String purpose,
            String requestedAt) {
    }
}
