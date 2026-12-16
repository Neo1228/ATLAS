package com.atlas.application.service;

import com.atlas.application.config.EventDeadLetterConfiguration.EventDeadLetterProperties;
import com.atlas.application.dto.response.EventDeadLetterHttpResponse;
import com.atlas.application.exception.ApplicationException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * 이벤트 DLQ 운영자 조회·replay(ADR-0185).
 *
 * <p>원본 topic마다 {@code <topic>.dlq}에서 최대 limit건을 읽어 원문 key·value와 header를 보여 주거나, 원본 topic으로
 * 다시 보낸다. 조회와 replay 모두 수동 partition assign으로 읽고 offset을 커밋하지 않으며 DLQ record를 삭제하지 않는다.
 * replay record에는 같은 원본 위치마다 같은 {@code dlq-replay} header를 붙여 소비자가 중복 replay를 식별할 수 있게 한다.
 * 소비자의 도메인 처리(정산 투영 중복 제거, 상품 변경 version-gated upsert)가 실제 멱등성을 맡는다.
 */
@Service
@ConditionalOnProperty(name = "atlas.event-dlq.operator.enabled", havingValue = "true")
public class EventDeadLetterOperatorService {
    static final String DLQ_SUFFIX = ".dlq";
    static final String REPLAY_HEADER = "dlq-replay";
    static final String ORIGINAL_TOPIC_HEADER = "dlq-original-topic";
    static final String ORIGINAL_PARTITION_HEADER = "dlq-original-partition";
    static final String ORIGINAL_OFFSET_HEADER = "dlq-original-offset";
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(5);
    private static final String OPERATOR_GROUP = "atlas-event-dlq-operator";

    private final EventDeadLetterProperties properties;
    private final Set<String> allowedTopics;
    private final Supplier<DlqStore> stores;

    @Autowired
    public EventDeadLetterOperatorService(EventDeadLetterProperties properties) {
        this(properties, () -> new KafkaDlqStore(properties.bootstrapServers()));
    }

    EventDeadLetterOperatorService(EventDeadLetterProperties properties, Supplier<DlqStore> stores) {
        this.properties = properties;
        this.allowedTopics = Set.copyOf(properties.allowedTopics());
        this.stores = stores;
    }

    public EventDeadLetterHttpResponse.Page inspect(String topic, Integer limit) {
        String originalTopic = requireAllowedTopic(topic);
        int batchLimit = batchLimit(limit);
        String dlqTopic = originalTopic + DLQ_SUFFIX;
        try (DlqStore store = stores.get()) {
            List<DlqRecord> records = readBounded(store, dlqTopic, batchLimit);
            return new EventDeadLetterHttpResponse.Page(dlqTopic, batchLimit,
                    records.stream().map(EventDeadLetterOperatorService::toResponse).toList());
        }
    }

    public EventDeadLetterHttpResponse.Replay replay(String topic, Integer limit) {
        String originalTopic = requireAllowedTopic(topic);
        int batchLimit = batchLimit(limit);
        String dlqTopic = originalTopic + DLQ_SUFFIX;
        try (DlqStore store = stores.get()) {
            List<DlqRecord> records = readBounded(store, dlqTopic, batchLimit);
            List<ReplayTarget> targets = new ArrayList<>(records.size());
            for (DlqRecord record : records) {
                targets.add(new ReplayTarget(record, originalTopic(record, originalTopic), replayId(record, originalTopic)));
            }
            List<EventDeadLetterHttpResponse.ReplayedRecord> replayed = new ArrayList<>(targets.size());
            for (ReplayTarget target : targets) {
                store.publish(target.originalTopic(), target.record(), target.replayId());
                replayed.add(new EventDeadLetterHttpResponse.ReplayedRecord(
                        target.record().partition(), target.record().offset(), target.replayId()));
            }
            return new EventDeadLetterHttpResponse.Replay(dlqTopic, originalTopic, batchLimit,
                    replayed.size(), replayed);
        }
    }

    private String requireAllowedTopic(String topic) {
        if (topic == null || topic.isBlank() || topic.endsWith(DLQ_SUFFIX)) {
            throw new ApplicationException(ApplicationException.Code.INVALID_REQUEST,
                    "Event DLQ topic must be an original topic");
        }
        String normalized = topic.trim();
        if (!allowedTopics.contains(normalized)) {
            throw new ApplicationException(ApplicationException.Code.INVALID_REQUEST,
                    "Event DLQ topic is not allowed: " + normalized);
        }
        return normalized;
    }

    private int batchLimit(Integer limit) {
        if (limit == null || limit <= 0) return properties.defaultBatchSize();
        return Math.min(limit, properties.maxBatchSize());
    }

    private static List<DlqRecord> readBounded(DlqStore store, String dlqTopic, int limit) {
        List<DlqRecord> records = store.read(dlqTopic, limit);
        if (records == null || records.isEmpty()) return List.of();
        return records.size() > limit ? records.subList(0, limit) : records;
    }

    private static String originalTopic(DlqRecord record, String requestedTopic) {
        String header = record.header(ORIGINAL_TOPIC_HEADER);
        if (header == null || header.isBlank()) return requestedTopic;
        if (!header.equals(requestedTopic)) {
            throw new ApplicationException(ApplicationException.Code.CONFLICT,
                    "Event DLQ record original topic does not match request: " + header);
        }
        return header;
    }

    private static String replayId(DlqRecord record, String originalTopic) {
        String partition = record.header(ORIGINAL_PARTITION_HEADER);
        String offset = record.header(ORIGINAL_OFFSET_HEADER);
        if (partition != null && !partition.isBlank() && offset != null && !offset.isBlank()) {
            return originalTopic + ":" + partition + ":" + offset;
        }
        return record.dlqTopic() + ":" + record.partition() + ":" + record.offset();
    }

