package com.atlas.settlement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlas.application.config.SettlementEntryEventConfiguration;
import com.atlas.application.provider.event.EventBrokerPublishers;
import com.atlas.settlement.dto.response.SettlementEntryEventResponse;
import com.atlas.settlement.repository.SettlementEntryEventRepository;
import com.atlas.settlement.service.SettlementEntryEventPublisher;
import com.atlas.settlement.service.SettlementEntryEventService;
import com.atlas.settlement.service.impl.SettlementEntryEventServiceImpl;
import com.atlas.support.SharedPostgresContainer;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 원장 항목 이벤트 outbox(V41)와 relay(ADR-0167)의 불변식: 트리거를 켜기 전에는 이벤트가 없고, 켠 뒤에는 판매자 항목마다
 * 정확히 하나, 열린 트랜잭션이 horizon 을 잡고 있으면 그 뒤에 커밋된 항목도 나가지 않고, 전송이 실패하면 cursor 가
 * 남아 재시도가 모두 다시 전달하며, 대사 값은 원장과 같고 같은 key 의 항목 뒤에 나간다.
 */
@Testcontainers
class SettlementEntryEventIntegrationTest {
    private static final String TOPIC = "atlas.settlement.ledger-entries.test";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

    @Test
    void triggerIsOffAfterMigrationAndOnceEnabledWritesOneEventPerSellerEntry() {
        Ledger ledger = new Ledger();
        UUID seller = UUID.randomUUID();
        ledger.insertCapture(seller, 10_000, 300, 500);
        assertThat(ledger.count("settlement_entry_event")).as("켜기 전에는 이벤트 0건, 쓰기 경로 비용 0").isZero();

        ledger.enableTrigger();
        ledger.insertCapture(seller, 20_000, 600, 1_000);

        assertThat(ledger.count("settlement_entry_event")).as("판매자 귀속 항목 3건(플랫폼 계정 항목 제외)").isEqualTo(3);
        assertThat(ledger.jdbc.queryForObject("""
                SELECT count(*) FROM settlement_entry_event e JOIN settlement_entry n ON n.entry_id = e.ledger_entry_id
                WHERE n.seller_id = e.seller_id AND n.seller_id IS NOT NULL""", Long.class)).isEqualTo(3L);
    }

    @Test
    void relayDeliversEntriesThenLedgerEqualChecksumsAndAdvancesTheCursor() {
        Ledger ledger = new Ledger();
        ledger.enableTrigger();
        UUID sellerA = UUID.randomUUID();
        UUID sellerB = UUID.randomUUID();
        ledger.insertCapture(sellerA, 10_000, 300, 500);
        ledger.insertCapture(sellerA, 20_000, 600, 1_000);
        ledger.insertCapture(sellerB, 30_000, 900, 1_500);
        // 이벤트 로그는 추가 전용이라 시험에서만 append-only 트리거를 잠시 꺼 오래된 backlog를 만든다.
        ledger.jdbc.execute("ALTER TABLE settlement_entry_event DISABLE TRIGGER settlement_entry_event_append_only");
        ledger.jdbc.update("UPDATE settlement_entry_event SET occurred_at = clock_timestamp() - interval '5 minutes'");
        ledger.jdbc.execute("ALTER TABLE settlement_entry_event ENABLE TRIGGER settlement_entry_event_append_only");
        String topic = TOPIC + ".relay";

        try (Relay relay = new Relay(ledger, topic, Duration.ZERO)) {
            assertThat(relay.service.oldestLagSeconds()).isGreaterThanOrEqualTo(299);
            assertThat(relay.relay(relay.publisher)).isEqualTo(9);
            assertThat(relay.service.lagEvents()).as("보낸 뒤 cursor 뒤에 남은 항목").isZero();
            assertThat(relay.service.oldestLagSeconds()).isZero();
            List<ConsumerRecord<String, String>> records = consume(topic, 12);

            long entries = records.stream().filter(r -> kind(r).equals("ENTRY")).count();
            assertThat(entries).isEqualTo(9);
            Map<String, JsonNode> checksums = new HashMap<>();
            for (int i = 0; i < records.size(); i++) {
                ConsumerRecord<String, String> record = records.get(i);
                if (!kind(record).equals("CHECKSUM")) continue;
                checksums.put(record.key(), MAPPER.readTree(record.value()));
                for (int j = i + 1; j < records.size(); j++) {
                    assertThat(records.get(j).key().equals(record.key()) && kind(records.get(j)).equals("ENTRY"))
                            .as("같은 key 의 항목은 대사 값보다 앞에 있다").isFalse();
                }
            }
            // 대사 값 독립 계산: 판매자 귀속 3계정의 대변 합(지급 가능 + 수수료 + 보류) = 결제 총액
            assertThat(checksums.get(sellerA.toString()).path("entryCount").asLong()).isEqualTo(6);
            assertThat(checksums.get(sellerA.toString()).path("signedAmountWon").asLong()).isEqualTo(30_000);
            assertThat(checksums.get(sellerB.toString()).path("signedAmountWon").asLong()).isEqualTo(30_000);
            assertThat(checksums.get(sellerB.toString()).path("entryHash").asLong())
                    .isEqualTo(ledger.hashOfSeller(sellerB));
        }
    }

