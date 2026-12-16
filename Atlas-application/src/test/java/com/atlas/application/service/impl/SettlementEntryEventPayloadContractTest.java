package com.atlas.application.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.atlas.application.provider.event.EventBrokerPublishers;
import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import com.atlas.application.provider.event.EventBrokerPublishers;
import com.atlas.order.dto.response.ReservationWorkflowResponse.ReservationEvent;
import org.junit.jupiter.api.Nested;

/**
 * 원장 항목 이벤트 topic 의 공개 계약(ADR-0103, ADR-0167)을 고정한다. 필드 이름, JSON 형식, key, 중복 제거 헤더, 보내는 순서를
 * 바꾸면 이 시험이 실패한다. 소비자(Atlas-application)의 {@code SettlementEntryEventConsumerTest}가 같은 JSON 을
 * 읽는다. 바꿔야 하면 하위 호환 여부를 먼저 정하고, 깨지는 변경이면 {@code SCHEMA_VERSION}을 올린 뒤 두 시험을 함께 고친다.
 */
class SettlementEntryEventPayloadContractTest {
    private static final UUID ENTRY = UUID.fromString("018f0000-0000-7000-8000-000000000011");
    private static final UUID SELLER = UUID.fromString("018f0000-0000-7000-8000-000000000012");
    private static final UUID JOURNAL = UUID.fromString("018f0000-0000-7000-8000-000000000013");
    private static final Instant RECORDED = Instant.parse("2026-12-01T01:02:03.456789Z");
    private static final Instant OCCURRED = Instant.parse("2026-12-01T01:02:03.457Z");

    private final List<ProducerRecord<String, String>> sent = new ArrayList<>();

