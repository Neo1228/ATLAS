package com.atlas.application.service;

import com.atlas.catalog.dto.response.ProductChangeResponse;
import com.atlas.catalog.service.ProductSearchService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import org.apache.kafka.clients.consumer.CommitFailedException;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 상품 변경 topic을 읽어 검색 read model을 갱신한다(ADR-0168). 한 묶음에서 같은 상품은 가장 높은 version 하나만 남기고,
 * 저장소의 version-gated upsert가 이미 반영된 version 이하를 무시한다(서비스가 맡는다). 저장소에 쓴 뒤에만 offset을
 * commit하므로 장애 뒤 같은 이벤트를 다시 받을 수 있고(at-least-once), 그 중복은 version 규칙이 흡수한다.
 *
 * <p>consumer는 이 thread 하나가 소유한다(KafkaConsumer는 thread-safe가 아니다). group id를 새로 주면 topic의 보관 구간
 * 전체를 replay하고(재색인), 같은 group이면 commit된 offset부터 이어 받는다.
 *
 * <p>{@code atlas.catalog.search-read-model.search-only=true}인 JVM(검색 전용 역할, 기본 꺼짐)은 이 consumer를 만들지 않아 색인을
 * 다른 JVM에 맡기고 검색 요청만 받는다(EXP-190, #1261).
 */
@Component
@ConditionalOnExpression("${atlas.catalog.search-read-model.enabled:false} and !${atlas.catalog.search-read-model.search-only:false}")
public class ProductChangeEventConsumer {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProductChangeEventConsumer.class);

    private final ProductSearchService search;
    private final MeterRegistry meters;
    private final Clock clock;
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final Properties consumerConfig = new Properties();
    private final String topic;
    private final Timer lag;
    private final Timer upsert;
    private final Counter received;
    private final Counter applied;
    private final Counter ignored;
    private final Counter unreadable;
    private final Counter deadLettered;
    private final Counter failed;
    private final Counter assignedPartitions;
    private final Counter revokedPartitions;
    private final String bootstrapServers;
    private EventDeadLetterPublisher deadLetterPublisher;
    private volatile KafkaConsumer<String, String> activeConsumer;
    private volatile boolean running;
    private Thread thread;

    public ProductChangeEventConsumer(ProductSearchService search, MeterRegistry meters, Clock clock,
            @Value("${atlas.catalog.search-read-model.consumer.bootstrap-servers:localhost:9092}") String bootstrapServers,
            @Value("${atlas.catalog.search-read-model.consumer.topic:atlas.catalog.product-changes}") String topic,
            @Value("${atlas.catalog.search-read-model.consumer.group-id:catalog-search}") String groupId,
            @Value("${atlas.catalog.search-read-model.consumer.max-poll-records:500}") int maxPollRecords,
            @Value("${atlas.catalog.search-read-model.consumer.max-poll-interval-ms:300000}") long maxPollIntervalMs) {
        if (maxPollRecords < 1 || maxPollIntervalMs < 1000) {
            throw new IllegalArgumentException("Invalid catalog search consumer settings");
        }
        this.search = search;
        this.meters = meters;
        this.clock = clock;
        this.topic = topic;
        this.bootstrapServers = bootstrapServers;
        consumerConfig.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        consumerConfig.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        consumerConfig.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        consumerConfig.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        consumerConfig.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        consumerConfig.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        consumerConfig.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, maxPollRecords);
        consumerConfig.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, Math.toIntExact(maxPollIntervalMs));
        this.lag = Timer.builder("catalog.search.index.lag").description("변경 시각부터 저장소 반영까지")
                .publishPercentileHistogram().register(meters);
        this.upsert = Timer.builder("catalog.search.index.upsert").description("저장소 upsert 한 번")
                .publishPercentileHistogram().register(meters);
        this.received = meters.counter("catalog.search.index.received");
        this.applied = meters.counter("catalog.search.index.applied");
        this.ignored = meters.counter("catalog.search.index.ignored");
        this.unreadable = meters.counter("catalog.search.index.unreadable");
        this.deadLettered = meters.counter("catalog.search.index.dead_lettered");
        this.failed = meters.counter("catalog.search.index.failed");
        this.assignedPartitions = meters.counter("catalog.search.index.rebalance.assigned");
        this.revokedPartitions = meters.counter("catalog.search.index.rebalance.revoked");
    }

    @PostConstruct
    void start() {
        running = true;
        deadLetterPublisher = new EventDeadLetterPublisher(bootstrapServers);
        thread = new Thread(this::run, "product-change-consumer");
        thread.setDaemon(true);
        thread.start();
    }

    @PreDestroy
    void stop() throws InterruptedException {
        running = false;
        KafkaConsumer<String, String> consumer = activeConsumer;
        if (consumer != null) consumer.wakeup();
        if (thread != null) thread.join(10_000);
        if (deadLetterPublisher != null) deadLetterPublisher.close();
    }

    private void run() {
        while (running) {
            try {
                consume();
            } catch (WakeupException wakeup) {
                if (!running) break;
                LOGGER.warn("Catalog search consumer wakeup without shutdown", wakeup);
                sleep(1000);
            } catch (RuntimeException exception) {
                // poll/constructor/rebalance 오류로 daemon thread가 죽으면 색인이 영구히 멈춘다. 소비자를 다시 만들어
                // 재개하고 실패 counter와 로그를 남긴다.
                failed.increment();
                LOGGER.warn("Catalog search consumer stopped; recreating failureType={}",
                        exception.getClass().getSimpleName());
                sleep(1000);
            }
        }
    }

    private void consume() {
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerConfig)) {
            activeConsumer = consumer;
            consumer.subscribe(List.of(topic), new ConsumerRebalanceListener() {
                @Override
                public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
                    if (partitions.isEmpty()) return;
                    revokedPartitions.increment(partitions.size());
                    LOGGER.warn("Catalog search consumer partitions revoked count={}; in-flight batch is idempotent",
                            partitions.size());
                }

                @Override
                public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
                    if (!partitions.isEmpty()) assignedPartitions.increment(partitions.size());
                }
            });
            while (running) {
                ConsumerRecords<String, String> records;
                try {
                    records = consumer.poll(Duration.ofMillis(500));
                } catch (WakeupException wakeup) {
                    if (!running) break;
                    throw wakeup;
                }
                if (records.isEmpty()) continue;
                try {
                    apply(records);
                    consumer.commitSync();
                } catch (CommitFailedException exception) {
                    // rebalance로 partition을 잃었다. 새 소유자가 마지막 커밋 offset부터 다시 읽으므로 seek하지 않는다.
                    failed.increment();
                    LOGGER.warn("Catalog search commit lost after rebalance failureType={}",
                            exception.getClass().getSimpleName());
                } catch (RuntimeException exception) {
                    // 저장소 장애: commit하지 않고 받은 위치로 되돌려 같은 묶음을 다시 받는다.
                    failed.increment();
                    LOGGER.warn("Catalog search index batch failed failureType={}", exception.getClass().getSimpleName());
                    if (running) {
                        rewind(consumer, records);
                        sleep(1000);
                    }
                }
            }
        } finally {
            activeConsumer = null;
        }
    }

    private void apply(ConsumerRecords<String, String> records) {
        List<ProductChangeResponse> changes = new ArrayList<>(records.count());
        List<ConsumerRecord<String, String>> unreadableRecords = new ArrayList<>();
        for (ConsumerRecord<String, String> record : records) {
            ProductChangeResponse change;
            try {
                change = mapper.readValue(record.value(), ProductChangeResponse.class);
                EventEnvelopeHeaders.verify(record, Long.toString(change.eventId()), change.schemaVersion());
            } catch (RuntimeException exception) {
                unreadableRecords.add(record);
                continue;
            }
            if (change.schemaVersion() != ProductChangeResponse.SCHEMA_VERSION || !valid(change)) {
                // 모르는 버전과 필수 필드 누락은 이 consumer가 해석할 수 없다. partition을 영원히 되감지 않고
                // DLQ로 보존해 뒤의 정상 상품 변경이 계속 검색 read model에 반영되게 한다(ADR-0188).
                unreadableRecords.add(record);
                continue;
            }
            changes.add(change);
        }
        int appliedCount = upsert.record(() -> search.index(changes));
        for (ConsumerRecord<String, String> record : unreadableRecords) {
            deadLetterPublisher.publish(topic + ".dlq", record, new IllegalArgumentException("Unreadable product change"));
        }
        int unreadableCount = unreadableRecords.size();
        if (unreadableCount > 0) deadLettered.increment(unreadableCount);
        Instant now = clock.instant();
        for (ProductChangeResponse change : changes) {
            if (change.occurredAt() != null) lag.record(Duration.between(change.occurredAt(), now));
        }
        received.increment(records.count());
        applied.increment(appliedCount);
        ignored.increment(records.count() - appliedCount - unreadableCount);
        if (unreadableCount > 0) unreadable.increment(unreadableCount);
    }

    private static boolean valid(ProductChangeResponse change) {
        // 상품 생성 직후의 JPA @Version은 0이다. 0을 읽을 수 없는 값으로 보내면 신규 상품이 검색 모델에
        // 들어오지 못하고 DLQ로만 쌓인다. 음수만 계약 위반으로 거절한다.
        return change.productId() != null && change.version() >= 0
                && change.sellerId() != null && change.primaryCategoryId() != null
                && change.name() != null && !change.name().isBlank()
                && change.status() != null && !change.status().isBlank() && change.status().length() <= 16;
    }

    private static void rewind(KafkaConsumer<String, String> consumer, ConsumerRecords<String, String> records) {
        Set<TopicPartition> assigned = consumer.assignment();
        for (TopicPartition partition : records.partitions()) {
            if (assigned.contains(partition)) {
                consumer.seek(partition, records.records(partition).getFirst().offset());
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }
}