    @Test
    void failedPublishKeepsTheCursorAndTheRetryDeliversEveryEntry() {
        Ledger ledger = new Ledger();
        ledger.enableTrigger();
        UUID seller = UUID.randomUUID();
        ledger.insertCapture(seller, 10_000, 300, 500);
        ledger.insertCapture(seller, 20_000, 600, 1_000);
        String topic = TOPIC + ".retry";

        try (Relay relay = new Relay(ledger, topic, Duration.ofHours(1))) {
            SettlementEntryEventPublisher real = relay.publisher;
            boolean[] failed = {false};
            SettlementEntryEventPublisher failingOnce = (entries, checksums) -> {
                real.publish(entries, checksums);
                if (!failed[0]) {
                    failed[0] = true;
                    throw new IllegalStateException("ack 는 받았지만 cursor 전진 전에 죽은 relay");
                }
            };
            assertThatThrownBy(() -> relay.relay(failingOnce))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(relay.service.lagEvents()).as("실패하면 cursor 는 그대로").isEqualTo(6);

            assertThat(relay.relay(failingOnce)).isEqualTo(6);
            assertThat(relay.service.lagEvents()).isZero();
            List<ConsumerRecord<String, String>> records = consume(topic, 12);
            assertThat(records.stream().map(r -> eventId(r)).distinct().count()).as("중복은 있어도 유실은 없다").isEqualTo(6);
            assertThat(records).hasSize(12);
        }
    }

    @Test
    void anOpenTransactionHoldsTheHorizonSoLaterCommitsAreNotRelayedUntilItEnds() throws Exception {
        Ledger ledger = new Ledger();
        ledger.enableTrigger();
        UUID seller = UUID.randomUUID();
        String topic = TOPIC + ".horizon";

        try (Relay relay = new Relay(ledger, topic, Duration.ofHours(1));
                Connection open = ledger.dataSource.getConnection()) {
            open.setAutoCommit(false);
            ledger.insertCapture(open, seller, 10_000, 300, 500);   // xid 가 먼저 배정되고 아직 커밋 전
            ledger.insertCapture(seller, 20_000, 600, 1_000);       // 나중 xid, 먼저 커밋

            assertThat(relay.relay(relay.publisher)).as("낮은 xid 의 커밋 전에는 높은 xid 항목도 내보내지 않는다").isZero();
            open.commit();

            assertThat(relay.relay(relay.publisher)).isEqualTo(6);
            assertThat(relay.service.lagEvents()).isZero();
        }
    }


