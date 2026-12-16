package com.atlas.application.service;

import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;

/**
 * producer가 싣는 event-id·schema-version header와 payload 봉투가 같은지 소비 경계에서 확인한다.
 * header가 없는 과거 레코드는 거부하지 않고, header가 있으면 payload eventId·schemaVersion과 정확히 일치해야 한다.
 */
final class EventEnvelopeHeaders {
    static final String EVENT_ID = "event-id";
    static final String SCHEMA_VERSION = "schema-version";

    private EventEnvelopeHeaders() {
    }

    static void verify(ConsumerRecord<String, String> record, String payloadEventId, int payloadSchemaVersion) {
        if (payloadEventId == null || payloadEventId.isBlank()) {
            throw new IllegalArgumentException("Event payload eventId is required");
        }
        String headerEventId = header(record, EVENT_ID);
        if (headerEventId != null && !headerEventId.equals(payloadEventId)) {
            throw new IllegalArgumentException("Event id header does not match payload eventId");
        }
        String headerVersion = header(record, SCHEMA_VERSION);
        if (headerVersion != null && !headerVersion.equals(Integer.toString(payloadSchemaVersion))) {
            throw new IllegalArgumentException("Schema version header does not match payload schemaVersion");
        }
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        if (header == null || header.value() == null) return null;
        String value = new String(header.value(), StandardCharsets.UTF_8);
        return value.isBlank() ? null : value;
    }
}
