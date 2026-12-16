package com.atlas.settlement;

import static com.atlas.settlement.ProjectionFixtures.SELLER_A;
import static com.atlas.settlement.ProjectionFixtures.SELLER_B;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.atlas.application.config.SettlementProjectionConsumerConfiguration;
import com.atlas.application.service.SettlementEntryEventConsumer;
import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import com.atlas.settlement.dto.response.SettlementProjectionResponse;
import com.atlas.settlement.repository.SettlementProjectionRepository;
import com.atlas.settlement.service.SettlementProjectionService;
import com.atlas.settlement.service.impl.SettlementProjectionServiceImpl;
import com.atlas.support.ReadModelTestDatabase;
import com.atlas.support.SharedPostgresContainer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Kafka 를 거친 실제 소비 경로: 중복 전달, 순서 역전 전달 뒤에도 투영 잔액이 한 번 적용한 값과 같고, 원본의 대사 값이 같은
 * partition 에서 항목 뒤에 도착하면 일치로 판정된다. 앱 전체 context 없이 consumer 설정, consumer, 서비스, 투영 저장소만 조립한다.
 */
@Testcontainers
class SettlementProjectionKafkaIntegrationTest {
    static final String TOPIC = "atlas.settlement.ledger-entries.it";

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

    @Test
    void duplicatedAndReversedDeliveryThroughKafkaEndsAtTheOnceAppliedBalance() throws Exception {
        try (AdminClient admin = AdminClient.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 6, (short) 1))).all().get();
        }
        DataSource dataSource = ReadModelTestDatabase.migrated(POSTGRES, "classpath:db/settlement-projection");
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("projection-it", Map.of(
                    "atlas.settlement.projection.enabled", "true",
                    "atlas.settlement.projection.consumer.bootstrap-servers", KAFKA.getBootstrapServers(),
                    "atlas.settlement.projection.consumer.topic", TOPIC,
                    "atlas.settlement.projection.consumer.group-id", "projection-it",
                    "atlas.settlement.projection.consumer.concurrency", "3")));
            context.registerBean(SettlementProjectionRepository.class, () -> new SettlementProjectionRepository(dataSource));
            context.registerBean(SettlementProjectionServiceImpl.class);
            context.registerBean(Clock.class, Clock::systemUTC);
            context.registerBean(MeterRegistry.class, SimpleMeterRegistry::new);
            context.register(SettlementProjectionConsumerConfiguration.class, SettlementEntryEventConsumer.class);
            context.refresh();
            SettlementProjectionService projection = context.getBean(SettlementProjectionService.class);

            List<SettlementEntryEventResponse.Entry> entries = ProjectionFixtures.captureEntries(10);
            List<SettlementEntryEventResponse.Entry> shuffled = new ArrayList<>(entries);
            Collections.reverse(shuffled);
            List<SettlementEntryEventResponse.Entry> delivery = new ArrayList<>(shuffled);
            delivery.addAll(entries.subList(0, 12));
            delivery.addAll(entries);

            try (KafkaProducer<String, String> producer = new KafkaProducer<>(Map.of(
                    ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                    ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                    ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class))) {
                for (SettlementEntryEventResponse.Entry entry : delivery) {
                    producer.send(new ProducerRecord<>(TOPIC, entry.sellerId().toString(), json(entry)));
                }
                producer.flush();
            }

            Map<UUID, Long> expectedPayable = new HashMap<>();
            for (SettlementEntryEventResponse.Entry entry : entries) {
                if (entry.accountCode().equals("SELLER_PAYABLE")) {
                    expectedPayable.merge(entry.sellerId(), entry.amountWon(), Long::sum);
                }
            }
            await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
                SettlementProjectionResponse.Balance a = projection.balance(SELLER_A);
                SettlementProjectionResponse.Balance b = projection.balance(SELLER_B);
                assertThat(a.payableWon()).isEqualTo(expectedPayable.get(SELLER_A));
                assertThat(b.payableWon()).isEqualTo(expectedPayable.get(SELLER_B));
            });
        }
        Long rows = jdbc.queryForObject("SELECT count(*) FROM settlement_projection_entry", Long.class);
        assertThat(rows).as("중복 전달 뒤에도 항목은 한 번씩").isEqualTo(10L * 4);
    }

    private static String json(SettlementEntryEventResponse.Entry e) {
        return """
                {"schemaVersion":1,"kind":"ENTRY","eventId":"%s","ledgerEntryId":"%s","sellerId":"%s","journalId":"%s",
                 "accountCode":"%s","entrySide":"%s","amountWon":%d,"recordedAt":"%s","txId":%d,"eventSeq":%d,
                 "occurredAt":"%s"}""".formatted(e.ledgerEntryId(), e.ledgerEntryId(), e.sellerId(), e.journalId(), e.accountCode(),
                e.entrySide(), e.amountWon(), e.recordedAt(), e.txId(), e.eventSeq(), e.occurredAt());
    }
}
