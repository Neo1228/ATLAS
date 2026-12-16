package com.atlas.application.config;

import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * 투영 consumer 의 container 설정. Boot Kafka 자동구성에 기대지 않고(전역 producer/admin 설정을 끌어오지 않는다) 필요한
 * 속성만 직접 둔다.
 *
 * <p>offset 은 처리 트랜잭션이 커밋된 뒤에만 커밋한다(batch ack, auto commit 끔). 처리 실패는 건너뛰지 않고 같은 묶음을
 * 무한히 다시 시도한다. DefaultErrorHandler 의 기본값(9회 뒤 건너뜀)은 투영에 유실이 되기 때문이다.
 */
@Configuration(proxyBeanMethods = false)
@EnableKafka
@ConditionalOnProperty(name = "atlas.settlement.projection.enabled", havingValue = "true")
public class SettlementProjectionConsumerConfiguration {
    private static final long RETRY_INTERVAL_MILLIS = 1_000L;

    /**
     * ConsumerFactory를 bean으로 만들지 않고 이 factory 안에서만 쓴다. Boot의 Kafka 자동구성이 ConsumerFactory bean이 없을 때
     * 기본값을 만드는 구조라, 여기서 bean을 만들면 다른 소비자 구성(알림 consumer)과 얽힌다.
     */
    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> settlementProjectionListenerFactory(
            @Value("${atlas.settlement.projection.consumer.bootstrap-servers:localhost:9092}") String bootstrapServers,
            @Value("${atlas.settlement.projection.consumer.max-poll-records:500}") int maxPollRecords,
            @Value("${atlas.settlement.projection.consumer.max-poll-interval-ms:300000}") long maxPollIntervalMs) {
        if (maxPollRecords < 1 || maxPollIntervalMs < 1000) {
            throw new IllegalArgumentException("Invalid settlement projection consumer settings");
        }
        Map<String, Object> config = new HashMap<>();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, maxPollRecords);
        config.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, Math.toIntExact(maxPollIntervalMs));
        ConcurrentKafkaListenerContainerFactory<String, String> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(config));
        factory.setBatchListener(true);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.BATCH);
        factory.setCommonErrorHandler(new DefaultErrorHandler(new FixedBackOff(RETRY_INTERVAL_MILLIS,
                FixedBackOff.UNLIMITED_ATTEMPTS)));
        return factory;
    }
}
