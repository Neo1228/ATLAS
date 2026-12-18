package com.atlas.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.atlas.application.config.PaymentRefundResultEventConfiguration;
import com.atlas.application.provider.event.EventBrokerPublishers;
import com.atlas.payment.dto.response.PaymentRefundResultResponse;
import com.atlas.payment.model.PaymentRefundResultStatus;
import com.atlas.payment.service.PaymentRefundResultEventPublisher;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

/**
 * broker pause가 전송 시한보다 길면 relay가 실패로 본 전송을 다시 내보내면서 같은 eventId record가 두 번 기록된다.
 * producer는 acks=all, idempotence=true지만 delivery timeout 만료 뒤의 재전송은 새 batch라 idempotence가 막지 못한다.
 * 중복은 at-least-once 계약이고 consumer inbox가 eventId로 흡수한다(EXP-234, EXP-238).
 */
@Testcontainers
class PaymentRefundResultEventRelayFaultIntegrationTest {
    private static final String TOPIC = "atlas.payment.events.fault";
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(2);

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

    @Test
    void brokerPausePastSendTimeoutMakesRelayRepublishTheSameEventId() throws Exception {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1))).all().get(30, TimeUnit.SECONDS);
        }
        PaymentRefundResultEventConfiguration configuration = new PaymentRefundResultEventConfiguration();
        DefaultKafkaProducerFactory<String, String> factory =
                configuration.paymentRefundResultEventProducerFactory(KAFKA.getBootstrapServers(), SEND_TIMEOUT);
        try {
            KafkaTemplate<String, String> template = configuration.paymentRefundResultEventKafkaTemplate(factory);
            PaymentRefundResultEventPublisher publisher =
                    new EventBrokerPublishers.PaymentRefundResult(template, TOPIC, SEND_TIMEOUT);
            PaymentRefundResultResponse.Event warmup = event("warmup");
            String warmupEventId = warmup.refundOperationId() + ":" + warmup.aggregateVersion();
            publisher.publish(List.of(warmup));

            PaymentRefundResultResponse.Event target = event("target");
            String targetEventId = target.refundOperationId() + ":" + target.aggregateVersion();
            KAFKA.getDockerClient().pauseContainerCmd(KAFKA.getContainerId()).exec();
            try {
                assertThatThrownBy(() -> publisher.publish(List.of(target)))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("failed");
            } finally {
                KAFKA.getDockerClient().unpauseContainerCmd(KAFKA.getContainerId()).exec();
            }
            // relay가 시한 뒤 다시 내보내는 경로와 같은 재발행이다.
            publisher.publish(List.of(target));

            List<String> targetEventIds = new ArrayList<>();
            List<String> warmupEventIds = new ArrayList<>();
            try (KafkaConsumer<String, String> consumer = consumer()) {
                TopicPartition partition = new TopicPartition(TOPIC, 0);
                consumer.assign(List.of(partition));
                consumer.seekToBeginning(List.of(partition));
                await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                    for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(500))) {
                        String eventId = header(record, EventBrokerPublishers.EVENT_ID_HEADER);
                        if (targetEventId.equals(eventId)) targetEventIds.add(eventId);
                        else if (warmupEventId.equals(eventId)) warmupEventIds.add(eventId);
                    }
                    assertThat(targetEventIds).as("시한 만료와 재발행 뒤 같은 eventId가 두 번 기록된다").hasSize(2);
                });
            }
            assertThat(warmupEventIds).hasSize(1);
        } finally {
            factory.destroy();
        }
    }

    private static PaymentRefundResultResponse.Event event(String tag) {
        return new PaymentRefundResultResponse.Event(UUID.randomUUID(), UUID.randomUUID(),
                PaymentRefundResultStatus.COMPLETED, "provider-refund-" + tag, 1_000, "KRW", 1,
                Instant.parse("2026-12-18T00:00:00Z"));
    }

    private static KafkaConsumer<String, String> consumer() {
        return new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "relay-fault-audit-" + UUID.randomUUID(),
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class));
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
