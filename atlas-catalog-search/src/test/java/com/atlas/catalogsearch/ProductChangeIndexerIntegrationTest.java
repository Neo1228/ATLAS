package com.atlas.catalogsearch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Kafka에서 받은 이벤트가 중복·순서 역전·읽을 수 없는 레코드와 섞여도 read model이 가장 높은 version으로 수렴한다(ADR-0168).
 * 같은 key는 같은 파티션이라 broker가 순서를 지키지만 relay 재전송과 replica 병행 relay는 낮은 version을 뒤에 보낼 수 있다.
 */
@Testcontainers
@SpringBootTest
class ProductChangeIndexerIntegrationTest {
    private static final String TOPIC = "atlas.catalog.product-changes";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6");
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("atlas.catalog-search.indexer.enabled", () -> "true");
        properties.add("atlas.catalog-search.indexer.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @Autowired JdbcTemplate jdbc;

    @Test
    void duplicatedReversedAndUnreadableEventsConvergeToTheHighestVersion() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        try (KafkaProducer<String, String> producer = producer()) {
            // 도착 순서: a v2, a v1(역전), a v2(중복), 깨진 JSON, b v1, a v3, b v1(중복)
            for (String[] event : List.of(
                    new String[] {a.toString(), json(a, 2, "ACTIVE", true)},
                    new String[] {a.toString(), json(a, 1, "INACTIVE", false)},
                    new String[] {a.toString(), json(a, 2, "ACTIVE", true)},
                    new String[] {a.toString(), "{not json"},
                    new String[] {b.toString(), json(b, 1, "ACTIVE", true)},
                    new String[] {a.toString(), json(a, 3, "INACTIVE", true)},
                    new String[] {b.toString(), json(b, 1, "ACTIVE", true)})) {
                producer.send(new ProducerRecord<>(TOPIC, event[0], event[1]));
            }
            producer.flush();
        }

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            assertThat(version(a)).isEqualTo(3L);
            assertThat(version(b)).isEqualTo(1L);
        });
        assertThat(jdbc.queryForObject("SELECT status FROM product_search WHERE product_id = ?", String.class, a))
                .isEqualTo("INACTIVE");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product_search", Integer.class)).isEqualTo(2);
    }

    private Long version(UUID id) {
        List<Long> rows = jdbc.queryForList("SELECT version FROM product_search WHERE product_id = ?", Long.class, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static String json(UUID id, long version, String status, boolean online) {
        return """
                {"schemaVersion":1,"eventId":%d,"productId":"%s","version":%d,"sellerId":"%s","primaryCategoryId":"%s",\
                "name":"러닝화 %d","description":"설명","status":"%s","onlineAvailable":%s,\
                "occurredAt":"2026-12-11T00:00:00Z"}""".formatted(version, id, version, UUID.randomUUID(),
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
