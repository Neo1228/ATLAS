package com.atlas.application.config;

import com.atlas.application.exception.EventInFlightException;
import java.nio.charset.StandardCharsets;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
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
import org.springframework.kafka.listener.ConsumerAwareRecordRecoverer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.backoff.BackOff;
import org.springframework.util.backoff.ExponentialBackOff;
import org.springframework.util.backoff.FixedBackOff;

/**
 * 알림·감사 이벤트의 Kafka producer(relay), consumer group, DLQ 조립(ADR-0169, EXP-191).
 *
 * <p>relay({@code atlas.notification.relay.enabled}) 또는 consumer({@code atlas.notification.consumer.enabled})를 켠 경우에만
 * 만들어지고, Boot의 Kafka 자동구성에 기대지 않는다. 둘 다 기본 꺼짐이다. 켜는 JVM의 역할은 compose가 정한다:
 * 앱 JVM은 relay, 별도 consumer JVM은 consumer.
 *
 * <p>consumer는 수동 commit(처리를 끝낸 뒤 {@code ack})이고 자동 commit은 끈다. 처리 실패는 같은 record를 backoff로
 * 다시 시도하고, 횟수를 넘기거나 재시도해도 소용없는 실패({@link IllegalArgumentException})는 {@code <topic>.dlq}로 보낸 뒤
 * 다음 record로 넘어가 poison message가 partition을 막지 않는다. 다른 소비자가 처리 중인 이벤트(inbox 임대,
 * {@link EventInFlightException})는 2초 간격으로 기다리기만 하고 횟수 제한 없이 DLQ로 보내지 않는다.
 */
@EnableKafka
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("${atlas.notification.relay.enabled:false} or ${atlas.notification.consumer.enabled:false}")
public class NotificationEventConfiguration {
    private static final long IN_FLIGHT_RETRY_INTERVAL_MILLIS = 2_000L;

