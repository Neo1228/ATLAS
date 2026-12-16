package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Properties;
import org.apache.kafka.clients.producer.ProducerConfig;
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
}
