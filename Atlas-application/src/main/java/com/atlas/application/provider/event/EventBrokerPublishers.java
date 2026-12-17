package com.atlas.application.provider.event;

import com.atlas.order.dto.response.RefundResponse;

import com.atlas.account.dto.response.AccountResponse;
import com.atlas.account.service.AccountNotificationPublisher;
import com.atlas.application.service.AuditEventPublisher;
import com.atlas.catalog.dto.response.ProductChangeResponse;
import com.atlas.catalog.service.ProductChangePublisher;

import com.atlas.order.dto.response.ReservationWorkflowResponse;
import com.atlas.order.service.RefundPaymentEventPublisher;
import com.atlas.payment.dto.response.PaymentRefundResultResponse;
import com.atlas.payment.service.PaymentRefundResultEventPublisher;
import com.atlas.order.service.ReservationEventPublisher;
import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import com.atlas.settlement.service.SettlementEntryEventPublisher;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Kafka 이벤트 publisher 모음. 네 stream 이 공유하는 chunk/ack/시간 제한 규칙을 한 곳에 두고
 * 각 publisher 는 payload 계약과 전달 순서만 맡는다(ADR-0103, ADR-0167, ADR-0168, ADR-0169).
 */
public final class EventBrokerPublishers {
    public static final String EVENT_ID_HEADER = "event-id";
    public static final String SCHEMA_VERSION_HEADER = "schema-version";
    public static final int SCHEMA_VERSION = 1;
    public static final int CHUNK_BYTES = 64 * 1024;
    private static final int RECORD_OVERHEAD_BYTES = 128;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private EventBrokerPublishers() {
    }

    /**
     * 한 묶음을 producer batch 반 크기 이하의 덩어리로 나눠 flush하고 모든 ack를 기다린다.
     * 실패나 시간 초과면 예외를 던져 relay가 cursor를 옮기지 못하게 한다(EXP-091).
     */
    static final class BatchSender {
        private final Duration awaitTimeout;

        BatchSender(Duration sendTimeout) {
            if (sendTimeout == null || sendTimeout.isZero() || sendTimeout.isNegative()) {
                throw new IllegalArgumentException("Invalid event relay send timeout");
            }
            this.awaitTimeout = sendTimeout.plusSeconds(1);
        }

        void send(KafkaTemplate<String, String> kafka, String topic, List<Outgoing> records, String failure) {
            long startedAt = System.nanoTime();
            List<CompletableFuture<?>> sends = new ArrayList<>();
            int chunkBytes = 0;
            for (Outgoing outgoing : records) {
                int size = outgoing.payload().length() + RECORD_OVERHEAD_BYTES;
                if (!sends.isEmpty() && chunkBytes + size > CHUNK_BYTES) {
                    awaitKafka(kafka, sends, failure);
                    sends.clear();
                    chunkBytes = 0;
                    if (System.nanoTime() - startedAt > awaitTimeout.toNanos()) {
                        throw new IllegalStateException(failure + " exceeded the send timeout");
                    }
                }
                sends.add(kafka.send(record(topic, outgoing)));
                chunkBytes += size;
            }
            awaitKafka(kafka, sends, failure);
        }

        void send(Producer<String, String> producer, String topic, List<Outgoing> records, String failure) {
            long startedAt = System.nanoTime();
            List<Future<?>> sends = new ArrayList<>();
            int chunkBytes = 0;
            for (Outgoing outgoing : records) {
                int size = outgoing.payload().length() + RECORD_OVERHEAD_BYTES;
                if (!sends.isEmpty() && chunkBytes + size > CHUNK_BYTES) {
                    awaitProducer(producer, sends, failure);
                    sends.clear();
                    chunkBytes = 0;
                    if (System.nanoTime() - startedAt > awaitTimeout.toNanos()) {
                        throw new IllegalStateException(failure + " exceeded the send timeout");
                    }
                }
                sends.add(producer.send(record(topic, outgoing)));
                chunkBytes += size;
            }
            awaitProducer(producer, sends, failure);
        }

