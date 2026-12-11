package com.atlas.application.provider.event;

import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import com.atlas.settlement.service.SettlementEntryEventPublisher;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 안전하게 읽은 원장 항목 이벤트와 판매자별 대사 값을 Kafka topic 에 보낸다(ADR-0167).
 *
 * <p>key 는 sellerId 라서 같은 판매자의 항목과 대사 값이 같은 partition 에서 보낸 순서대로 소비된다. 소비자는 중복 전달을
 * {@code event-id} header(항목 id)와 ledgerEntryId 유일 제약으로 거른다. 항목을 모두 보낸 뒤에 대사 값을 보내고, 덩어리마다
 * {@code flush}하고 모든 ack 를 기다린다. 실패하거나 시간이 지나면 예외를 던져 relay 가 cursor 를 옮기지 못하게 한다.
 * 덩어리 크기와 순서 근거는 {@link ReservationEventBrokerPublisher} 와 같다(EXP-091).
 */
@Component
@ConditionalOnProperty(name = "atlas.settlement.entry-event-relay.enabled", havingValue = "true")
public class SettlementEntryEventBrokerPublisher implements SettlementEntryEventPublisher {
    public static final String EVENT_ID_HEADER = "event-id";
    /** payload {@code schemaVersion}. 하위 호환이 깨지는 변경(이름·형식·뜻 변경, 필드 삭제)에서만 올린다. */
    public static final int SCHEMA_VERSION = 1;
    public static final String KIND_ENTRY = "ENTRY";
    public static final String KIND_CHECKSUM = "CHECKSUM";
    public static final int CHUNK_BYTES = ReservationEventBrokerPublisher.CHUNK_BYTES;
    private static final int RECORD_OVERHEAD_BYTES = 128;

    private final KafkaTemplate<String, String> kafka;
    private final String topic;
    private final Duration awaitTimeout;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public SettlementEntryEventBrokerPublisher(KafkaTemplate<String, String> kafka,
            @Value("${atlas.settlement.entry-event-relay.topic:atlas.settlement.ledger-entries}") String topic,
            @Value("${atlas.settlement.entry-event-relay.send-timeout:PT10S}") Duration sendTimeout) {
        if (topic.isBlank()) throw new IllegalArgumentException("Invalid entry event relay topic");
        this.kafka = kafka;
        this.topic = topic;
        this.awaitTimeout = sendTimeout.plusSeconds(1);
    }

    @Override
    public void publish(List<SettlementEntryEventResponse.Entry> entries,
            List<SettlementEntryEventResponse.Checksum> checksums) {
        long startedAt = System.nanoTime();
        List<CompletableFuture<?>> sends = new ArrayList<>();
        int chunkBytes = 0;
        List<ProducerRecord<String, String>> records = new ArrayList<>(entries.size() + checksums.size());
        for (SettlementEntryEventResponse.Entry entry : entries) {
            ProducerRecord<String, String> record = new ProducerRecord<>(topic, entry.sellerId().toString(),
                    entryPayload(entry));
            record.headers().add(EVENT_ID_HEADER, entry.ledgerEntryId().toString().getBytes(StandardCharsets.UTF_8));
            records.add(record);
        }
        for (SettlementEntryEventResponse.Checksum checksum : checksums) {
            records.add(new ProducerRecord<>(topic, checksum.sellerId().toString(), checksumPayload(checksum)));
        }
        for (ProducerRecord<String, String> record : records) {
            int size = record.value().length() + RECORD_OVERHEAD_BYTES;
            if (!sends.isEmpty() && chunkBytes + size > CHUNK_BYTES) {
                awaitChunk(sends);
                sends.clear();
                chunkBytes = 0;
                if (System.nanoTime() - startedAt > awaitTimeout.toNanos()) {
                    throw new IllegalStateException("Settlement entry event publish exceeded the send timeout");
                }
            }
            sends.add(kafka.send(record));
            chunkBytes += size;
        }
        awaitChunk(sends);
    }

    private void awaitChunk(List<CompletableFuture<?>> sends) {
        kafka.flush();
        try {
            CompletableFuture.allOf(sends.toArray(new CompletableFuture<?>[0]))
                    .get(awaitTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Settlement entry event publish interrupted", exception);
        } catch (ExecutionException | TimeoutException exception) {
            throw new IllegalStateException("Settlement entry event publish failed", exception);
        }
    }

    String entryPayload(SettlementEntryEventResponse.Entry entry) {
        return mapper.writeValueAsString(new EntryPayload(SCHEMA_VERSION, KIND_ENTRY, entry.ledgerEntryId().toString(),
                entry.sellerId().toString(), entry.journalId().toString(), entry.accountCode(), entry.entrySide(),
                entry.amountWon(), entry.recordedAt().toString(), entry.txId(), entry.eventSeq(),
                entry.occurredAt().toString()));
    }

    String checksumPayload(SettlementEntryEventResponse.Checksum checksum) {
        return mapper.writeValueAsString(new ChecksumPayload(SCHEMA_VERSION, KIND_CHECKSUM,
                checksum.sellerId().toString(), checksum.fromTxId(), checksum.fromEventSeq(), checksum.toTxId(),
                checksum.toEventSeq(), checksum.entryCount(), checksum.signedAmountWon(), checksum.entryHash()));
    }

    /**
     * topic 에 실리는 JSON 계약(ADR-0103, ADR-0167). 필드를 더하는 것은 같은 버전이고, 이름·형식·뜻을 바꾸거나 지우면
     * {@link #SCHEMA_VERSION}을 올린다. 소비자는 모르는 버전에서 멈춘다. 필드 집합과 형식은
     * {@code SettlementEntryEventPayloadContractTest}가 고정한다.
     */
    record EntryPayload(int schemaVersion, String kind, String ledgerEntryId, String sellerId, String journalId,
            String accountCode, String entrySide, long amountWon, String recordedAt, long txId, long eventSeq,
            String occurredAt) {
    }

    record ChecksumPayload(int schemaVersion, String kind, String sellerId, long fromTxId, long fromEventSeq,
            long toTxId, long toEventSeq, long entryCount, long signedAmountWon, long entryHash) {
    }
}