    @Bean
    public DefaultKafkaProducerFactory<String, String> notificationEventProducerFactory(
            @Value("${atlas.notification.bootstrap-servers:localhost:9092}") String bootstrapServers,
            @Value("${atlas.notification.relay.send-timeout:PT10S}") Duration sendTimeout) {
        if (bootstrapServers.isBlank()) throw new IllegalArgumentException("Invalid notification bootstrap servers");
        if (sendTimeout.compareTo(Duration.ofSeconds(1)) < 0 || sendTimeout.compareTo(Duration.ofMinutes(5)) > 0) {
            throw new IllegalArgumentException("Invalid notification send timeout");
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
        // 묶음은 relay가 flush로 바로 내보내므로 linger는 DLQ 한 건 전송에만 영향을 준다.
        config.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        return new DefaultKafkaProducerFactory<>(config);
    }

    @Bean
    public KafkaTemplate<String, String> notificationEventKafkaTemplate(
            DefaultKafkaProducerFactory<String, String> notificationEventProducerFactory) {
        KafkaTemplate<String, String> template = new KafkaTemplate<>(notificationEventProducerFactory);
        // 기본 listener는 실패한 레코드의 payload를 ERROR로 남긴다. 실패는 publisher 예외와 relay의 counter·throttle된
        // WARN으로 드러난다(ReservationEventConfiguration과 같은 이유).
        template.setProducerListener(new ProducerListener<>() {
        });
        return template;
    }

    /** relay thread. 알림 outbox 전송 대기와 감사 cursor 전송이 서로, 그리고 다른 worker를 막지 않게 둘을 분리한다. */
    @Bean(name = "notificationEventTaskScheduler")
    @ConditionalOnProperty(name = "atlas.notification.relay.enabled", havingValue = "true")
    public ThreadPoolTaskScheduler notificationEventTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("atlas-notification-event-relay-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(10);
        return scheduler;
    }

    @Bean
    @ConditionalOnProperty(name = "atlas.notification.consumer.enabled", havingValue = "true")
    public ConcurrentKafkaListenerContainerFactory<String, String> notificationEventListenerFactory(
            KafkaTemplate<String, String> notificationEventKafkaTemplate,
            @Value("${atlas.notification.bootstrap-servers:localhost:9092}") String bootstrapServers,
            @Value("${atlas.notification.consumer.concurrency:1}") int concurrency,
            @Value("${atlas.notification.consumer.session-timeout:PT10S}") Duration sessionTimeout,
            @Value("${atlas.notification.consumer.heartbeat-interval:PT3S}") Duration heartbeatInterval,
            @Value("${atlas.notification.consumer.max-poll-records:20}") int maxPollRecords,
            @Value("${atlas.notification.consumer.max-attempts:3}") int maxAttempts,
            @Value("${atlas.notification.consumer.initial-backoff:PT1S}") Duration initialBackoff,
            @Value("${atlas.notification.consumer.max-backoff:PT10S}") Duration maxBackoff,
            @Value("${atlas.notification.consumer.inbox-lease:PT2M}") Duration inboxLease,
            @Value("${atlas.notification.consumer.max-poll-interval:PT5M}") Duration maxPollInterval,
            MeterRegistry meters) {
        if (concurrency < 1 || concurrency > 12 || maxAttempts < 1 || maxPollRecords < 1
                || heartbeatInterval.compareTo(sessionTimeout.dividedBy(3)) > 0
                || maxBackoff.compareTo(initialBackoff) < 0
                || inboxLease == null || inboxLease.compareTo(Duration.ofMinutes(1)) < 0
                || maxPollInterval == null || maxPollInterval.compareTo(Duration.ofSeconds(1)) < 0) {
            throw new IllegalArgumentException("Invalid notification consumer settings");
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

        // 재시도해도 같은 결과인 실패는 바로 DLQ로 보낸다. DLQ partition은 producer가 key로 정한다.
        DeadLetterPublishingRecoverer deadLetter = new DeadLetterPublishingRecoverer(notificationEventKafkaTemplate,
                NotificationEventConfiguration::deadLetterDestination);
        deadLetter.setHeadersFunction(NotificationEventConfiguration::dlqHeaders);
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(deadLetterRecoverer(deadLetter, meters),
                new FixedBackOff(0, 0));
        errorHandler.setBackOffFunction((record, failure) ->
                backOffFor(failure, maxAttempts, initialBackoff, maxBackoff));
        errorHandler.addNotRetryableExceptions(IllegalArgumentException.class);
        errorHandler.setCommitRecovered(true);

        ConcurrentKafkaListenerContainerFactory<String, String> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(new DefaultKafkaConsumerFactory<>(config));
        factory.setConcurrency(concurrency);
        factory.setCommonErrorHandler(errorHandler);
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.MANUAL_IMMEDIATE);
        return factory;
    }

    static TopicPartition deadLetterDestination(ConsumerRecord<?, ?> record, Exception failure) {
        // operator replay가 원본 partition을 복원할 수 있게 partition을 보존한다.
        return new TopicPartition(record.topic() + ".dlq", record.partition());
    }

    static Headers dlqHeaders(ConsumerRecord<?, ?> record, Exception failure) {
        Headers headers = new RecordHeaders();
        putHeader(headers, "dlq-original-topic", record.topic());
        putHeader(headers, "dlq-original-partition", Integer.toString(record.partition()));
        putHeader(headers, "dlq-original-offset", Long.toString(record.offset()));
        putHeader(headers, "dlq-error-type", failure.getClass().getSimpleName());
        putHeader(headers, "dlq-error-message", failure.getMessage() == null ? "" : failure.getMessage());
        return headers;
    }

    private static void putHeader(Headers headers, String name, String value) {
        headers.add(name, value.getBytes(StandardCharsets.UTF_8));
    }

    static BackOff backOffFor(Exception failure, int maxAttempts, Duration initialBackoff, Duration maxBackoff) {
        if (inFlight(failure)) {
            // 다른 소비자의 inbox 임대가 끝나기를 2초 간격으로 기다린다. 임대는 결국 만료되므로 DLQ로 보내지 않는다.
            return new FixedBackOff(IN_FLIGHT_RETRY_INTERVAL_MILLIS, FixedBackOff.UNLIMITED_ATTEMPTS);
        }
        return retryBackOff(maxAttempts, initialBackoff, maxBackoff);
    }

    private static boolean inFlight(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof EventInFlightException) return true;
            if (cause.getCause() == cause) break;
        }
        return false;
    }

    static ConsumerAwareRecordRecoverer deadLetterRecoverer(DeadLetterPublishingRecoverer delegate,
            MeterRegistry meters) {
        Counter deadLettered = Counter.builder("atlas.notification.consumer.dead_lettered")
                .description("읽을 수 없거나 재시도 한도를 넘어 DLQ로 보낸 알림·감사 이벤트")
                .register(meters);
        return (record, consumer, failure) -> {
            delegate.accept(record, consumer, failure);
            deadLettered.increment();
        };
    }

    private static BackOff retryBackOff(int maxAttempts, Duration initialBackoff, Duration maxBackoff) {
        // maxAttempts는 처음 시도를 포함한다. 재시도 횟수는 그보다 하나 적다.
        ExponentialBackOff backOff = new ExponentialBackOff(initialBackoff.toMillis(), 2.0);
        backOff.setMaxInterval(maxBackoff.toMillis());
        backOff.setMaxAttempts(Math.max(0, maxAttempts - 1));
        return backOff;
    }
}