        /** 모든 이벤트 레코드가 중복 제거용 event-id와 계약 schemaVersion 헤더를 갖는다. */
        private static ProducerRecord<String, String> record(String topic, Outgoing outgoing) {
            ProducerRecord<String, String> record = new ProducerRecord<>(topic, outgoing.key(), outgoing.payload());
            record.headers().add(EVENT_ID_HEADER, outgoing.eventId().getBytes(StandardCharsets.UTF_8));
            record.headers().add(SCHEMA_VERSION_HEADER,
                    Integer.toString(outgoing.schemaVersion()).getBytes(StandardCharsets.UTF_8));
            return record;
        }

        private void awaitKafka(KafkaTemplate<String, String> kafka, List<CompletableFuture<?>> sends, String failure) {
            kafka.flush();
            try {
                CompletableFuture.allOf(sends.toArray(new CompletableFuture<?>[0]))
                        .get(awaitTimeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure + " interrupted", exception);
            } catch (ExecutionException | TimeoutException exception) {
                throw new IllegalStateException(failure + " failed", exception);
            }
        }

        private void awaitProducer(Producer<String, String> producer, List<Future<?>> sends, String failure) {
            producer.flush();
            long deadline = System.nanoTime() + awaitTimeout.toNanos();
            try {
                for (Future<?> send : sends) send.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(failure + " interrupted", exception);
            } catch (ExecutionException | TimeoutException exception) {
                throw new IllegalStateException(failure + " failed", exception);
            }
        }
    }

    record Outgoing(String key, String payload, String eventId, int schemaVersion) {
        Outgoing {
            if (eventId == null || eventId.isBlank()) {
                throw new IllegalArgumentException("Event id is required");
            }
            if (schemaVersion < 1) {
                throw new IllegalArgumentException("Invalid event schema version");
            }
        }
    }

    @Component
    @ConditionalOnProperty(name = "atlas.order-inventory-reservation.event-relay.enabled", havingValue = "true")
    public static final class Reservation implements ReservationEventPublisher {
        private final KafkaTemplate<String, String> kafka;
        private final String topic;
        private final BatchSender sender;

        public Reservation(
                @Qualifier("reservationEventKafkaTemplate") KafkaTemplate<String, String> kafka,
                @Value("${atlas.order-inventory-reservation.event-relay.topic:atlas.order-inventory.events}") String topic,
                @Value("${atlas.order-inventory-reservation.event-relay.send-timeout:PT10S}") Duration sendTimeout) {
            if (topic.isBlank()) throw new IllegalArgumentException("Invalid event relay topic");
            this.kafka = kafka;
            this.topic = topic;
            this.sender = new BatchSender(sendTimeout);
        }

        @Override
        public void publish(List<ReservationWorkflowResponse.ReservationEvent> batch) {
            List<Outgoing> records = new ArrayList<>(batch.size());
            for (ReservationWorkflowResponse.ReservationEvent event : batch) {
                records.add(new Outgoing(event.workflowId().toString(), payload(event), event.eventId(), SCHEMA_VERSION));
            }
            sender.send(kafka, topic, records, "Order inventory event publish");
        }

        private String payload(ReservationWorkflowResponse.ReservationEvent event) {
            return MAPPER.writeValueAsString(new Payload(SCHEMA_VERSION, event.eventId(), event.eventSeq(),
                    event.workflowId().toString(), event.orderId().toString(), event.aggregateVersion(), event.eventType(),
                    event.lastErrorCode(), event.occurredAt().toString()));
        }

        record Payload(int schemaVersion, String eventId, long eventSeq, String workflowId, String orderId,
                long aggregateVersion, String eventType, String lastErrorCode, String occurredAt) {
        }
    }

    @Component
    @ConditionalOnProperty(name = "atlas.settlement.entry-event-relay.enabled", havingValue = "true")
    public static final class Settlement implements SettlementEntryEventPublisher {
        public static final String KIND_ENTRY = "ENTRY";
        public static final String KIND_CHECKSUM = "CHECKSUM";
        private final KafkaTemplate<String, String> kafka;
        private final String topic;
        private final BatchSender sender;

