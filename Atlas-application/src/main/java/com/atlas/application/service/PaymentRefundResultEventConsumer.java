package com.atlas.application.service;

import com.atlas.application.exception.EventInFlightException;
import com.atlas.application.model.EventInboxClaim;
import com.atlas.application.repository.EventInboxRepository;
import com.atlas.payment.dto.response.PaymentRefundResultResponse;
import com.atlas.payment.model.PaymentRefundResultStatus;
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
 * 환불 결과 event consumer. inbox로 eventId 중복을 제거하고 주문 환불 반영과 결과 outbox 완료를 마친 뒤
 * offset commit을 기록한다.
 */
@Component
@ConditionalOnProperty(name = "atlas.payment.outbox.consumer.enabled", havingValue = "true")
public class PaymentRefundResultEventConsumer {
    static final String CONSUMER = "payment-refund-result";
    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentRefundResultEventConsumer.class);
    private static final int SUPPORTED_SCHEMA_VERSION = 1;
    private static final String OUTCOMES_METRIC = "atlas.payment.outbox.consumer.outcomes";
    private final PaymentRefundResultEventService events;
    private final EventInboxRepository inbox;
    private final MeterRegistry meters;
    private final Duration inboxLease;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public PaymentRefundResultEventConsumer(PaymentRefundResultEventService events, EventInboxRepository inbox,
            MeterRegistry meters, @Value("${atlas.payment.outbox.consumer.inbox-lease:PT2M}") Duration inboxLease) {
        if (inboxLease == null || inboxLease.isZero() || inboxLease.isNegative()) {
            throw new IllegalArgumentException("Invalid payment refund result event inbox lease");
        }
        this.events = events;
        this.inbox = inbox;
        this.meters = meters;
        this.inboxLease = inboxLease;
    }

    @KafkaListener(id = "atlas-payment-refund-result-listener",
            topics = "${atlas.payment.outbox.topic:atlas.payment.events}",
            groupId = "${atlas.payment.outbox.consumer.group:atlas-order-refund-result-consumer}",
            containerFactory = "paymentRefundResultEventListenerFactory")
    public void onEvent(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        JsonNode body = parse(record.value());
        String eventId = required(body, "eventId");
        EventEnvelopeHeaders.verify(record, eventId, SUPPORTED_SCHEMA_VERSION);
        PaymentRefundResultResponse.Event event = new PaymentRefundResultResponse.Event(
                UUID.fromString(required(body, "refundOperationId")),
                UUID.fromString(required(body, "attemptId")),
                status(required(body, "status")),
                optionalText(body, "providerRefundId"),
                body.get("amountWon").asLong(),
                required(body, "currency"),
                body.get("aggregateVersion").asInt(),
                instant(required(body, "occurredAt")));
        UUID claimant = UUID.randomUUID();
        EventInboxClaim claim = inbox.claim(CONSUMER, eventId, claimant, inboxLease);
        if (claim == EventInboxClaim.IN_FLIGHT) {
            throw new EventInFlightException("payment refund result event is being processed by another consumer");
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
            LOGGER.warn("Payment refund result event inbox lease lost before completion eventId={}", eventId);
            throw new EventInFlightException("payment refund result event inbox lease was lost before completion");
        }
        acknowledgment.acknowledge();
    }

    private JsonNode parse(String value) {
        JsonNode event;
        try {
            event = mapper.readTree(value);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("payment refund result event payload is not valid JSON");
        }
        if (event == null || !event.isObject() || !event.path("schemaVersion").isInt()
                || event.get("schemaVersion").asInt() != SUPPORTED_SCHEMA_VERSION) {
            throw new IllegalArgumentException("payment refund result event schemaVersion is missing or unsupported");
        }
        return event;
    }

    private static String required(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || !value.isString() || value.asString().isBlank()) {
            throw new IllegalArgumentException("payment refund result event field is missing: " + field);
        }
        return value.asString();
    }

    private static String optionalText(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isString()) {
            throw new IllegalArgumentException("payment refund result event field is invalid: " + field);
        }
        return value.asString();
    }

    private static PaymentRefundResultStatus status(String value) {
        try {
            return PaymentRefundResultStatus.valueOf(value);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("payment refund result event status is invalid");
        }
    }

    private static Instant instant(String value) {
        try {
            return Instant.parse(value);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("payment refund result event timestamp is invalid");
        }
    }
}
