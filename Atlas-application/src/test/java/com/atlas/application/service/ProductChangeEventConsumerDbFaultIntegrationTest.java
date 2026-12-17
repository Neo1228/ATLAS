package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.atlas.catalog.repository.PostgresProductSearchRepository;
import com.atlas.catalog.service.impl.ProductSearchServiceImpl;
import com.atlas.support.ReadModelTestDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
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
 * 장애 matrix(#1364) 중 DB 장애와 consumer group rebalance. 읽기 모델 PostgreSQL을 멈췄다 되살려도, 같은 group의
 * consumer 하나가 중간에 빠져도 이벤트가 유실이나 중복 반영 없이 가장 높은 version으로 수렴하는지 확인한다.
 * PostgreSQL을 pause하므로 다른 테스트와 공유하는 컨테이너를 쓰지 않고 이 클래스 전용 컨테이너를 쓴다.
 */
@Testcontainers
class ProductChangeEventConsumerDbFaultIntegrationTest {
    private static final String PAUSE_TOPIC = "atlas.catalog.product-changes.db-pause";
    private static final String REBALANCE_TOPIC = "atlas.catalog.product-changes.rebalance";
    private static final int REBALANCE_KEYS = 24;

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6");
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

    @Test
    void consumerConvergesAfterPostgresPauseWithoutLosingEvents() throws Exception {
        createTopic(PAUSE_TOPIC, 1);
        DataSource dataSource = ReadModelTestDatabase.migrated(POSTGRES, "classpath:db/catalog-search");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        ProductChangeEventConsumer consumer = consumer(dataSource, meters, PAUSE_TOPIC, "catalog-search-db-pause");
        UUID before = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        consumer.start();
        try (KafkaProducer<String, String> producer = producer()) {
            send(producer, PAUSE_TOPIC, before, 1);
            await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> assertThat(version(jdbc, before)).isEqualTo(1L));
            double appliedBefore = meters.counter("catalog.search.index.applied").count();

            // DB가 멈춘 동안에는 접속이 응답하지 않으므로 DB를 조회하지 않고 반영 counter로 미반영을 확인한다.
            POSTGRES.getDockerClient().pauseContainerCmd(POSTGRES.getContainerId()).exec();
            try {
                send(producer, PAUSE_TOPIC, first, 1);
                send(producer, PAUSE_TOPIC, first, 2);
                send(producer, PAUSE_TOPIC, second, 1);
                send(producer, PAUSE_TOPIC, before, 2);
                producer.flush();
                Thread.sleep(2_000);
                assertThat(meters.counter("catalog.search.index.applied").count())
                        .as("DB pause 동안 미반영").isEqualTo(appliedBefore);
            } finally {
                POSTGRES.getDockerClient().unpauseContainerCmd(POSTGRES.getContainerId()).exec();
            }
            await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                assertThat(version(jdbc, first)).isEqualTo(2L);
                assertThat(version(jdbc, second)).isEqualTo(1L);
                assertThat(version(jdbc, before)).isEqualTo(2L);
            });
        } finally {
            consumer.stop();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product_search", Integer.class)).isEqualTo(3);
    }

    @Test
    void sameGroupConsumersConvergeWhenOneStopsMidStream() throws Exception {
        createTopic(REBALANCE_TOPIC, 4);
        DataSource dataSource = ReadModelTestDatabase.migrated(POSTGRES, "classpath:db/catalog-search");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        SimpleMeterRegistry firstMeters = new SimpleMeterRegistry();
        SimpleMeterRegistry secondMeters = new SimpleMeterRegistry();
        ProductChangeEventConsumer first = consumer(dataSource, firstMeters, REBALANCE_TOPIC, "catalog-search-rebalance");
        ProductChangeEventConsumer second = consumer(dataSource, secondMeters, REBALANCE_TOPIC, "catalog-search-rebalance");
        List<UUID> keys = new ArrayList<>();
        for (int i = 0; i < REBALANCE_KEYS; i++) keys.add(UUID.randomUUID());
        first.start();
        second.start();
        try (KafkaProducer<String, String> producer = producer()) {
            // 두 consumer가 모두 partition을 받은 뒤에 흘려 보낸다.
            await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                assertThat(firstMeters.counter("catalog.search.index.rebalance.assigned").count()).isPositive();
                assertThat(secondMeters.counter("catalog.search.index.rebalance.assigned").count()).isPositive();
            });
            for (UUID key : keys) {
                send(producer, REBALANCE_TOPIC, key, 1);
                send(producer, REBALANCE_TOPIC, key, 2);
            }
            producer.flush();
            second.stop();
            for (UUID key : keys) send(producer, REBALANCE_TOPIC, key, 3);
            producer.flush();
            await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                assertThat(jdbc.queryForObject(
                        "SELECT count(*) FROM product_search WHERE version = 3", Integer.class))
                        .isEqualTo(REBALANCE_KEYS);
            });
        } finally {
            second.stop();
            first.stop();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product_search", Integer.class)).isEqualTo(REBALANCE_KEYS);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT product_id) FROM product_search", Integer.class))
                .isEqualTo(REBALANCE_KEYS);
    }

    private static ProductChangeEventConsumer consumer(DataSource dataSource, SimpleMeterRegistry meters,
            String topic, String groupId) {
        ProductSearchServiceImpl search = new ProductSearchServiceImpl(
                new PostgresProductSearchRepository(dataSource), null);
        return new ProductChangeEventConsumer(search, meters, Clock.systemUTC(), KAFKA.getBootstrapServers(),
                topic, groupId, 500, 300_000L);
    }

    private static void createTopic(String topic, int partitions) throws Exception {
        Properties config = new Properties();
        config.put("bootstrap.servers", KAFKA.getBootstrapServers());
        try (AdminClient admin = AdminClient.create(config)) {
            admin.createTopics(List.of(new NewTopic(topic, partitions, (short) 1))).all().get(30, TimeUnit.SECONDS);
        }
    }

    private static void send(KafkaProducer<String, String> producer, String topic, UUID id, long version) {
        producer.send(new ProducerRecord<>(topic, id.toString(), json(id, version)));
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
