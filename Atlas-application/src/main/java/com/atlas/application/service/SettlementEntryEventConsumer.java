package com.atlas.application.service;

import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import com.atlas.settlement.dto.response.SettlementProjectionResponse;
import com.atlas.settlement.service.SettlementProjectionService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 원장 항목 이벤트 topic 의 소비자(ADR-0167). poll 한 번의 레코드를 도착 순서대로 해석해 서비스에 넘긴다.
 *
 * <p>모르는 {@code schemaVersion}이나 {@code kind}는 건너뛰지 않고 예외를 던져 멈춘다(ADR-0103: 소비자는 모르는 버전에서
 * 정지). 깨진 JSON·필드 누락처럼 읽을 수 없는 레코드는 원문과 위치를 {@code <topic>.dlq}로 보존한 뒤 나머지 레코드를
 * 계속 처리한다. DLQ 전송이 실패하면 예외를 올려 offset을 커밋하지 않는다.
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
    private final Counter deadLettered;
    private final Timer lag;
    private final EventDeadLetterPublisher deadLetterPublisher;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public SettlementEntryEventConsumer(SettlementProjectionService projection, Clock clock, MeterRegistry meters) {
        this(projection, clock, meters, (EventDeadLetterPublisher) null);
    }

    @Autowired
    public SettlementEntryEventConsumer(SettlementProjectionService projection, Clock clock, MeterRegistry meters,
            @Value("${atlas.settlement.projection.consumer.bootstrap-servers:localhost:9092}") String bootstrapServers) {
        this(projection, clock, meters, bootstrapServers == null ? null : new EventDeadLetterPublisher(bootstrapServers));
    }

    private SettlementEntryEventConsumer(SettlementProjectionService projection, Clock clock, MeterRegistry meters,
            EventDeadLetterPublisher deadLetterPublisher) {
        this.projection = projection;
        this.clock = clock;
        this.deadLetterPublisher = deadLetterPublisher;
        this.applied = Counter.builder("atlas.settlement.projection.entries.applied").register(meters);
        this.duplicates = Counter.builder("atlas.settlement.projection.entries.duplicate").register(meters);
        this.matched = Counter.builder("atlas.settlement.projection.checksum.match").register(meters);
        this.drifted = Counter.builder("atlas.settlement.projection.checksum.drift").register(meters);
        this.deadLettered = Counter.builder("atlas.settlement.projection.events.dead_lettered")
                .description("읽을 수 없어 DLQ로 보낸 원장 이벤트").register(meters);
        this.lag = Timer.builder("atlas.settlement.projection.lag")
                .description("원장 항목 삽입부터 투영 적용까지")
                .publishPercentileHistogram()
                .minimumExpectedValue(Duration.ofMillis(1))
                .maximumExpectedValue(Duration.ofMinutes(10))
                .register(meters);
        if (projection != null) {
            Gauge.builder("atlas.settlement.projection.drift_rows", projection, SettlementProjectionService::driftCount)
                    .description("투영 대사 불일치가 남아 있는 구간 수")
                    .register(meters);
        }
    }

    @KafkaListener(topics = "${atlas.settlement.projection.consumer.topic:atlas.settlement.ledger-entries}",
            groupId = "${atlas.settlement.projection.consumer.group-id:Atlas-settlement-projection}",
            concurrency = "${atlas.settlement.projection.consumer.concurrency:4}",
            containerFactory = "settlementProjectionListenerFactory")
    public void consume(List<ConsumerRecord<String, String>> records) {
        List<SettlementEntryEventResponse> messages = new ArrayList<>(records.size());
        for (ConsumerRecord<String, String> record : records) {
            try {
                Parsed parsed = parseEnvelope(record.value());
                EventEnvelopeHeaders.verify(record, parsed.eventId(), SUPPORTED_SCHEMA_VERSION);
                messages.add(parsed.message());
            } catch (IllegalArgumentException invalid) {
                if (deadLetterPublisher == null) throw invalid;
                deadLetterPublisher.publish(record.topic() + ".dlq", record, invalid);
                deadLettered.increment();
            }
        }
        if (!messages.isEmpty()) record(projection.process(messages));
    }

    @PreDestroy
    void close() {
        if (deadLetterPublisher != null) deadLetterPublisher.close();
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
        return parseEnvelope(json).message();
    }

    private Parsed parseEnvelope(String json) {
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
        if (versionNode == null || !versionNode.isIntegralNumber()) {
            throw new IllegalArgumentException("Settlement entry event schemaVersion is missing or invalid");
        }
        int version = versionNode.intValue();
        if (version != SUPPORTED_SCHEMA_VERSION) {
            throw new IllegalStateException("Unsupported settlement entry event schemaVersion " + version);
        }
        String eventId = requiredText(node, "eventId");
        JsonNode kindNode = node.get("kind");
        if (kindNode == null || !kindNode.isString() || kindNode.asString().isBlank()) {
            throw new IllegalArgumentException("Settlement entry event kind is missing or invalid");
        }
        String kind = kindNode.asString();
        SettlementEntryEventResponse message = switch (kind) {
            case "ENTRY" -> entry(node);
            case "CHECKSUM" -> new SettlementEntryEventResponse.Checksum(requiredUuid(node, "sellerId"),
                    requiredLong(node, "fromTxId"), requiredLong(node, "fromEventSeq"),
                    requiredLong(node, "toTxId"), requiredLong(node, "toEventSeq"),
                    requiredLong(node, "entryCount"), requiredLong(node, "signedAmountWon"),
                    requiredLong(node, "entryHash"));
            default -> throw new IllegalStateException("Unsupported settlement entry event kind " + kind);
        };
        return new Parsed(message, eventId);
    }

    private record Parsed(SettlementEntryEventResponse message, String eventId) {
    }

    private static SettlementEntryEventResponse.Entry entry(JsonNode node) {
        String accountCode = requiredText(node, "accountCode");
        if (accountCode.length() > 32) {
            throw new IllegalArgumentException("Settlement entry event accountCode exceeds 32 characters");
        }
        String entrySide = requiredText(node, "entrySide");
        if (!entrySide.equals("DEBIT") && !entrySide.equals("CREDIT")) {
            throw new IllegalArgumentException("Settlement entry event entrySide must be DEBIT or CREDIT");
        }
        long amountWon = requiredLong(node, "amountWon");
        if (amountWon <= 0) {
            throw new IllegalArgumentException("Settlement entry event amountWon must be positive");
        }
        return new SettlementEntryEventResponse.Entry(requiredLong(node, "eventSeq"), requiredLong(node, "txId"),
                requiredUuid(node, "ledgerEntryId"), requiredUuid(node, "sellerId"),
                requiredUuid(node, "journalId"), accountCode, entrySide, amountWon,
                requiredInstant(node, "recordedAt"), requiredInstant(node, "occurredAt"));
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
