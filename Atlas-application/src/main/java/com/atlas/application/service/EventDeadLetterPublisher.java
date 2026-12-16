package com.atlas.application.service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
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
        Properties config = new Properties();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        this.producer = new KafkaProducer<>(config);
    }

    void publish(String deadLetterTopic, ConsumerRecord<String, String> original, RuntimeException failure) {
        ProducerRecord<String, String> record = new ProducerRecord<>(deadLetterTopic, original.partition(),
                original.key(), original.value());
        Headers headers = record.headers();
        put(headers, "dlq-original-topic", original.topic());
        put(headers, "dlq-original-partition", Integer.toString(original.partition()));
        put(headers, "dlq-original-offset", Long.toString(original.offset()));
        put(headers, "dlq-error-type", failure.getClass().getSimpleName());
        put(headers, "dlq-error-message", failure.getMessage() == null ? "" : failure.getMessage());
        try {
            producer.send(record).get(5, TimeUnit.SECONDS);
            LOGGER.warn("Event moved to dead-letter topic topic={} originalTopic={} partition={} offset={}",
                    deadLetterTopic, original.topic(), original.partition(), original.offset());
        } catch (Exception sendFailure) {
            if (sendFailure instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("Dead-letter publish failed: " + deadLetterTopic, sendFailure);
        }
    }

    private static void put(Headers headers, String key, String value) {
        headers.add(key, value.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void close() {
        producer.close(Duration.ofSeconds(5));
    }
}