    static ProducerRecord<String, String> replayRecord(String originalTopic, DlqRecord record, String replayId) {
        Integer partition = originalPartition(record);
        ProducerRecord<String, String> replay = partition == null
                ? new ProducerRecord<>(originalTopic, record.key(), record.value())
                : new ProducerRecord<>(originalTopic, partition, record.key(), record.value());
        Headers headers = replay.headers();
        for (DlqHeader header : record.headers()) {
            if (!REPLAY_HEADER.equals(header.key())) {
                headers.add(header.key(), header.value().getBytes(StandardCharsets.UTF_8));
            }
        }
        headers.add(REPLAY_HEADER, replayId.getBytes(StandardCharsets.UTF_8));
        return replay;
    }

    private static Integer originalPartition(DlqRecord record) {
        String value = record.header(ORIGINAL_PARTITION_HEADER);
        if (value == null || value.isBlank()) return null;
        try {
            int partition = Integer.parseInt(value);
            return partition >= 0 ? partition : null;
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private static EventDeadLetterHttpResponse.DlqEntry toResponse(DlqRecord record) {
        return new EventDeadLetterHttpResponse.DlqEntry(record.dlqTopic(), record.partition(), record.offset(),
                record.timestamp(), record.key(), record.value(),
                record.headers().stream()
                        .map(header -> new EventDeadLetterHttpResponse.Header(header.key(), header.value()))
                        .toList());
    }

    /** 테스트가 Kafka 없이 조회·replay를 끼워 넣을 수 있게 분리한 작은 저장소 경계. */
    abstract static class DlqStore implements AutoCloseable {
        abstract List<DlqRecord> read(String dlqTopic, int limit);

        abstract void publish(String originalTopic, DlqRecord record, String replayId);

        @Override
        public void close() {
        }
    }

    record DlqHeader(String key, String value) {
    }

    record DlqRecord(
            String dlqTopic,
            int partition,
            long offset,
            long timestamp,
            String key,
            String value,
            List<DlqHeader> headers) {
        DlqRecord {
            headers = List.copyOf(headers);
        }

        String header(String name) {
            for (DlqHeader header : headers) {
                if (header.key().equals(name)) return header.value();
            }
            return null;
        }
    }

    private record ReplayTarget(DlqRecord record, String originalTopic, String replayId) {
    }

    static Properties replayProducerConfig(String bootstrapServers) {
        Properties config = new Properties();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        config.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4");
        config.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, SEND_TIMEOUT.toMillis());
        config.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, SEND_TIMEOUT.toMillis() / 2);
        config.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, SEND_TIMEOUT.toMillis());
        return config;
    }

    /** 운영자 호출 한 번 동안만 Kafka 소비자·생산자를 만든다. 소비 offset은 커밋하지 않는다. */
    private static final class KafkaDlqStore extends DlqStore {
        private final String bootstrapServers;
        private KafkaProducer<String, String> producer;

        KafkaDlqStore(String bootstrapServers) {
            this.bootstrapServers = bootstrapServers;
        }

        @Override
        public List<DlqRecord> read(String dlqTopic, int limit) {
            Map<String, Object> config = new HashMap<>();
            config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
            config.put(ConsumerConfig.GROUP_ID_CONFIG, OPERATOR_GROUP);
            config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
            config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
            config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
            config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
            config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, limit);

            List<DlqRecord> records = new ArrayList<>(limit);
            try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(config)) {
                List<PartitionInfo> partitions = consumer.partitionsFor(dlqTopic, READ_TIMEOUT);
                if (partitions == null || partitions.isEmpty()) return List.of();
                List<TopicPartition> assigned = partitions.stream()
                        .map(info -> new TopicPartition(dlqTopic, info.partition()))
                        .toList();
                consumer.assign(assigned);
                consumer.seekToBeginning(assigned);
                Map<TopicPartition, Long> ends = consumer.endOffsets(assigned, READ_TIMEOUT);
                long deadline = System.nanoTime() + READ_TIMEOUT.toNanos();
                while (records.size() < limit && System.nanoTime() < deadline
                        && assigned.stream().anyMatch(partition -> consumer.position(partition) < ends.get(partition))) {
                    for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(200))) {
                        records.add(toDlqRecord(record));
                        if (records.size() == limit) break;
                    }
                }
            }
            return List.copyOf(records);
        }

        @Override
        public void publish(String originalTopic, DlqRecord record, String replayId) {
            if (producer == null) producer = new KafkaProducer<>(producerConfig());
            ProducerRecord<String, String> replay = replayRecord(originalTopic, record, replayId);
            try {
                producer.send(replay).get(SEND_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
                throw new IllegalStateException("Dead-letter replay publish failed: " + originalTopic, failure);
            }
        }

        private Properties producerConfig() {
            return replayProducerConfig(bootstrapServers);
        }

        private static DlqRecord toDlqRecord(ConsumerRecord<String, String> record) {
            List<DlqHeader> headers = new ArrayList<>();
            for (Header header : record.headers()) {
                String value = header.value() == null ? "" : new String(header.value(), StandardCharsets.UTF_8);
                headers.add(new DlqHeader(header.key(), value));
            }
            return new DlqRecord(record.topic(), record.partition(), record.offset(), record.timestamp(),
                    record.key(), record.value(), headers);
        }

        @Override
        public void close() {
            if (producer != null) producer.close(SEND_TIMEOUT);
        }
    }
}
