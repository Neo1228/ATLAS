package com.atlas.application.service;

import com.atlas.application.exception.EventInFlightException;
import com.atlas.application.model.EventInboxClaim;
import com.atlas.application.repository.EventInboxRepository;
import com.atlas.order.dto.response.RefundResponse;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 환불 provider 실행 event consumer. inbox로 eventId 중복을 제거하고 환불 event 서비스가 payment 실행과
 * order 환불 반영을 마친 뒤 inbox 완료와 offset commit을 기록한다.
 */
@Component
@ConditionalOnProperty(name = "atlas.refund.outbox.consumer.enabled", havingValue = "true")
public class RefundPaymentEventConsumer {
    static final String CONSUMER = "refund-payment-event";
    private static final Logger LOGGER = LoggerFactory.getLogger(RefundPaymentEventConsumer.class);
    private static final int SUPPORTED_SCHEMA_VERSION = 1;
    private static final String OUTCOMES_METRIC = "atlas.refund.outbox.consumer.outcomes";
    private final RefundPaymentEventService events;
    private final EventInboxRepository inbox;
    private final MeterRegistry meters;
    private final Duration inboxLease;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public RefundPaymentEventConsumer(RefundPaymentEventService events, EventInboxRepository inbox,
            MeterRegistry meters, @Value("${atlas.refund.outbox.consumer.inbox-lease:PT2M}") Duration inboxLease) {
        if (inboxLease == null || inboxLease.isZero() || inboxLease.isNegative()) {
            throw new IllegalArgumentException("Invalid refund event inbox lease");
        }
        this.events = events;
        this.inbox = inbox;
        this.meters = meters;
        this.inboxLease = inboxLease;
    }

    @KafkaListener(id = "atlas-refund-event-listener",
            topics = "${atlas.refund.outbox.topic:atlas.refund.events}",
            groupId = "${atlas.refund.outbox.consumer.group:atlas-refund-payment-event-consumer}",
            containerFactory = "refundPaymentEventListenerFactory")
    public void onEvent(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        JsonNode body = parse(record.value());
        String eventId = required(body, "eventId");
        EventEnvelopeHeaders.verify(record, eventId, SUPPORTED_SCHEMA_VERSION);
        RefundResponse.RefundEvent event = new RefundResponse.RefundEvent(
                uuid(required(body, "refundId")), uuid(required(body, "paymentOperationId")),
                uuid(required(body, "orderId")), optionalUuid(body, "checkoutId"),
                body.get("amountWon").asLong(), required(body, "paymentIdempotencyKey"),
                instant(required(body, "occurredAt")));
        UUID claimant = UUID.randomUUID();
        EventInboxClaim claim = inbox.claim(CONSUMER, eventId, claimant, inboxLease);
        if (claim == EventInboxClaim.IN_FLIGHT) {
            throw new EventInFlightException("refund event is being processed by another consumer");
        }
        if (claim == EventInboxClaim.DUPLICATE) {
            Counter.builder(OUTCOMES_METRIC).tag("outcome", "duplicate").register(meters).increment();
            acknowledgment.acknowledge();
            return;
        }
        try {
            events.apply(event);
        } catch (RuntimeException failure) {
            try {
                inbox.release(CONSUMER, eventId, claimant);
            } catch (RuntimeException releaseFailure) {
                failure.addSuppressed(releaseFailure);
            }
            throw failure;
        }
        if (!inbox.complete(CONSUMER, eventId, claimant, "completed")) {
            LOGGER.warn("Refund event inbox lease lost before completion eventId={}", eventId);
            throw new EventInFlightException("refund event inbox lease was lost before completion");
        }
        acknowledgment.acknowledge();
    }

    private JsonNode parse(String value) {
        JsonNode event;
        try {
            event = mapper.readTree(value);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("refund event payload is not valid JSON");
        }
        if (event == null || !event.isObject() || !event.path("schemaVersion").isInt()
                || event.get("schemaVersion").asInt() != SUPPORTED_SCHEMA_VERSION) {
            throw new IllegalArgumentException("refund event schemaVersion is missing or unsupported");
        }
        return event;
    }

    private static String required(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || !value.isString() || value.asString().isBlank()) {
            throw new IllegalArgumentException("refund event field is missing: " + field);
        }
        return value.asString();
    }

    private static UUID optionalUuid(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isString() || value.asString().isBlank()) {
            throw new IllegalArgumentException("refund event field is invalid: " + field);
        }
        return UUID.fromString(value.asString());
    }

    private static UUID uuid(String value) {
        return UUID.fromString(value);
    }

    private static Instant instant(String value) {
        try {
            return Instant.parse(value);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("refund event timestamp is invalid");
        }
    }
}
