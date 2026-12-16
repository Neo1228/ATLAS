package com.atlas.application.provider.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.account.dto.response.AccountResponse;
import com.atlas.catalog.dto.response.ProductChangeResponse;
import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

/**
 * 모든 이벤트 stream이 공통 봉투 헤더를 갖는지 고정한다(ADR-0103, ADR-0179): 중복 제거용 {@code event-id}와 계약
 * {@code schema-version}이 payload와 같은 값으로 모든 레코드에 실린다. 대사 값처럼 원래 단일 항목 id가 없는 이벤트도
 * 재시도할 때 같은 안정 eventId를 쓴다.
 */
class EventBrokerPublishersEnvelopeTest {
    private final List<ProducerRecord<String, String>> sent = new ArrayList<>();

    @Test
    void notificationAndAuditRecordsCarryEventIdAndSchemaVersionHeaders() {
        EventBrokerPublishers.Notification publisher =
                new EventBrokerPublishers.Notification(kafka(), "atlas.notification.events", "atlas.audit.events",
                        Duration.ofSeconds(10));
        UUID account = UUID.fromString("018f0000-0000-7000-8000-000000000021");
        String notificationId = account + ":EMAIL_VERIFICATION:1234";

        publisher.publish(List.of(new AccountResponse.NotificationRequest(notificationId, account,
                "EMAIL_VERIFICATION", Instant.parse("2026-12-16T00:00:01Z"))));
        publisher.publishAudit(List.of(Map.entry("aggregate-1",
                "{\"schemaVersion\":1,\"eventId\":\"018f0000-0000-7000-8000-000000000022\",\"eventType\":\"TEST\"}")));

        assertThat(sent).hasSize(2);
        ProducerRecord<String, String> notification = sent.get(0);
        assertThat(header(notification, EventBrokerPublishers.EVENT_ID_HEADER)).isEqualTo(notificationId);
        assertThat(header(notification, EventBrokerPublishers.SCHEMA_VERSION_HEADER)).isEqualTo("1");
        assertThat(header(sent.get(1), EventBrokerPublishers.EVENT_ID_HEADER))
                .as("감사 헤더는 payload eventId와 같다").isEqualTo("018f0000-0000-7000-8000-000000000022");
        assertThat(header(sent.get(1), EventBrokerPublishers.SCHEMA_VERSION_HEADER)).isEqualTo("1");
    }

    @Test
    void productChangeRecordsCarryTheOutboxRowIdAndSchemaVersion() {
        @SuppressWarnings("unchecked")
        Producer<String, String> producer = mock(Producer.class);
        when(producer.send(ArgumentMatchers.<ProducerRecord<String, String>>any())).thenAnswer(invocation -> {
            sent.add(invocation.getArgument(0));
            return CompletableFuture.completedFuture(null);
        });
        UUID product = UUID.fromString("018f0000-0000-7000-8000-000000000031");
        ProductChangeResponse change = new ProductChangeResponse(ProductChangeResponse.SCHEMA_VERSION, 42L, product, 3L,
                UUID.randomUUID(), null, "상품", "설명", "ACTIVE", true, Instant.parse("2026-12-16T00:00:02Z"));

        new EventBrokerPublishers.ProductChange(producer, "atlas.catalog.product-changes", Duration.ofSeconds(10))
                .publish(List.of(change));

        assertThat(sent).hasSize(1);
        ProducerRecord<String, String> record = sent.getFirst();
        assertThat(record.key()).isEqualTo(product.toString());
        assertThat(header(record, EventBrokerPublishers.EVENT_ID_HEADER)).isEqualTo("42");
        assertThat(header(record, EventBrokerPublishers.SCHEMA_VERSION_HEADER)).isEqualTo("1");
    }

    @Test
    void settlementChecksumEventIdIsStableAcrossRetriesAndDistinctPerRange() {
        EventBrokerPublishers.Settlement publisher =
                new EventBrokerPublishers.Settlement(kafka(), "atlas.settlement.ledger-entries", Duration.ofSeconds(10));
        UUID seller = UUID.fromString("018f0000-0000-7000-8000-000000000041");
        SettlementEntryEventResponse.Checksum checksum =
                new SettlementEntryEventResponse.Checksum(seller, 0, 0, 77, 42, 1, 9_700, -123_456_789L);
        SettlementEntryEventResponse.Checksum otherRange =
                new SettlementEntryEventResponse.Checksum(seller, 0, 0, 78, 43, 2, 19_400, -123_456_789L);

        publisher.publish(List.of(), List.of(checksum));
        publisher.publish(List.of(), List.of(checksum));
        publisher.publish(List.of(), List.of(otherRange));

        assertThat(sent).hasSize(3);
        String expected = seller + ":checksum:0:0:77:42";
        assertThat(header(sent.get(0), EventBrokerPublishers.EVENT_ID_HEADER)).isEqualTo(expected);
        assertThat(header(sent.get(1), EventBrokerPublishers.EVENT_ID_HEADER))
                .as("같은 구간을 다시 계산해도 같은 eventId").isEqualTo(expected);
        assertThat(header(sent.get(2), EventBrokerPublishers.EVENT_ID_HEADER)).isNotEqualTo(expected);
        assertThat(sent).allSatisfy(record ->
                assertThat(header(record, EventBrokerPublishers.SCHEMA_VERSION_HEADER)).isEqualTo("1"));
    }

    @Test
    void auditPayloadWithoutEventIdIsRejectedBeforeAnyRecordIsSent() {
        EventBrokerPublishers.Notification publisher =
                new EventBrokerPublishers.Notification(kafka(), "atlas.notification.events", "atlas.audit.events",
                        Duration.ofSeconds(10));

        assertThatThrownBy(() -> publisher.publishAudit(List.of(Map.entry("aggregate-1", "{\"schemaVersion\":1}"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("eventId");
        assertThat(sent).isEmpty();
    }

    private KafkaTemplate<String, String> kafka() {
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> template = mock(KafkaTemplate.class);
        when(template.send(ArgumentMatchers.<ProducerRecord<String, String>>any())).thenAnswer(invocation -> {
            sent.add(invocation.getArgument(0));
            return CompletableFuture.<SendResult<String, String>>completedFuture(null);
        });
        return template;
    }

    private static String header(ProducerRecord<String, String> record, String name) {
        return new String(record.headers().lastHeader(name).value(), StandardCharsets.UTF_8);
    }
}
