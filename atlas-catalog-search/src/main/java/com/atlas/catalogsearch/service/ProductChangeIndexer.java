package com.atlas.catalogsearch.service;

import com.atlas.catalogsearch.dto.request.ProductChangeRequest;
import com.atlas.catalogsearch.persistence.projection.ProductSearchDocument;
import com.atlas.catalogsearch.repository.ProductSearchRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 상품 변경 topic을 읽어 검색 저장소를 갱신한다(ADR-0168). 한 묶음에서 같은 상품은 가장 높은 version 하나만 남기고,
 * 저장소의 version-gated upsert가 이미 반영된 version 이하를 무시한다. 저장소에 쓴 뒤에만 offset을 commit하므로
 * 장애 뒤 같은 이벤트를 다시 받을 수 있고(at-least-once), 그 중복은 version 규칙이 흡수한다.
 *
 * <p>consumer는 이 thread 하나가 소유한다(KafkaConsumer는 thread-safe가 아니다). group id를 새로 주면 topic의 보관 구간
 * 전체를 replay하고(재색인), 같은 group이면 commit된 offset부터 이어 받는다.
 */
@Component
@ConditionalOnProperty(name = "atlas.catalog-search.indexer.enabled", havingValue = "true")
public class ProductChangeIndexer {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProductChangeIndexer.class);

    private final ProductSearchRepository store;
    private final MeterRegistry meters;
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final Properties consumerConfig = new Properties();
    private final String topic;
    private final Timer lag;
    private final Timer upsert;
    private volatile boolean running;
    private Thread thread;

    public ProductChangeIndexer(ProductSearchRepository store, MeterRegistry meters,
            @Value("${atlas.catalog-search.indexer.bootstrap-servers:localhost:9092}") String bootstrapServers,
            @Value("${atlas.catalog-search.indexer.topic:atlas.catalog.product-changes}") String topic,
            @Value("${atlas.catalog-search.indexer.group-id:catalog-search}") String groupId,
            @Value("${atlas.catalog-search.indexer.max-poll-records:500}") int maxPollRecords) {
        this.store = store;
        this.meters = meters;
        this.topic = topic;
        consumerConfig.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        consumerConfig.put(ConsumerConfig.GROUP_ID_CONFIG, groupId);
        consumerConfig.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        consumerConfig.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        consumerConfig.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        consumerConfig.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        consumerConfig.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, maxPollRecords);
        this.lag = Timer.builder("catalog.search.index.lag").description("변경 시각부터 저장소 반영까지")
                .publishPercentileHistogram().register(meters);
        this.upsert = Timer.builder("catalog.search.index.upsert").description("저장소 upsert 한 번")
                .publishPercentileHistogram().register(meters);
    }

    @PostConstruct
    void start() {
        running = true;
        thread = new Thread(this::run, "catalog-search-indexer");
        thread.setDaemon(true);
        thread.start();
    }

    @PreDestroy
    void stop() throws InterruptedException {
        running = false;
        if (thread != null) thread.join(10_000);
    }

    private void run() {
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(consumerConfig)) {
            consumer.subscribe(List.of(topic));
            while (running) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                if (records.isEmpty()) continue;
                try {
                    apply(records);
                    consumer.commitSync();
                } catch (RuntimeException exception) {
                    // 저장소 장애: commit하지 않고 받은 위치로 되돌려 같은 묶음을 다시 받는다.
                    meters.counter("catalog.search.index.failed").increment();
                    LOGGER.warn("Catalog search index batch failed failureType={}", exception.getClass().getSimpleName());
                    rewind(consumer, records);
                    sleep(1000);
                }
            }
        }
    }

    private void apply(ConsumerRecords<String, String> records) {
        Map<UUID, ProductChangeRequest> latest = new HashMap<>();
        int unreadable = 0;
        for (ConsumerRecord<String, String> record : records) {
            try {
                ProductChangeRequest change = mapper.readValue(record.value(), ProductChangeRequest.class);
                latest.merge(change.productId(), change, (a, b) -> b.version() > a.version() ? b : a);
            } catch (RuntimeException exception) {
                unreadable++;
            }
        }
        List<ProductSearchDocument> documents = latest.values().stream()
                .map(c -> new ProductSearchDocument(c.productId(), c.version(), c.sellerId(), c.primaryCategoryId(),
                        c.name(), c.description(), c.status(), c.onlineAvailable())).toList();
        int applied = upsert.record(() -> store.upsertIfNewer(documents));
        Instant now = Instant.now();
        for (ProductChangeRequest change : latest.values()) {
            if (change.occurredAt() != null) lag.record(Duration.between(change.occurredAt(), now));
        }
        Counter.builder("catalog.search.index.received").register(meters).increment(records.count());
        Counter.builder("catalog.search.index.applied").register(meters).increment(applied);
        Counter.builder("catalog.search.index.ignored").register(meters).increment(records.count() - applied - unreadable);
        if (unreadable > 0) Counter.builder("catalog.search.index.unreadable").register(meters).increment(unreadable);
    }

    private static void rewind(KafkaConsumer<String, String> consumer, ConsumerRecords<String, String> records) {
        for (TopicPartition partition : records.partitions()) {
            consumer.seek(partition, records.records(partition).getFirst().offset());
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