        public Settlement(KafkaTemplate<String, String> kafka,
                @Value("${atlas.settlement.entry-event-relay.topic:atlas.settlement.ledger-entries}") String topic,
                @Value("${atlas.settlement.entry-event-relay.send-timeout:PT10S}") Duration sendTimeout) {
            if (topic.isBlank()) throw new IllegalArgumentException("Invalid entry event relay topic");
            this.kafka = kafka;
            this.topic = topic;
            this.sender = new BatchSender(sendTimeout);
        }

        @Override
        public void publish(List<SettlementEntryEventResponse.Entry> entries,
                List<SettlementEntryEventResponse.Checksum> checksums) {
            List<Outgoing> records = new ArrayList<>(entries.size() + checksums.size());
            for (SettlementEntryEventResponse.Entry entry : entries) {
                String eventId = entryEventId(entry);
                records.add(new Outgoing(entry.sellerId().toString(), entryPayload(entry, eventId), eventId,
                        SCHEMA_VERSION));
            }
            for (SettlementEntryEventResponse.Checksum checksum : checksums) {
                String eventId = checksumEventId(checksum);
                records.add(new Outgoing(checksum.sellerId().toString(), checksumPayload(checksum, eventId), eventId,
                        SCHEMA_VERSION));
            }
            sender.send(kafka, topic, records, "Settlement entry event publish");
        }

        static String entryEventId(SettlementEntryEventResponse.Entry entry) {
            return entry.ledgerEntryId().toString();
        }

        /** 같은 판매자·구간의 대사 값은 다시 계산해도 같은 eventId를 갖는다. */
        static String checksumEventId(SettlementEntryEventResponse.Checksum checksum) {
            return checksum.sellerId() + ":checksum:" + checksum.fromTxId() + ":" + checksum.fromEventSeq() + ":"
                    + checksum.toTxId() + ":" + checksum.toEventSeq();
        }

        String entryPayload(SettlementEntryEventResponse.Entry entry, String eventId) {
            return MAPPER.writeValueAsString(new EntryPayload(SCHEMA_VERSION, eventId, KIND_ENTRY,
                    entry.ledgerEntryId().toString(), entry.sellerId().toString(), entry.journalId().toString(),
                    entry.accountCode(), entry.entrySide(), entry.amountWon(), entry.recordedAt().toString(),
                    entry.txId(), entry.eventSeq(), entry.occurredAt().toString()));
        }

        String checksumPayload(SettlementEntryEventResponse.Checksum checksum, String eventId) {
            return MAPPER.writeValueAsString(new ChecksumPayload(SCHEMA_VERSION, eventId, KIND_CHECKSUM,
                    checksum.sellerId().toString(), checksum.fromTxId(), checksum.fromEventSeq(), checksum.toTxId(),
                    checksum.toEventSeq(), checksum.entryCount(), checksum.signedAmountWon(), checksum.entryHash()));
        }

        record EntryPayload(int schemaVersion, String eventId, String kind, String ledgerEntryId, String sellerId,
                String journalId, String accountCode, String entrySide, long amountWon, String recordedAt, long txId,
                long eventSeq, String occurredAt) {
        }

        record ChecksumPayload(int schemaVersion, String eventId, String kind, String sellerId, long fromTxId,
                long fromEventSeq, long toTxId, long toEventSeq, long entryCount, long signedAmountWon,
                long entryHash) {
        }
    }

    @Component
    @ConditionalOnProperty(name = "atlas.catalog.change-event-relay.enabled", havingValue = "true")
    public static final class ProductChange implements ProductChangePublisher {
        private final Producer<String, String> producer;
        private final String topic;
        private final BatchSender sender;

