package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;

class EventEnvelopeHeadersTest {
    @Test
    void acceptsLegacyRecordWithoutHeadersAndMatchingHeaders() {
        ConsumerRecord<String, String> legacy = new ConsumerRecord<>("topic", 0, 1L, "k", "v");
        EventEnvelopeHeaders.verify(legacy, "event-1", 1);

        ConsumerRecord<String, String> matching = new ConsumerRecord<>("topic", 0, 1L, "k", "v");
        matching.headers().add(EventEnvelopeHeaders.EVENT_ID, "event-1".getBytes(StandardCharsets.UTF_8));
        matching.headers().add(EventEnvelopeHeaders.SCHEMA_VERSION, "1".getBytes(StandardCharsets.UTF_8));
        EventEnvelopeHeaders.verify(matching, "event-1", 1);
    }

    @Test
    void rejectsPayloadAndHeaderMismatch() {
        ConsumerRecord<String, String> record = new ConsumerRecord<>("topic", 0, 1L, "k", "v");
        record.headers().add(EventEnvelopeHeaders.EVENT_ID, "event-2".getBytes(StandardCharsets.UTF_8));
        record.headers().add(EventEnvelopeHeaders.SCHEMA_VERSION, "2".getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> EventEnvelopeHeaders.verify(record, "event-1", 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Event id header");
        assertThatThrownBy(() -> EventEnvelopeHeaders.verify(record, "event-2", 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Schema version header");
    }
}
