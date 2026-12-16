package com.atlas.application.service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 읽을 수 없는 소비 레코드를 원본 key·value·위치 header와 함께 {@code <topic>.dlq}로 보존한다.
 * DLQ 전송이 실패하면 소비자는 offset을 커밋하지 않고 재시도해야 한다.
 */
final class EventDeadLetterPublisher implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(EventDeadLetterPublisher.class);
    private final KafkaProducer<String, String> producer;

    EventDeadLetterPublisher(String bootstrapServers) {
        this.producer = new KafkaProducer<>(producerConfig(bootstrapServers));
    }

    static Properties producerConfig(String bootstrapServers) {
        Properties config = new Properties();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        config.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4");
        // 호출자는 5초만 기다린다. producer 기본 120초 재시도가 남아 중복 DLQ와 스레드 점유를 만들지 않게 맞춘다.
        config.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 5_000);
        config.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 2_500);
        config.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 5_000);
        return config;
    }

    void publish(String deadLetterTopic, ConsumerRecord<String, String> original, RuntimeException failure) {
        ProducerRecord<String, String> record = deadLetterRecord(deadLetterTopic, original, failure);
        try {
            producer.send(record).get(5, TimeUnit.SECONDS);
            LOGGER.warn("Event moved to dead-letter topic topic={} originalTopic={} partition={} offset={}",
                    deadLetterTopic, original.topic(), original.partition(), original.offset());
        } catch (Exception sendFailure) {
            if (sendFailure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("Dead-letter publish failed: " + deadLetterTopic, sendFailure);
        }
    }

    static ProducerRecord<String, String> deadLetterRecord(String deadLetterTopic,
            ConsumerRecord<String, String> original, RuntimeException failure) {
        // DLQ topic의 partition 수는 원본과 다를 수 있다. 원본 partition은 header에 남기고 producer가 DLQ의 실제
        // partition을 고르게 한다. 원본 header도 함께 보존해 replay가 envelope 검증과 중복 식별을 그대로 할 수 있다.
        ProducerRecord<String, String> record = new ProducerRecord<>(deadLetterTopic, original.key(), original.value());
        Headers headers = record.headers();
        for (Header header : original.headers()) {
            if (header.value() != null) {
                headers.add(header.key(), header.value());
            }
        }
        put(headers, "dlq-original-topic", original.topic());
        put(headers, "dlq-original-partition", Integer.toString(original.partition()));
        put(headers, "dlq-original-offset", Long.toString(original.offset()));
        put(headers, "dlq-error-type", failure.getClass().getSimpleName());
        put(headers, "dlq-error-message", failure.getMessage() == null ? "" : failure.getMessage());
        return record;
    }

    private static void put(Headers headers, String key, String value) {
        headers.add(key, value.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void close() {
        producer.close(Duration.ofSeconds(5));
    }
}
