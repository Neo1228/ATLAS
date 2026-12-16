package com.atlas.application.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Configuration;

/**
 * 이벤트 DLQ(ADR-0185) 운영 정책 설정.
 *
 * <p>{@code retention}은 브로커의 {@code <topic>.dlq} topic 보관 기간 계약이다. 애플리케이션은 DLQ record를 지우거나
 * 운영자 조회·replay에서 consumer offset을 커밋하지 않는다. 보관 기간이 지난 record는 브로커 topic 정책만이 정리한다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(EventDeadLetterConfiguration.EventDeadLetterProperties.class)
public class EventDeadLetterConfiguration {
    /** 조사·수정·replay 전에 원문이 사라지지 않도록 최소 하루는 보관한다. */
    public static final Duration MIN_RETENTION = Duration.ofDays(1);
    public static final int MAX_BATCH_SIZE_LIMIT = 1_000;

    /**
     * @param retention 브로커 topic 보관 정책. 기본 14일이며 애플리케이션 자동 삭제는 없다.
     * @param allowedTopics 운영자 API가 조회·replay할 수 있는 원본 topic 목록. DLQ topic은 {@code <topic>.dlq}다.
     */
    @ConfigurationProperties(prefix = "atlas.event-dlq")
    public record EventDeadLetterProperties(
            @DefaultValue("localhost:9092") String bootstrapServers,
            @DefaultValue("atlas.settlement.ledger-entries,atlas.catalog.product-changes,atlas.notification.events,atlas.audit.events") List<String> allowedTopics,
            @DefaultValue("P14D") Duration retention,
            @DefaultValue("20") int defaultBatchSize,
            @DefaultValue("100") int maxBatchSize) {
        public EventDeadLetterProperties {
            if (bootstrapServers == null || bootstrapServers.isBlank()) {
                throw new IllegalArgumentException("Event DLQ bootstrap servers are required");
            }
            if (allowedTopics == null || allowedTopics.isEmpty()) {
                throw new IllegalArgumentException("Event DLQ allowed topics are required");
            }
            allowedTopics = allowedTopics.stream().map(String::trim).toList();
            if (allowedTopics.stream().anyMatch(topic -> topic.isBlank() || topic.endsWith(".dlq"))) {
                throw new IllegalArgumentException("Event DLQ allowed topics must be original topics, not .dlq topics");
            }
            if (retention == null || retention.compareTo(MIN_RETENTION) < 0) {
                throw new IllegalArgumentException("Event DLQ retention must be at least one day");
            }
            if (defaultBatchSize < 1 || maxBatchSize < defaultBatchSize || maxBatchSize > MAX_BATCH_SIZE_LIMIT) {
                throw new IllegalArgumentException("Invalid event DLQ batch size settings");
            }
        }
    }
}
