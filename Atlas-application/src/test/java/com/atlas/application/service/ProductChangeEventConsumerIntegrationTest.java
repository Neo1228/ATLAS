package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.atlas.catalog.repository.PostgresProductSearchRepository;
import com.atlas.catalog.service.impl.ProductSearchServiceImpl;
import com.atlas.support.ReadModelTestDatabase;
import com.atlas.support.SharedPostgresContainer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Kafka에서 받은 이벤트가 중복·순서 역전·읽을 수 없는 레코드와 섞여도 read model이 가장 높은 version으로 수렴한다(ADR-0168).
 * 같은 key는 같은 파티션이라 broker가 순서를 지키지만 relay 재전송과 replica 병행 relay는 낮은 version을 뒤에 보낼 수 있다.
 */
@Testcontainers
class ProductChangeEventConsumerIntegrationTest {
    private static final String TOPIC = "atlas.catalog.product-changes";

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

    @Test
    void duplicatedReversedAndUnreadableEventsConvergeToTheHighestVersion() throws Exception {
        DataSource dataSource = ReadModelTestDatabase.migrated(POSTGRES, "classpath:db/catalog-search");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        // 재색인 경로(원본 DB)는 이 시험의 대상이 아니라 원본 저장소는 넘기지 않는다.
        ProductSearchServiceImpl search = new ProductSearchServiceImpl(
                new PostgresProductSearchRepository(dataSource), null);
        ProductChangeEventConsumer consumer = new ProductChangeEventConsumer(search, new SimpleMeterRegistry(), Clock.systemUTC(),
                KAFKA.getBootstrapServers(), TOPIC, "catalog-search-it", 500, 300_000L);
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        UUID c = UUID.randomUUID();
        UUID initial = UUID.randomUUID();
        UUID missingSeller = UUID.randomUUID();
        consumer.start();
        try {
            try (KafkaProducer<String, String> producer = producer()) {
                // 도착 순서: a v2, a v1(역전), a v2(중복), 깨진 JSON, b v1, a v3, b v1(중복)
                for (String[] event : List.of(
                        new String[] {a.toString(), json(a, 2, "ACTIVE", true)},
                        new String[] {a.toString(), json(a, 1, "INACTIVE", false)},
                        new String[] {a.toString(), json(a, 2, "ACTIVE", true)},
                        new String[] {a.toString(), "{not json"},
                        new String[] {b.toString(), json(b, 1, "ACTIVE", true)},
                        new String[] {c.toString(), jsonWithSchema(c, 1, 2, "ACTIVE", true)},
                        new String[] {missingSeller.toString(), jsonMissingSeller(missingSeller)},
                        new String[] {a.toString(), json(a, 3, "INACTIVE", true)},
                        new String[] {b.toString(), json(b, 1, "ACTIVE", true)},
                        new String[] {initial.toString(), json(initial, 0, "ACTIVE", true)})) {
                    producer.send(new ProducerRecord<>(TOPIC, event[0], event[1]));
                }
                producer.flush();
            }

            await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                assertThat(version(jdbc, a)).isEqualTo(3L);
                assertThat(version(jdbc, b)).isEqualTo(1L);
                assertThat(version(jdbc, initial)).as("생성 직후 @Version 0 이벤트도 반영").isEqualTo(0L);
                assertThat(version(jdbc, c)).isNull();
                assertThat(version(jdbc, missingSeller)).isNull();
            });
        } finally {
            consumer.stop();
        }
        assertThat(jdbc.queryForObject("SELECT status FROM product_search WHERE product_id = ?", String.class, a))
                .isEqualTo("INACTIVE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product_search", Integer.class)).isEqualTo(3);
    }

    private static Long version(JdbcTemplate jdbc, UUID id) {
        List<Long> rows = jdbc.queryForList("SELECT version FROM product_search WHERE product_id = ?", Long.class, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static String json(UUID id, long version, String status, boolean online) {
        return jsonWithSchema(id, version, 1, status, online);
    }

    private static String jsonMissingSeller(UUID id) {
        return """
                {"schemaVersion":1,"eventId":99,"productId":"%s","version":1,                "primaryCategoryId":"%s","name":"러닝화","description":"설명","status":"ACTIVE",                "onlineAvailable":true,"occurredAt":"2026-12-11T00:00:00Z"}""".formatted(id, UUID.randomUUID());
    }

    private static String jsonWithSchema(UUID id, long version, int schemaVersion, String status, boolean online) {
        return """
                {"schemaVersion":%d,"eventId":%d,"productId":"%s","version":%d,"sellerId":"%s","primaryCategoryId":"%s",\
                "name":"러닝화 %d","description":"설명","status":"%s","onlineAvailable":%s,\
                "occurredAt":"2026-12-11T00:00:00Z"}""".formatted(schemaVersion, version, id, version, UUID.randomUUID(),
                UUID.randomUUID(), version, status, online);
    }

    private static KafkaProducer<String, String> producer() {
        Properties config = new Properties();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        return new KafkaProducer<>(config);
    }
}