        public ProductChange(@Qualifier("catalogChangeProducer") Producer<String, String> producer,
                @Value("${atlas.catalog.change-event-relay.topic:atlas.catalog.product-changes}") String topic,
                @Value("${atlas.catalog.change-event-relay.send-timeout:PT10S}") Duration sendTimeout) {
            if (topic.isBlank()) throw new IllegalArgumentException("Invalid catalog change topic");
            this.producer = producer;
            this.topic = topic;
            this.sender = new BatchSender(sendTimeout);
        }

        @Override
        public void publish(List<ProductChangeResponse> batch) {
            List<Outgoing> records = new ArrayList<>(batch.size());
            for (ProductChangeResponse change : batch) {
                records.add(new Outgoing(change.productId().toString(), MAPPER.writeValueAsString(change),
                        Long.toString(change.eventId()), change.schemaVersion()));
            }
            sender.send(producer, topic, records, "Catalog change publish");
        }
    }

    @Component
    @ConditionalOnProperty(name = "atlas.notification.relay.enabled", havingValue = "true")
    public static final class Notification implements AccountNotificationPublisher, AuditEventPublisher {
        private final KafkaTemplate<String, String> kafka;
        private final String notificationTopic;
        private final String auditTopic;
        private final BatchSender sender;

        public Notification(
                @Qualifier("notificationEventKafkaTemplate") KafkaTemplate<String, String> kafka,
                @Value("${atlas.notification.topic:atlas.notification.events}") String notificationTopic,
                @Value("${atlas.audit.topic:atlas.audit.events}") String auditTopic,
                @Value("${atlas.notification.relay.send-timeout:PT10S}") Duration sendTimeout) {
            if (notificationTopic.isBlank() || auditTopic.isBlank()) throw new IllegalArgumentException("Invalid topic");
            this.kafka = kafka;
            this.notificationTopic = notificationTopic;
            this.auditTopic = auditTopic;
            this.sender = new BatchSender(sendTimeout);
        }

        @Override
        public void publish(List<AccountResponse.NotificationRequest> batch) {
            List<Outgoing> records = new ArrayList<>(batch.size());
            for (AccountResponse.NotificationRequest request : batch) {
                String payload = MAPPER.writeValueAsString(new NotificationPayload(SCHEMA_VERSION, request.eventId(),
                        request.accountId().toString(), request.purpose(), request.requestedAt().toString()));
                records.add(new Outgoing(request.accountId().toString(), payload, request.eventId(), SCHEMA_VERSION));
            }
            sender.send(kafka, notificationTopic, records, "Notification event publish");
        }

        @Override
        public void publishAudit(List<Map.Entry<String, String>> keyedPayloads) {
            List<Outgoing> records = new ArrayList<>(keyedPayloads.size());
            for (Map.Entry<String, String> keyed : keyedPayloads) {
                records.add(auditOutgoing(keyed));
            }
            sender.send(kafka, auditTopic, records, "Notification event publish");
        }

        /** 감사 payload의 봉투 필드(eventId, schemaVersion)를 헤더에 같은 값으로 싣는다. */
        private static Outgoing auditOutgoing(Map.Entry<String, String> keyed) {
            JsonNode payload;
            try {
                payload = MAPPER.readTree(keyed.getValue());
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("Audit event payload is not valid JSON", invalid);
            }
            if (payload == null || !payload.isObject()) {
                throw new IllegalArgumentException("Audit event payload must be a JSON object");
            }
            JsonNode eventId = payload.get("eventId");
            if (eventId == null || !eventId.isString() || eventId.asString().isBlank()) {
                throw new IllegalArgumentException("Audit event eventId is missing");
            }
            JsonNode schemaVersion = payload.get("schemaVersion");
            if (schemaVersion == null || !schemaVersion.isInt()) {
                throw new IllegalArgumentException("Audit event schemaVersion is missing");
            }
            return new Outgoing(keyed.getKey(), keyed.getValue(), eventId.asString(), schemaVersion.asInt());
        }