    @Test
    void coverageAuditCountsEntriesWrittenWhileTheTriggerWasOff() {
        Ledger ledger = new Ledger();
        UUID seller = UUID.randomUUID();
        ledger.insertCapture(seller, 10_000, 300, 500);   // 트리거 꺼짐: 이벤트 없는 항목 3건
        SettlementEntryEventService service = new SettlementEntryEventServiceImpl(
                new SettlementEntryEventRepository(ledger.jdbc),
                Clock.fixed(Instant.now().plusSeconds(60), ZoneOffset.UTC));

        assertThat(service.auditCoverage(Duration.ZERO, Duration.ofMinutes(10))).isEqualTo(3);
        assertThat(new SettlementEntryEventRepository(ledger.jdbc).auditCursor(SettlementEntryEventService.RELAY_GROUP))
                .as("이벤트 없는 항목이 남아 있으면 대조 cursor를 전진하지 않는다")
                .isEqualTo(new UUID(0L, 0L));
        ledger.enableTrigger();
        ledger.insertCapture(seller, 20_000, 600, 1_000);
        assertThat(service.auditCoverage(Duration.ZERO, Duration.ofMinutes(10)))
                .as("켠 뒤의 항목은 이벤트가 있다. 겹침 구간이 앞 항목 3건을 다시 세므로 3").isEqualTo(3);
    }

    private static String kind(ConsumerRecord<String, String> record) {
        return MAPPER.readTree(record.value()).path("kind").asString();
    }

    private static String eventId(ConsumerRecord<String, String> record) {
        return MAPPER.readTree(record.value()).path("ledgerEntryId").asString();
    }

