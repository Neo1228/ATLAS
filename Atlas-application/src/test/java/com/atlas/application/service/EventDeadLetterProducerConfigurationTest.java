package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Properties;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;

class EventDeadLetterProducerConfigurationTest {
    @Test
    void dlqPublisherAndReplayBoundedWithinCallerTimeout() {
        Properties publisher = EventDeadLetterPublisher.producerConfig("localhost:9092");
        Properties replay = EventDeadLetterOperatorService.replayProducerConfig("localhost:9092");

        for (Properties config : new Properties[] {publisher, replay}) {
            assertThat(config.getProperty(ProducerConfig.COMPRESSION_TYPE_CONFIG)).isEqualTo("lz4");
            assertThat(String.valueOf(config.get(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG))).isEqualTo("5000");
            assertThat(String.valueOf(config.get(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG))).isEqualTo("2500");
            assertThat(String.valueOf(config.get(ProducerConfig.MAX_BLOCK_MS_CONFIG))).isEqualTo("5000");
        }
    }

    @Test
    void dlqRecordPreservesOriginalHeadersAndDoesNotFixOriginalPartition() {
        ConsumerRecord<String, String> original = new ConsumerRecord<>("atlas.settlement.ledger-entries", 7, 19L,
                "seller-1", "{}");
        original.headers().add("event-id", "event-7".getBytes(StandardCharsets.UTF_8));
        original.headers().add("schema-version", "1".getBytes(StandardCharsets.UTF_8));

        ProducerRecord<String, String> record = EventDeadLetterPublisher.deadLetterRecord(
                "atlas.settlement.ledger-entries.dlq", original, new IllegalArgumentException("bad"));

        assertThat(record.partition()).as("DLQ partition 수가 원본과 달라도 producer가 고른다").isNull();
        assertThat(record.key()).isEqualTo("seller-1");
        assertThat(record.value()).isEqualTo("{}");
        assertThat(new String(record.headers().lastHeader("event-id").value(), StandardCharsets.UTF_8))
                .isEqualTo("event-7");
        assertThat(new String(record.headers().lastHeader("schema-version").value(), StandardCharsets.UTF_8))
                .isEqualTo("1");
        assertThat(new String(record.headers().lastHeader("dlq-original-partition").value(), StandardCharsets.UTF_8))
                .isEqualTo("7");
        assertThat(new String(record.headers().lastHeader("dlq-original-offset").value(), StandardCharsets.UTF_8))
                .isEqualTo("19");
    }
}
