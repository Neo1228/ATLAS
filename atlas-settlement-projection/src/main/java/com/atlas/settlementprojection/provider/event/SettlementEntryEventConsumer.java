package com.atlas.settlementprojection.provider.event;

import com.atlas.settlementprojection.model.LedgerEventMessage;
import com.atlas.settlementprojection.service.SettlementProjectionService;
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
@ConditionalOnProperty(name = "atlas.settlement-projection.consumer.enabled", havingValue = "true", matchIfMissing = true)
public class SettlementEntryEventConsumer {
    public static final int SUPPORTED_SCHEMA_VERSION = 1;
    private final SettlementProjectionService projection;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public SettlementEntryEventConsumer(SettlementProjectionService projection) {
        this.projection = projection;
    }

    @KafkaListener(topics = "${atlas.settlement-projection.consumer.topic}",
            groupId = "${atlas.settlement-projection.consumer.group-id}",
            concurrency = "${atlas.settlement-projection.consumer.concurrency}")
    public void consume(List<ConsumerRecord<String, String>> records) {
        List<LedgerEventMessage> messages = new ArrayList<>(records.size());
        for (ConsumerRecord<String, String> record : records) {
            messages.add(parse(record.value()));
        }
        projection.process(messages);
    }

    public LedgerEventMessage parse(String json) {
        JsonNode node = mapper.readTree(json);
        int version = node.path("schemaVersion").asInt(-1);
        if (version != SUPPORTED_SCHEMA_VERSION) {
            throw new IllegalStateException("Unsupported settlement entry event schemaVersion " + version);
        }
        String kind = node.path("kind").asString("");
        return switch (kind) {
            case "ENTRY" -> new LedgerEventMessage.Entry(uuid(node, "ledgerEntryId"), uuid(node, "sellerId"),
                    node.path("accountCode").asString(), node.path("entrySide").asString(),
                    node.path("amountWon").asLong(), Instant.parse(node.path("recordedAt").asString()),
                    node.path("txId").asLong(), node.path("eventSeq").asLong(),
                    Instant.parse(node.path("occurredAt").asString()));
            case "CHECKSUM" -> new LedgerEventMessage.Checksum(uuid(node, "sellerId"),
                    node.path("fromTxId").asLong(), node.path("fromEventSeq").asLong(),
                    node.path("toTxId").asLong(), node.path("toEventSeq").asLong(),
                    node.path("entryCount").asLong(), node.path("signedAmountWon").asLong(),
                    node.path("entryHash").asLong());
            default -> throw new IllegalStateException("Unsupported settlement entry event kind " + kind);
        };
    }

    private static UUID uuid(JsonNode node, String field) {
        return UUID.fromString(node.path(field).asString());
    }
}
