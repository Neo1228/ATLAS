package com.atlas.settlementprojection.config;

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
import org.springframework.kafka.core.ConsumerFactory;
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
@ConditionalOnProperty(name = "atlas.settlement-projection.consumer.enabled", havingValue = "true", matchIfMissing = true)
public class SettlementProjectionKafkaConfiguration {
    private static final long RETRY_INTERVAL_MILLIS = 1_000L;

    @Bean
    public ConsumerFactory<String, String> settlementProjectionConsumerFactory(
            @Value("${atlas.settlement-projection.consumer.bootstrap-servers}") String bootstrapServers,
            @Value("${atlas.settlement-projection.consumer.max-poll-records}") int maxPollRecords) {
        Map<String, Object> config = new HashMap<>();
        config.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, maxPollRecords);
        return new DefaultKafkaConsumerFactory<>(config);
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> kafkaListenerContainerFactory(
            ConsumerFactory<String, String> settlementProjectionConsumerFactory) {
        ConcurrentKafkaListenerContainerFactory<String, String> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(settlementProjectionConsumerFactory);
        factory.setBatchListener(true);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.BATCH);
        factory.setCommonErrorHandler(new DefaultErrorHandler(new FixedBackOff(RETRY_INTERVAL_MILLIS,
                FixedBackOff.UNLIMITED_ATTEMPTS)));
        return factory;
    }
}
