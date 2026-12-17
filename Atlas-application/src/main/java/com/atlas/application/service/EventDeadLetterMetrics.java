package com.atlas.application.service;

import com.atlas.application.config.EventDeadLetterConfiguration.EventDeadLetterProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * P1 shadow 관측용 DLQ topic 상태 지표. 허용 목록의 {@code <topic>.dlq}마다 보존 중인 record 수와
 * 가장 오래된 record의 나이를 주기적으로 읽는다. record를 삭제하거나 offset을 commit하지 않는다.
 *
 * <p>기본 꺼짐이며 관측 JVM에서 {@code atlas.event-dlq.metrics.enabled=true}로 켠다. broker가 없거나
 * topic이 아직 없으면 0을 유지하고 다음 주기에 다시 읽는다.
 */
@Component
@ConditionalOnProperty(name = "atlas.event-dlq.metrics.enabled", havingValue = "true")
public class EventDeadLetterMetrics {
    private static final Logger LOGGER = LoggerFactory.getLogger(EventDeadLetterMetrics.class);
    private static final Duration FAILURE_LOG_INTERVAL = Duration.ofMinutes(1);
    static final String RECORDS_METRIC = "atlas.event.dlq.records";
    static final String OLDEST_AGE_METRIC = "atlas.event.dlq.oldest_age_seconds";

    private final EventDeadLetterProperties properties;
    private final MeterRegistry meters;
    private final Clock clock;
    private final DlqReader reader;
    private final Map<String, AtomicLong> records = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> oldestAgeSeconds = new ConcurrentHashMap<>();
    private final AtomicLong nextFailureLogNanos = new AtomicLong();

    @Autowired
    public EventDeadLetterMetrics(EventDeadLetterProperties properties, MeterRegistry meters) {
        this(properties, meters, Clock.systemUTC(),
                topic -> KafkaDlqReader.read(properties.bootstrapServers(), topic));
    }

    EventDeadLetterMetrics(EventDeadLetterProperties properties, MeterRegistry meters, Clock clock,
            DlqReader reader) {
        this.properties = properties;
        this.meters = meters;
        this.clock = clock;
        this.reader = reader;
        for (String topic : properties.allowedTopics()) {
            AtomicLong count = records.computeIfAbsent(topic, ignored -> new AtomicLong());
            AtomicLong age = oldestAgeSeconds.computeIfAbsent(topic, ignored -> new AtomicLong());
            Gauge.builder(RECORDS_METRIC, count, AtomicLong::get)
                    .tag("topic", topic)
                    .description("DLQ topic에 보존 중인 record 수")
                    .register(meters);
            Gauge.builder(OLDEST_AGE_METRIC, age, AtomicLong::get)
                    .tag("topic", topic)
                    .baseUnit("seconds")
                    .description("DLQ topic에서 가장 오래된 record의 나이")
                    .register(meters);
        }
    }

    @Scheduled(fixedDelayString = "${atlas.event-dlq.metrics.interval:PT30S}",
            scheduler = "eventDeadLetterMetricsTaskScheduler")
    public void refresh() {
        for (String topic : properties.allowedTopics()) {
            try {
                DlqStatus status = reader.read(topic + ".dlq");
                records.get(topic).set(Math.max(0L, status.recordCount()));
                oldestAgeSeconds.get(topic).set(status.oldest() == null
                        ? 0L
                        : Math.max(0L, Duration.between(status.oldest(), clock.instant()).toSeconds()));
            } catch (RuntimeException exception) {
                warnFailure(topic, exception);
            }
        }
    }

    private void warnFailure(String topic, RuntimeException exception) {
        long now = System.nanoTime();
        long next = nextFailureLogNanos.get();
        if ((next == 0 || now - next >= 0)
                && nextFailureLogNanos.compareAndSet(next, now + FAILURE_LOG_INTERVAL.toNanos())) {
            LOGGER.warn("Event DLQ metrics refresh failed topic={} failureType={}", topic,
                    exception.getClass().getSimpleName());
        }
    }

    interface DlqReader {
        DlqStatus read(String dlqTopic);
    }

    record DlqStatus(long recordCount, Instant oldest) {
        DlqStatus {
            if (recordCount < 0) throw new IllegalArgumentException("DLQ record count must not be negative");
        }

        static DlqStatus empty() {
            return new DlqStatus(0, null);
        }
    }

    /** DLQ topic의 beginning/end offset과 첫 record timestamp만 bounded하게 읽는다. */
    private static final class KafkaDlqReader {
        private static final Duration API_TIMEOUT = Duration.ofSeconds(5);

        private KafkaDlqReader() {
        }

        static DlqStatus read(String bootstrapServers, String dlqTopic) {
            Properties config = new Properties();
            config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
            config.put(ConsumerConfig.CLIENT_ID_CONFIG, "atlas-dlq-metrics");
            config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
            config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
            config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
            config.put(ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG, 5_000);
            config.put(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 5_000);
            try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(config)) {
                List<PartitionInfo> infos = consumer.partitionsFor(dlqTopic, API_TIMEOUT);
                if (infos == null || infos.isEmpty()) return DlqStatus.empty();
                List<TopicPartition> partitions = infos.stream()
                        .map(info -> new TopicPartition(dlqTopic, info.partition())).toList();
                consumer.assign(partitions);
                Map<TopicPartition, Long> beginnings = consumer.beginningOffsets(partitions, API_TIMEOUT);
                Map<TopicPartition, Long> ends = consumer.endOffsets(partitions, API_TIMEOUT);
                long count = 0L;
                List<TopicPartition> nonEmpty = new ArrayList<>();
                for (TopicPartition partition : partitions) {
                    long beginning = beginnings.getOrDefault(partition, 0L);
                    long end = ends.getOrDefault(partition, beginning);
                    long records = Math.max(0L, end - beginning);
                    count += records;
                    if (records > 0) {
                        consumer.seek(partition, beginning);
                        nonEmpty.add(partition);
                    }
                }
                if (nonEmpty.isEmpty()) return new DlqStatus(0, null);
                Map<TopicPartition, Instant> oldestByPartition = new HashMap<>();
                long deadline = System.nanoTime() + API_TIMEOUT.toNanos();
                while (oldestByPartition.size() < nonEmpty.size() && System.nanoTime() < deadline) {
                    for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(200))) {
                        TopicPartition partition = new TopicPartition(record.topic(), record.partition());
                        if (!nonEmpty.contains(partition) || record.timestamp() <= 0) continue;
                        oldestByPartition.merge(partition, Instant.ofEpochMilli(record.timestamp()),
                                (left, right) -> left.isBefore(right) ? left : right);
                    }
                }
                Instant oldest = oldestByPartition.values().stream().min(Instant::compareTo).orElse(null);
                return new DlqStatus(count, oldest);
            }
        }
    }
}
