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
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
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
 * 장애 matrix(#1364) 중 broker pause와 consumer 중지·재시작. 장애 동안 쌓인 이벤트를 복구 뒤 유실과 중복 반영 없이
 * 가장 높은 version으로 따라잡는지 실제 Kafka와 PostgreSQL에서 확인한다.
 */
@Testcontainers
class ProductChangeEventConsumerFaultIntegrationTest {
    private static final String TOPIC = "atlas.catalog.product-changes.fault";

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

    @Test
    void consumerCatchesUpAfterBrokerPauseAndConsumerRestart() throws Exception {
        DataSource dataSource = ReadModelTestDatabase.migrated(POSTGRES, "classpath:db/catalog-search");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        ProductSearchServiceImpl search = new ProductSearchServiceImpl(
                new PostgresProductSearchRepository(dataSource), null);
        ProductChangeEventConsumer consumer = new ProductChangeEventConsumer(search, new SimpleMeterRegistry(),
                Clock.systemUTC(), KAFKA.getBootstrapServers(), TOPIC, "catalog-search-fault", 500, 300_000L);
        UUID before = UUID.randomUUID();
        UUID duringPause = UUID.randomUUID();
        UUID whileStopped = UUID.randomUUID();
        consumer.start();
        try (KafkaProducer<String, String> producer = producer()) {
            send(producer, before, 1);
            await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(version(jdbc, before)).isEqualTo(1L));

            // broker pause: 전송 요청은 broker 복구 뒤 완료된다. 복구 뒤 consumer가 같은 group으로 이어서 받는다.
            KAFKA.getDockerClient().pauseContainerCmd(KAFKA.getContainerId()).exec();
            var pending = producer.send(new ProducerRecord<>(TOPIC, duringPause.toString(), json(duringPause, 1)));
            Thread.sleep(3_000);
            assertThat(version(jdbc, duringPause)).as("broker pause 동안 미반영").isNull();
            KAFKA.getDockerClient().unpauseContainerCmd(KAFKA.getContainerId()).exec();
            pending.get(60, TimeUnit.SECONDS);
            await().atMost(Duration.ofSeconds(90)).untilAsserted(
                    () -> assertThat(version(jdbc, duringPause)).isEqualTo(1L));

            // consumer 중지 동안 쌓인 이벤트는 재시작 뒤 lag이 0으로 줄며 반영된다.
            consumer.stop();
            send(producer, whileStopped, 1);
            send(producer, whileStopped, 2);
            send(producer, before, 2);
            producer.flush();
            assertThat(version(jdbc, whileStopped)).isNull();
            consumer.start();
            await().atMost(Duration.ofSeconds(90)).untilAsserted(() -> {
                assertThat(version(jdbc, whileStopped)).isEqualTo(2L);
                assertThat(version(jdbc, before)).isEqualTo(2L);
            });
        } finally {
            consumer.stop();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product_search", Integer.class)).isEqualTo(3);
    }

    private static void send(KafkaProducer<String, String> producer, UUID id, long version) {
        producer.send(new ProducerRecord<>(TOPIC, id.toString(), json(id, version)));
    }

    private static Long version(JdbcTemplate jdbc, UUID id) {
        var rows = jdbc.queryForList("SELECT version FROM product_search WHERE product_id = ?", Long.class, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static String json(UUID id, long version) {
        return """
                {"schemaVersion":1,"eventId":%d,"productId":"%s","version":%d,"sellerId":"%s","primaryCategoryId":"%s",\
                "name":"러닝화 %d","description":"설명","status":"ACTIVE","onlineAvailable":true,\
                "occurredAt":"2026-12-17T00:00:00Z"}""".formatted(version, id, version, UUID.randomUUID(),
                UUID.randomUUID(), version);
    }

    private static KafkaProducer<String, String> producer() {
        Properties config = new Properties();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        config.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        return new KafkaProducer<>(config);
    }
}
