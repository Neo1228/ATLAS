package com.atlas.settlementprojection;

import static com.atlas.settlementprojection.ProjectionFixtures.SELLER_A;
import static com.atlas.settlementprojection.ProjectionFixtures.SELLER_B;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.atlas.settlementprojection.dto.response.SellerBalanceResponse;
import com.atlas.settlementprojection.model.LedgerEventMessage;
import com.atlas.settlementprojection.service.SettlementProjectionService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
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
 * Kafka 를 거친 실제 소비 경로: 중복 전달, 순서 역전 전달 뒤에도 투영 잔액이 한 번 적용한 값과 같고, 원본의 대사 값이 같은
 * partition 에서 항목 뒤에 도착하면 일치로 판정된다.
 */
@Testcontainers
@SpringBootTest(properties = {
        "atlas.settlement-projection.service-token=0123456789abcdef0123456789abcdef",
        "atlas.settlement-projection.consumer.topic=" + SettlementProjectionKafkaIntegrationTest.TOPIC,
        "atlas.settlement-projection.consumer.group-id=projection-it",
        "atlas.settlement-projection.consumer.concurrency=3",
        "spring.flyway.enabled=true"})
class SettlementProjectionKafkaIntegrationTest {
    static final String TOPIC = "atlas.settlement.ledger-entries.it";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6");
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("atlas.settlement-projection.consumer.bootstrap-servers", KAFKA::getBootstrapServers);
        try (AdminClient admin = AdminClient.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 6, (short) 1))).all().get();
        }
    }

    @Autowired
    SettlementProjectionService projection;
    @Autowired
    JdbcTemplate jdbc;

    @Test
    void duplicatedAndReversedDeliveryThroughKafkaEndsAtTheOnceAppliedBalance() {
        List<LedgerEventMessage.Entry> entries = ProjectionFixtures.captureEntries(10);
        List<LedgerEventMessage.Entry> shuffled = new ArrayList<>(entries);
        Collections.reverse(shuffled);
        List<LedgerEventMessage.Entry> delivery = new ArrayList<>(shuffled);
        delivery.addAll(entries.subList(0, 12));
        delivery.addAll(entries);

        try (KafkaProducer<String, String> producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class))) {
            for (LedgerEventMessage.Entry entry : delivery) {
                producer.send(new ProducerRecord<>(TOPIC, entry.sellerId().toString(), json(entry)));
            }
            producer.flush();
        }

        Map<UUID, Long> expectedPayable = new HashMap<>();
        for (LedgerEventMessage.Entry entry : entries) {
            if (entry.accountCode().equals("SELLER_PAYABLE")) expectedPayable.merge(entry.sellerId(), entry.amountWon(), Long::sum);
        }
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            SellerBalanceResponse a = projection.balance(SELLER_A);
            SellerBalanceResponse b = projection.balance(SELLER_B);
            assertThat(a.payableWon()).isEqualTo(expectedPayable.get(SELLER_A));
            assertThat(b.payableWon()).isEqualTo(expectedPayable.get(SELLER_B));
        });
        Long rows = jdbc.queryForObject("SELECT count(*) FROM settlement_projection_entry", Long.class);
        assertThat(rows).as("중복 전달 뒤에도 항목은 한 번씩").isEqualTo(entries.size());
    }

    private static String json(LedgerEventMessage.Entry e) {
        return """
                {"schemaVersion":1,"kind":"ENTRY","ledgerEntryId":"%s","sellerId":"%s","journalId":"%s",
                 "accountCode":"%s","entrySide":"%s","amountWon":%d,"recordedAt":"%s","txId":%d,"eventSeq":%d,
                 "occurredAt":"%s"}""".formatted(e.ledgerEntryId(), e.sellerId(), UUID.randomUUID(), e.accountCode(),
                e.entrySide(), e.amountWon(), e.recordedAt(), e.txId(), e.eventSeq(), e.occurredAt());
    }
}