        /** 알림 topic의 JSON 계약. 토큰·수신 주소는 싣지 않는다(ADR-0102 결정 3). */
        public record NotificationPayload(int schemaVersion, String eventId, String accountId, String purpose,
                String requestedAt) {
        }
    }

    @Component
    @ConditionalOnProperty(name = "atlas.refund.outbox.relay.enabled", havingValue = "true")
    public static final class RefundPayment implements RefundPaymentEventPublisher {
        private final KafkaTemplate<String, String> kafka;
        private final String topic;
        private final BatchSender sender;

        public RefundPayment(
                @Qualifier("refundPaymentEventKafkaTemplate") KafkaTemplate<String, String> kafka,
                @Value("${atlas.refund.outbox.topic:atlas.refund.events}") String topic,
                @Value("${atlas.refund.outbox.relay.send-timeout:PT10S}") Duration sendTimeout) {
            if (topic.isBlank()) throw new IllegalArgumentException("Invalid refund event topic");
            this.kafka = kafka;
            this.topic = topic;
            this.sender = new BatchSender(sendTimeout);
        }

        @Override
        public void publish(List<RefundResponse.RefundEvent> batch) {
            List<Outgoing> records = new ArrayList<>(batch.size());
            for (RefundResponse.RefundEvent event : batch) {
                String eventId = event.refundId() + ":" + event.paymentOperationId();
                String payload = MAPPER.writeValueAsString(new RefundPaymentPayload(SCHEMA_VERSION, eventId,
                        event.refundId().toString(), event.paymentOperationId().toString(),
                        event.orderId().toString(), event.checkoutId() == null ? null : event.checkoutId().toString(),
                        event.amountWon(), event.paymentIdempotencyKey(), event.createdAt().toString()));
                records.add(new Outgoing(event.refundId().toString(), payload, eventId, SCHEMA_VERSION));
            }
            sender.send(kafka, topic, records, "Refund payment event publish");
        }

        public record RefundPaymentPayload(int schemaVersion, String eventId, String refundId,
                String paymentOperationId, String orderId, String checkoutId, long amountWon,
                String paymentIdempotencyKey, String occurredAt) {
        }
    }

    @Component
    @ConditionalOnProperty(name = "atlas.payment.outbox.relay.enabled", havingValue = "true")
    public static final class PaymentRefundResult implements PaymentRefundResultEventPublisher {
        private final KafkaTemplate<String, String> kafka;
        private final String topic;
        private final BatchSender sender;

        public PaymentRefundResult(
                @Qualifier("paymentRefundResultEventKafkaTemplate") KafkaTemplate<String, String> kafka,
                @Value("${atlas.payment.outbox.topic:atlas.payment.events}") String topic,
                @Value("${atlas.payment.outbox.relay.send-timeout:PT10S}") Duration sendTimeout) {
            if (topic.isBlank()) throw new IllegalArgumentException("Invalid payment refund result event topic");
            this.kafka = kafka;
            this.topic = topic;
            this.sender = new BatchSender(sendTimeout);
        }

        @Override
        public void publish(List<PaymentRefundResultResponse.Event> batch) {
            List<Outgoing> records = new ArrayList<>(batch.size());
            for (PaymentRefundResultResponse.Event event : batch) {
                String eventId = event.refundOperationId() + ":" + event.aggregateVersion();
                String payload = MAPPER.writeValueAsString(new PaymentRefundResultPayload(SCHEMA_VERSION, eventId,
                        event.refundOperationId().toString(), event.attemptId().toString(), event.status().name(),
                        event.providerRefundId(), event.amountWon(), event.currency(), event.aggregateVersion(),
                        event.occurredAt().toString()));
                records.add(new Outgoing(event.refundOperationId().toString(), payload, eventId, SCHEMA_VERSION));
            }
            sender.send(kafka, topic, records, "Payment refund result event publish");
        }

        public record PaymentRefundResultPayload(int schemaVersion, String eventId, String refundOperationId,
                String attemptId, String status, String providerRefundId, long amountWon, String currency,
                int aggregateVersion, String occurredAt) {
        }
    }
}
