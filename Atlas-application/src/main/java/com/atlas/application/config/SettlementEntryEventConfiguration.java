package com.atlas.application.config;

import com.atlas.application.provider.event.EventBrokerPublishers;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 원장 항목 이벤트를 Kafka 로 내보내는 relay 의 producer 와 전용 scheduler(ADR-0167). relay 를 켠 경우에만 만들어진다.
 *
 * <p>설정 근거는 {@link ReservationEventConfiguration} 과 같다(acks=all, idempotence, 전송 시한 안의 덩어리 단위 전송,
 * Boot Kafka 자동구성 미사용). 이벤트 크기가 작아 batch 는 덩어리의 두 배로 맞춘다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "atlas.settlement.entry-event-relay.enabled", havingValue = "true")
public class SettlementEntryEventConfiguration {
    @Bean
    public DefaultKafkaProducerFactory<String, String> settlementEntryEventProducerFactory(
            @Value("${atlas.settlement.entry-event-relay.bootstrap-servers:localhost:9092}") String bootstrapServers,
            @Value("${atlas.settlement.entry-event-relay.send-timeout:PT10S}") Duration sendTimeout) {
        if (bootstrapServers.isBlank()) throw new IllegalArgumentException("Invalid entry event relay bootstrap servers");
        if (sendTimeout.compareTo(Duration.ofSeconds(1)) < 0 || sendTimeout.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("Invalid entry event relay send timeout");
        }
        Map<String, Object> config = new HashMap<>();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.ACKS_CONFIG, "all");
        config.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        config.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4");
        int timeoutMillis = Math.toIntExact(sendTimeout.toMillis());
        config.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, timeoutMillis);
        config.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, timeoutMillis / 2);
        config.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, timeoutMillis);
        config.put(ProducerConfig.BATCH_SIZE_CONFIG, EventBrokerPublishers.CHUNK_BYTES * 2);
        config.put(ProducerConfig.LINGER_MS_CONFIG, Math.min(1_000, timeoutMillis / 4));
        return new DefaultKafkaProducerFactory<>(config);
    }

    @Bean
    public KafkaTemplate<String, String> settlementEntryEventKafkaTemplate(
            DefaultKafkaProducerFactory<String, String> settlementEntryEventProducerFactory) {
        KafkaTemplate<String, String> template = new KafkaTemplate<>(settlementEntryEventProducerFactory);
        // 기본 LoggingProducerListener 는 실패한 레코드마다 payload 를 ERROR 로 남긴다. broker 가 멈추면 묶음 하나가 수백 줄이라
        // 끈다. 실패는 publisher 예외와 relay 의 실패 counter, throttle 된 WARN 으로 드러난다.
        template.setProducerListener(new ProducerListener<>() {
        });
        return template;
    }

    @Bean(name = "settlementEntryEventTaskScheduler")
    public ThreadPoolTaskScheduler settlementEntryEventTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-settlement-entry-event-relay-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        return scheduler;
    }
}
