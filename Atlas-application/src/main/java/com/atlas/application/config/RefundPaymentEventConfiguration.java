package com.atlas.application.config;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.backoff.FixedBackOff;

/** 환불 provider 실행 event의 Kafka producer, relay scheduler, consumer와 DLQ 조립. */
@EnableKafka
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("${atlas.refund.outbox.relay.enabled:false} or ${atlas.refund.outbox.consumer.enabled:false}")
public class RefundPaymentEventConfiguration {
    @Bean
    public DefaultKafkaProducerFactory<String, String> refundPaymentEventProducerFactory(
            @Value("${atlas.refund.outbox.bootstrap-servers:localhost:9092}") String bootstrapServers,
            @Value("${atlas.refund.outbox.relay.send-timeout:PT10S}") Duration sendTimeout) {
        if (bootstrapServers.isBlank()) throw new IllegalArgumentException("Invalid refund event bootstrap servers");
        if (sendTimeout.compareTo(Duration.ofSeconds(1)) < 0 || sendTimeout.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("Invalid refund event send timeout");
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
        config.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        return new DefaultKafkaProducerFactory<>(config);
    }

    @Bean
    public KafkaTemplate<String, String> refundPaymentEventKafkaTemplate(
            @Qualifier("refundPaymentEventProducerFactory")
            DefaultKafkaProducerFactory<String, String> refundPaymentEventProducerFactory) {
        KafkaTemplate<String, String> template = new KafkaTemplate<>(refundPaymentEventProducerFactory);
        template.setProducerListener(new ProducerListener<>() { });
        return template;
    }

    @Bean(name = "refundPaymentEventTaskScheduler")
    @ConditionalOnProperty(name = "atlas.refund.outbox.relay.enabled", havingValue = "true")
    public ThreadPoolTaskScheduler refundPaymentEventTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("atlas-refund-event-relay-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        return scheduler;
    }

    @Bean
    @ConditionalOnProperty(name = "atlas.refund.outbox.consumer.enabled", havingValue = "true")
    public ConcurrentKafkaListenerContainerFactory<String, String> refundPaymentEventListenerFactory(
            @Qualifier("refundPaymentEventKafkaTemplate") KafkaTemplate<String, String> refundPaymentEventKafkaTemplate,
            @Value("${atlas.refund.outbox.bootstrap-servers:localhost:9092}") String bootstrapServers,
            @Value("${atlas.refund.outbox.consumer.concurrency:1}") int concurrency,
            @Value("${atlas.refund.outbox.consumer.session-timeout:PT10S}") Duration sessionTimeout,
            @Value("${atlas.refund.outbox.consumer.heartbeat-interval:PT3S}") Duration heartbeatInterval,
            @Value("${atlas.refund.outbox.consumer.max-poll-records:10}") int maxPollRecords,
            @Value("${atlas.refund.outbox.consumer.max-attempts:3}") int maxAttempts,
            @Value("${atlas.refund.outbox.consumer.initial-backoff:PT1S}") Duration initialBackoff,
            @Value("${atlas.refund.outbox.consumer.max-backoff:PT10S}") Duration maxBackoff,
            @Value("${atlas.refund.outbox.consumer.max-poll-interval:PT5M}") Duration maxPollInterval,
            MeterRegistry meters) {
        if (concurrency < 1 || concurrency > 12 || maxAttempts < 1 || maxPollRecords < 1
                || heartbeatInterval.compareTo(sessionTimeout.dividedBy(3)) > 0
                || maxBackoff.compareTo(initialBackoff) < 0
                || maxPollInterval.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("Invalid refund event consumer settings");
        }
        Map<String, Object> config = new HashMap<>();
        config.put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        config.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        config.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, Math.toIntExact(sessionTimeout.toMillis()));
        config.put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, Math.toIntExact(heartbeatInterval.toMillis()));
        config.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, Math.toIntExact(maxPollInterval.toMillis()));
        config.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, maxPollRecords);
        config.put(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG, CooperativeStickyAssignor.class.getName());

        DeadLetterPublishingRecoverer deadLetter = new DeadLetterPublishingRecoverer(refundPaymentEventKafkaTemplate,
                NotificationEventConfiguration::deadLetterDestination);
        deadLetter.setHeadersFunction(NotificationEventConfiguration::dlqHeaders);
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(
                NotificationEventConfiguration.deadLetterRecoverer(deadLetter, meters), new FixedBackOff(0, 0));
        errorHandler.setBackOffFunction((record, failure) -> NotificationEventConfiguration.backOffFor(
                failure, maxAttempts, initialBackoff, maxBackoff));
        errorHandler.addNotRetryableExceptions(IllegalArgumentException.class);
        errorHandler.setCommitRecovered(true);

        ConcurrentKafkaListenerContainerFactory<String, String> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(config));
        factory.setConcurrency(concurrency);
        factory.setCommonErrorHandler(errorHandler);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        return factory;
    }
}
