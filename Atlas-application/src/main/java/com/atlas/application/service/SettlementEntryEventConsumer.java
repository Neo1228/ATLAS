package com.atlas.application.service;

import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import com.atlas.settlement.dto.response.SettlementProjectionResponse;
import com.atlas.settlement.service.SettlementProjectionService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 원장 항목 이벤트 topic 의 소비자(ADR-0167). poll 한 번의 레코드를 도착 순서대로 해석해 서비스에 넘긴다.
 *
 * <p>모르는 {@code schemaVersion}이나 {@code kind}는 건너뛰지 않고 예외를 던져 멈춘다(ADR-0103: 소비자는 모르는 버전에서
 * 정지). 예외가 나면 container 의 오류 처리기가 같은 묶음을 계속 다시 시도하고 offset 은 커밋되지 않는다.
 */
@Component
@ConditionalOnProperty(name = "atlas.settlement.projection.enabled", havingValue = "true")
public class SettlementEntryEventConsumer {
    static final int SUPPORTED_SCHEMA_VERSION = 1;
    private final SettlementProjectionService projection;
    private final Clock clock;
    private final Counter applied;
    private final Counter duplicates;
    private final Counter matched;
    private final Counter drifted;
    private final Timer lag;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public SettlementEntryEventConsumer(SettlementProjectionService projection, Clock clock, MeterRegistry meters) {
        this.projection = projection;
        this.clock = clock;
        this.applied = Counter.builder("atlas.settlement.projection.entries.applied").register(meters);
        this.duplicates = Counter.builder("atlas.settlement.projection.entries.duplicate").register(meters);
        this.matched = Counter.builder("atlas.settlement.projection.checksum.match").register(meters);
        this.drifted = Counter.builder("atlas.settlement.projection.checksum.drift").register(meters);
        this.lag = Timer.builder("atlas.settlement.projection.lag")
                .description("원장 항목 삽입부터 투영 적용까지")
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofMinutes(10))
                .register(meters);
    }

    @KafkaListener(topics = "${atlas.settlement.projection.consumer.topic:atlas.settlement.ledger-entries}",
            groupId = "${atlas.settlement.projection.consumer.group-id:Atlas-settlement-projection}",
            concurrency = "${atlas.settlement.projection.consumer.concurrency:4}",
            containerFactory = "settlementProjectionListenerFactory")
    public void consume(List<ConsumerRecord<String, String>> records) {
        List<SettlementEntryEventResponse> messages = new ArrayList<>(records.size());
        for (ConsumerRecord<String, String> record : records) {
            messages.add(parse(record.value()));
        }
        record(projection.process(messages));
    }

    private void record(SettlementProjectionResponse.Batch batch) {
        applied.increment(batch.applied());
        duplicates.increment(batch.duplicates());
        matched.increment(batch.matched());
        drifted.increment(batch.drifted());
        Instant now = clock.instant();
        batch.oldestOccurredAt().forEach(oldest -> lag.record(Duration.between(oldest, now).abs()));
    }

    SettlementEntryEventResponse parse(String json) {
        JsonNode node;
        try {
            node = mapper.readTree(json);
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("Settlement entry event is not valid JSON", exception);
        }
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("Settlement entry event must be a JSON object");
        }
        JsonNode versionNode = node.get("schemaVersion");
        int version = versionNode != null && versionNode.isIntegralNumber() ? versionNode.intValue() : -1;
        if (version != SUPPORTED_SCHEMA_VERSION) {
            throw new IllegalStateException("Unsupported settlement entry event schemaVersion " + version);
        }
        JsonNode kindNode = node.get("kind");
        String kind = kindNode != null && kindNode.isString() ? kindNode.asString() : "";
        return switch (kind) {
            case "ENTRY" -> new SettlementEntryEventResponse.Entry(requiredLong(node, "eventSeq"),
                    requiredLong(node, "txId"), requiredUuid(node, "ledgerEntryId"),
                    requiredUuid(node, "sellerId"), requiredUuid(node, "journalId"),
                    requiredText(node, "accountCode"), requiredText(node, "entrySide"),
                    requiredLong(node, "amountWon"), requiredInstant(node, "recordedAt"),
                    requiredInstant(node, "occurredAt"));
            case "CHECKSUM" -> new SettlementEntryEventResponse.Checksum(requiredUuid(node, "sellerId"),
                    requiredLong(node, "fromTxId"), requiredLong(node, "fromEventSeq"),
                    requiredLong(node, "toTxId"), requiredLong(node, "toEventSeq"),
                    requiredLong(node, "entryCount"), requiredLong(node, "signedAmountWon"),
                    requiredLong(node, "entryHash"));
            default -> throw new IllegalStateException("Unsupported settlement entry event kind " + kind);
        };
    }

    private static String requiredText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isString() || value.asString().isBlank()) {
            throw new IllegalArgumentException("Settlement entry event field is missing: " + field);
        }
        return value.asString();
    }

    private static long requiredLong(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) {
            throw new IllegalArgumentException("Settlement entry event number is invalid: " + field);
        }
        return value.asLong();
    }

    private static UUID requiredUuid(JsonNode node, String field) {
        try {
            return UUID.fromString(requiredText(node, field));
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("Settlement entry event uuid is invalid: " + field, exception);
        }
    }

    private static Instant requiredInstant(JsonNode node, String field) {
        try {
            return Instant.parse(requiredText(node, field));
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException("Settlement entry event timestamp is invalid: " + field, exception);
        }
    }
}