    private static List<ConsumerRecord<String, String>> consume(String topic, int expected) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "relay-test-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        List<ConsumerRecord<String, String>> records = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(config)) {
            consumer.subscribe(List.of(topic));
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (records.size() < expected && System.nanoTime() < deadline) {
                consumer.poll(Duration.ofMillis(500)).forEach(records::add);
            }
        }
        return records;
    }

    /** relay 한 벌: producer, publisher, service. */
    private static final class Relay implements AutoCloseable {
        final SettlementEntryEventServiceImpl service;
        final EventBrokerPublishers.Settlement publisher;
        final DefaultKafkaProducerFactory<String, String> producers;
        final Duration checksumInterval;

        Relay(Ledger ledger, String topic, Duration checksumInterval) {
            SettlementEntryEventConfiguration configuration = new SettlementEntryEventConfiguration();
            this.producers = configuration.settlementEntryEventProducerFactory(
                    KAFKA.getBootstrapServers(), Duration.ofSeconds(10));
            this.publisher = new EventBrokerPublishers.Settlement(
                    configuration.settlementEntryEventKafkaTemplate(producers), topic, Duration.ofSeconds(10));
            this.service = new SettlementEntryEventServiceImpl(new SettlementEntryEventRepository(ledger.jdbc));
            this.checksumInterval = checksumInterval;
        }

        int relay(SettlementEntryEventPublisher target) {
            return service.relay(100, Duration.ofSeconds(30), checksumInterval, target);
        }

        @Override
        public void close() {
            producers.destroy();
        }
    }

    private static DataSource sharedDataSource;
    private static JdbcTemplate sharedJdbc;

    private static synchronized void ensureSchema() {
        if (sharedJdbc != null) return;
        String schema = "entry_event_test_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()))
                .execute("CREATE SCHEMA " + schema);
        String url = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema;
        sharedDataSource = new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(sharedDataSource).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration").configuration(Map.of("flyway.postgresql.transactional.lock", "false"))
            .load().migrate();
        sharedJdbc = new JdbcTemplate(sharedDataSource);
    }

    /** migrate 된 공유 스키마의 원장과 capture 형 분개 입력. 시험마다 데이터와 트리거 상태를 초기화한다. */
    private static final class Ledger {
        final DataSource dataSource;
        final JdbcTemplate jdbc;

        Ledger() {
            ensureSchema();
            dataSource = sharedDataSource;
            jdbc = sharedJdbc;
            reset();
        }

        void reset() {
            jdbc.execute("ALTER TABLE settlement_entry_event DISABLE TRIGGER USER");
            jdbc.execute("ALTER TABLE settlement_entry DISABLE TRIGGER USER");
            jdbc.execute("ALTER TABLE settlement_journal DISABLE TRIGGER USER");
            jdbc.execute("ALTER TABLE settlement_seller_allocation DISABLE TRIGGER USER");
            jdbc.execute("TRUNCATE settlement_entry_event, settlement_entry, settlement_journal,"
                    + " settlement_seller_allocation, settlement_entry_event_cursor");
            jdbc.execute("ALTER TABLE settlement_entry_event ENABLE TRIGGER USER");
            jdbc.execute("ALTER TABLE settlement_entry ENABLE TRIGGER USER");
            jdbc.execute("ALTER TABLE settlement_journal ENABLE TRIGGER USER");
            jdbc.execute("ALTER TABLE settlement_seller_allocation ENABLE TRIGGER USER");
            jdbc.execute("ALTER TABLE settlement_entry DISABLE TRIGGER settlement_entry_event_capture");
        }

        void enableTrigger() {
            jdbc.execute("ALTER TABLE settlement_entry ENABLE TRIGGER settlement_entry_event_capture");
        }

        long count(String table) {
            Long count = jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
            return count == null ? 0 : count;
        }

        long hashOfSeller(UUID seller) {
            Long hash = jdbc.queryForObject("""
                    SELECT bit_xor(hashtextextended(n.entry_id::text || ':' || n.seller_id::text || ':'
                        || n.account_code || ':' || n.entry_side || ':' || n.amount_won::text, 0))
                    FROM settlement_entry n WHERE n.seller_id = ?""", Long.class, seller);
            return hash == null ? 0 : hash;
        }

        void insertCapture(UUID seller, long gross, long fee, long reserve) {
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                insertCapture(connection, seller, gross, fee, reserve);
                connection.commit();
            } catch (SQLException exception) {
                throw new IllegalStateException(exception);
            }
        }

        /** 커밋은 호출자가 한다. 분개 균형 지연 트리거는 커밋 때 검사한다. */
        void insertCapture(Connection connection, UUID seller, long gross, long fee, long reserve) {
            try {
                UUID journal = UUID.randomUUID();
                try (PreparedStatement statement = connection.prepareStatement("""
                        INSERT INTO settlement_journal (journal_id, source_order_id, source_attempt_id, seller_id,
                            gross_amount_won, fee_amount_won, reserve_amount_won, recorded_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, now())""")) {
                    statement.setObject(1, journal);
                    statement.setObject(2, UUID.randomUUID());
                    statement.setObject(3, UUID.randomUUID());
                    statement.setObject(4, seller);
                    statement.setLong(5, gross);
                    statement.setLong(6, fee);
                    statement.setLong(7, reserve);
                    statement.executeUpdate();
                }
                entry(connection, journal, null, "PSP_CLEARING", "DEBIT", gross);
                entry(connection, journal, seller, "SELLER_PAYABLE", "CREDIT", gross - fee - reserve);
                entry(connection, journal, seller, "PLATFORM_FEE", "CREDIT", fee);
                entry(connection, journal, seller, "SELLER_RESERVE", "CREDIT", reserve);
            } catch (SQLException exception) {
                throw new IllegalStateException(exception);
            }
        }

        private static void entry(Connection connection, UUID journal, UUID seller, String account, String side,
                long amount) throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
                    VALUES (?, ?, ?, ?, ?, now())""")) {
                statement.setObject(1, journal);
                statement.setObject(2, seller);
                statement.setString(3, account);
                statement.setString(4, side);
                statement.setLong(5, amount);
                statement.executeUpdate();
            }
        }
    }
}
