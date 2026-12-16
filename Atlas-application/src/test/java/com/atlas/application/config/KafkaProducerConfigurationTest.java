package com.atlas.application.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.Test;

class KafkaProducerConfigurationTest {
    @Test
    void relayFactoriesUseLz4AndBoundTimeoutLingerOrdering() {
        Map<String, Object> reservation = new ReservationEventConfiguration()
                .reservationEventProducerFactory("localhost:9092", Duration.ofSeconds(1))
                .getConfigurationProperties();
        assertThat(reservation)
                .containsEntry(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4")
                .containsEntry(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 1_000)
                .containsEntry(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 500)
                .containsEntry(ProducerConfig.LINGER_MS_CONFIG, 250);

        Map<String, Object> settlement = new SettlementEntryEventConfiguration()
                .settlementEntryEventProducerFactory("localhost:9092", Duration.ofSeconds(1))
                .getConfigurationProperties();
        assertThat(settlement)
                .containsEntry(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4")
                .containsEntry(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 1_000)
                .containsEntry(ProducerConfig.LINGER_MS_CONFIG, 250);

        Map<String, Object> notification = new NotificationEventConfiguration()
                .notificationEventProducerFactory("localhost:9092", Duration.ofSeconds(1))
                .getConfigurationProperties();
        assertThat(notification)
                .containsEntry(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4")
                .containsEntry(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 1_000)
                .containsEntry(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 500);
    }

    @Test
    void catalogChangesUseLz4AndBoundedTimeouts() {
        Map<String, Object> catalog = CatalogChangeEventConfiguration
                .producerConfig("localhost:9092", Duration.ofSeconds(1));
        assertThat(catalog)
                .containsEntry(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4")
                .containsEntry(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 1_000)
                .containsEntry(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 500);
    }
}
