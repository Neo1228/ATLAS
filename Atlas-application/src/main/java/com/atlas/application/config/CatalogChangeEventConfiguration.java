package com.atlas.application.config;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 상품 변경 outbox relay의 Kafka producer와 전용 scheduler(ADR-0168). 켠 경우에만 만들어진다.
 *
 * <p>예약 이벤트 relay(ADR-0067)와 설정을 공유하지 않는다. {@code KafkaTemplate} 빈을 만들면 그쪽 publisher의 주입
 * 대상과 겹치므로 {@link Producer}를 직접 둔다. acks=all, idempotence=true라서 retry가 있어도 파티션 안 순서와
 * 중복 방지가 유지된다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "atlas.catalog.change-event-relay.enabled", havingValue = "true")
public class CatalogChangeEventConfiguration {
    @Bean(name = "catalogChangeProducer", destroyMethod = "close")
    public Producer<String, String> catalogChangeProducer(
            @Value("${atlas.catalog.change-event-relay.bootstrap-servers:localhost:9092}") String bootstrapServers,
            @Value("${atlas.catalog.change-event-relay.send-timeout:PT10S}") Duration sendTimeout) {
        return new KafkaProducer<>(producerConfig(bootstrapServers, sendTimeout));
    }

    static Map<String, Object> producerConfig(String bootstrapServers, Duration sendTimeout) {
        if (bootstrapServers.isBlank()) throw new IllegalArgumentException("Invalid catalog change bootstrap servers");
        if (sendTimeout.compareTo(Duration.ofSeconds(1)) < 0 || sendTimeout.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("Invalid catalog change send timeout");
        }
        int timeoutMillis = Math.toIntExact(sendTimeout.toMillis());
        Map<String, Object> config = new HashMap<>();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        config.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4");
        config.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, timeoutMillis);
        config.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, timeoutMillis / 2);
        config.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, timeoutMillis);
        config.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        return config;
    }

    /** Kafka 전송 대기가 다른 scheduler 작업을 막지 않도록 전용 thread 하나를 둔다. */
    @Bean(name = "catalogChangeTaskScheduler")
    public ThreadPoolTaskScheduler catalogChangeTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-catalog-change-relay-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        return scheduler;
    }
}