    @Test
    void entryPayloadCarriesExactlyTheVersionedPublicFields() {
        publish(List.of(entry()), List.of());

        ProducerRecord<String, String> record = sent.getFirst();
        JsonNode payload = JsonMapper.builder().build().readTree(record.value());
        Map<String, String> fieldTypes = new LinkedHashMap<>();
        payload.properties().forEach(field -> fieldTypes.put(field.getKey(), field.getValue().getNodeType().name()));

        assertThat(fieldTypes).as("필드 집합과 JSON 형식").containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
                Map.entry("schemaVersion", "NUMBER"), Map.entry("eventId", "STRING"), Map.entry("kind", "STRING"),
                Map.entry("ledgerEntryId", "STRING"), Map.entry("sellerId", "STRING"),
                Map.entry("journalId", "STRING"), Map.entry("accountCode", "STRING"),
                Map.entry("entrySide", "STRING"), Map.entry("amountWon", "NUMBER"),
                Map.entry("recordedAt", "STRING"), Map.entry("txId", "NUMBER"), Map.entry("eventSeq", "NUMBER"),
                Map.entry("occurredAt", "STRING")));
        assertThat(payload.path("schemaVersion").asInt()).isEqualTo(1);
        assertThat(payload.path("eventId").asString()).isEqualTo(ENTRY.toString());
        assertThat(payload.path("kind").asString()).isEqualTo("ENTRY");
        assertThat(payload.path("ledgerEntryId").asString()).isEqualTo(ENTRY.toString());
        assertThat(payload.path("amountWon").asLong()).isEqualTo(9_700);
        assertThat(payload.path("txId").asLong()).isEqualTo(77);
        assertThat(payload.path("eventSeq").asLong()).isEqualTo(42);
        assertThat(Instant.parse(payload.path("recordedAt").asString())).as("ISO-8601 UTC, 마이크로초 보존")
                .isEqualTo(RECORDED);
        assertThat(record.key()).as("파티션 key = sellerId").isEqualTo(SELLER.toString());
        assertThat(new String(record.headers().lastHeader("event-id").value(), StandardCharsets.UTF_8))
                .as("중복 제거 헤더 = 항목 id").isEqualTo(ENTRY.toString());
        assertThat(new String(record.headers().lastHeader("schema-version").value(), StandardCharsets.UTF_8))
                .as("계약 버전 헤더").isEqualTo("1");
    }

    @Test
    void checksumPayloadCarriesExactlyTheVersionedPublicFieldsAndFollowsEveryEntry() {
        publish(List.of(entry()), List.of(new SettlementEntryEventResponse.Checksum(SELLER, 0, 0, 77, 42, 1, 9_700,
                -123_456_789L)));

        assertThat(sent).hasSize(2);
        assertThat(JsonMapper.builder().build().readTree(sent.get(0).value()).path("kind").asString())
                .as("항목이 대사 값보다 먼저 같은 key 로 나간다").isEqualTo("ENTRY");
        ProducerRecord<String, String> record = sent.get(1);
        JsonNode payload = JsonMapper.builder().build().readTree(record.value());
        Map<String, String> fieldTypes = new LinkedHashMap<>();
        payload.properties().forEach(field -> fieldTypes.put(field.getKey(), field.getValue().getNodeType().name()));

        assertThat(fieldTypes).containsExactlyInAnyOrderEntriesOf(Map.ofEntries(
                Map.entry("schemaVersion", "NUMBER"), Map.entry("eventId", "STRING"), Map.entry("kind", "STRING"),
                Map.entry("sellerId", "STRING"),
                Map.entry("fromTxId", "NUMBER"), Map.entry("fromEventSeq", "NUMBER"), Map.entry("toTxId", "NUMBER"),
                Map.entry("toEventSeq", "NUMBER"), Map.entry("entryCount", "NUMBER"),
                Map.entry("signedAmountWon", "NUMBER"), Map.entry("entryHash", "NUMBER")));
        assertThat(payload.path("kind").asString()).isEqualTo("CHECKSUM");
        assertThat(payload.path("eventId").asString())
                .as("판매자와 구간으로 정해지는 안정 eventId").isEqualTo(SELLER + ":checksum:0:0:77:42");
        assertThat(payload.path("entryHash").asLong()).isEqualTo(-123_456_789L);
        assertThat(record.key()).isEqualTo(SELLER.toString());
        assertThat(new String(record.headers().lastHeader("event-id").value(), StandardCharsets.UTF_8))
                .isEqualTo(payload.path("eventId").asString());
        assertThat(new String(record.headers().lastHeader("schema-version").value(), StandardCharsets.UTF_8))
                .isEqualTo("1");
    }

    private static SettlementEntryEventResponse.Entry entry() {
        return new SettlementEntryEventResponse.Entry(42, 77, ENTRY, SELLER, JOURNAL, "SELLER_PAYABLE", "CREDIT",
                9_700, RECORDED, OCCURRED);
    }

    private void publish(List<SettlementEntryEventResponse.Entry> entries,
            List<SettlementEntryEventResponse.Checksum> checksums) {
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
        when(kafka.send(ArgumentMatchers.<ProducerRecord<String, String>>any())).thenAnswer(invocation -> {
            sent.add(invocation.getArgument(0));
            return CompletableFuture.<SendResult<String, String>>completedFuture(null);
        });
        new EventBrokerPublishers.Settlement(kafka, "entries", Duration.ofSeconds(10)).publish(entries, checksums);
    }

    @Nested
    static class ReservationEventPayloadContractTest {

        private static final UUID WORKFLOW = UUID.fromString("018f0000-0000-7000-8000-000000000001");
        private static final UUID ORDER = UUID.fromString("018f0000-0000-7000-8000-000000000002");
        private static final Instant OCCURRED = Instant.parse("2026-11-27T01:02:03.456789Z");

        private final List<ProducerRecord<String, String>> sent = new ArrayList<>();

        @Test
        void payloadCarriesExactlyTheVersionedPublicFields() {
            publish(new ReservationEvent(42, 7, WORKFLOW, ORDER, 3, "RESERVATION_CLAIMED", "LOCATION_TIMEOUT", OCCURRED));

            ProducerRecord<String, String> record = sent.getFirst();
            JsonNode payload = JsonMapper.builder().build().readTree(record.value());
            Map<String, String> fieldTypes = new LinkedHashMap<>();
            payload.properties().forEach(field -> fieldTypes.put(field.getKey(), field.getValue().getNodeType().name()));

            assertThat(fieldTypes).as("필드 집합과 JSON 형식").containsExactlyInAnyOrderEntriesOf(Map.of(
                    "schemaVersion", "NUMBER",
                    "eventId", "STRING",
                    "eventSeq", "NUMBER",
                    "workflowId", "STRING",
                    "orderId", "STRING",
                    "aggregateVersion", "NUMBER",
                    "eventType", "STRING",
                    "lastErrorCode", "STRING",
                    "occurredAt", "STRING"));
            assertThat(payload.path("schemaVersion").asInt()).isEqualTo(1);
            assertThat(payload.path("eventId").asString()).isEqualTo(WORKFLOW + ":3");
            assertThat(payload.path("eventSeq").asLong()).isEqualTo(42);
            assertThat(payload.path("workflowId").asString()).isEqualTo(WORKFLOW.toString());
            assertThat(payload.path("orderId").asString()).isEqualTo(ORDER.toString());
            assertThat(payload.path("aggregateVersion").asLong()).isEqualTo(3);
            assertThat(payload.path("eventType").asString()).isEqualTo("RESERVATION_CLAIMED");
            assertThat(payload.path("lastErrorCode").asString()).isEqualTo("LOCATION_TIMEOUT");
            assertThat(Instant.parse(payload.path("occurredAt").asString())).as("ISO-8601 UTC, 마이크로초 보존")
                    .isEqualTo(OCCURRED);
            assertThat(record.key()).as("파티션 key = workflowId(같은 workflow 순서 유지)").isEqualTo(WORKFLOW.toString());
            assertThat(new String(record.headers().lastHeader("event-id").value(), StandardCharsets.UTF_8))
                    .as("중복 제거 헤더").isEqualTo(WORKFLOW + ":3");
            assertThat(new String(record.headers().lastHeader("schema-version").value(), StandardCharsets.UTF_8))
                    .as("계약 버전 헤더").isEqualTo("1");
        }

        @Test
        void absentErrorCodeIsAnExplicitNull() {
            publish(new ReservationEvent(1, 1, WORKFLOW, ORDER, 1, "RESERVATION_PENDING", null, OCCURRED));

            JsonNode payload = JsonMapper.builder().build().readTree(sent.getFirst().value());
            assertThat(payload.has("lastErrorCode")).as("필드를 빼지 않고 null로 싣는다").isTrue();
            assertThat(payload.get("lastErrorCode").isNull()).isTrue();
        }

        private void publish(ReservationEvent event) {
            @SuppressWarnings("unchecked")
            KafkaTemplate<String, String> kafka = mock(KafkaTemplate.class);
            when(kafka.send(ArgumentMatchers.<ProducerRecord<String, String>>any())).thenAnswer(invocation -> {
                sent.add(invocation.getArgument(0));
                return CompletableFuture.<SendResult<String, String>>completedFuture(null);
            });
            new EventBrokerPublishers.Reservation(kafka, "events", Duration.ofSeconds(10)).publish(List.of(event));
        }

    }
}
