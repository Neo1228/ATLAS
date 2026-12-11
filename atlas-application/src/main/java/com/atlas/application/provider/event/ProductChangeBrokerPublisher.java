package com.atlas.application.provider.event;

import com.atlas.catalog.dto.response.ProductChangeResponse;
import com.atlas.catalog.service.ProductChangePublisher;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * 상품 변경 이벤트를 Kafka topic에 보낸다(ADR-0168).
 *
 * <p>key는 productId라서 같은 상품의 이벤트는 같은 파티션에서 순서가 유지된다. 묶음 전체의 ack(acks=all)를 기다리고,
 * 하나라도 실패하면 예외를 던져 outbox 표시가 롤백되게 한다. 소비자는 payload의 {@code version}으로 중복·역전을 거른다.
 */
@Component
@ConditionalOnProperty(name = "atlas.catalog.change-event-relay.enabled", havingValue = "true")
public class ProductChangeBrokerPublisher implements ProductChangePublisher {
    private final Producer<String, String> producer;
    private final String topic;
    private final Duration awaitTimeout;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public ProductChangeBrokerPublisher(@Qualifier("catalogChangeProducer") Producer<String, String> producer,
            @Value("${atlas.catalog.change-event-relay.topic:atlas.catalog.product-changes}") String topic,
            @Value("${atlas.catalog.change-event-relay.send-timeout:PT10S}") Duration sendTimeout) {
        if (topic.isBlank()) throw new IllegalArgumentException("Invalid catalog change topic");
        this.producer = producer;
        this.topic = topic;
        this.awaitTimeout = sendTimeout.plusSeconds(1);
    }

    @Override
    public void publish(List<ProductChangeResponse> batch) {
        List<Future<?>> sends = new ArrayList<>(batch.size());
        for (ProductChangeResponse change : batch) {
            sends.add(producer.send(new ProducerRecord<>(topic, change.productId().toString(),
                    mapper.writeValueAsString(change))));
        }
        producer.flush();
        long deadline = System.nanoTime() + awaitTimeout.toNanos();
        try {
            for (Future<?> send : sends) send.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Catalog change publish interrupted", exception);
        } catch (ExecutionException | TimeoutException exception) {
            throw new IllegalStateException("Catalog change publish failed", exception);
        }
    }
}
