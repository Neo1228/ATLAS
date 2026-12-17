package com.atlas.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.account.model.AccountActionTokenPurpose;
import com.atlas.account.repository.AccountNotificationRepository;
import com.atlas.account.repository.AccountRepository;
import com.atlas.account.service.AccountEmailSender;
import com.atlas.application.repository.DomainAuditEventRepository;
import com.atlas.application.repository.EventInboxRepository;
import com.atlas.support.SharedPostgresContainer;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 알림·감사 Kafka 경로(ADR-0169, EXP-191)의 불변식을 실제 PostgreSQL과 Kafka로 확인한다. 한 JVM 안에서 relay와 consumer를
 * 함께 켠다(JVM 분리는 compose 실험이 다룬다). 시간 값은 단언하지 않고 건수만 단언한다.
 *
 * <ul>
 *   <li>같은 이벤트가 두 번 더 전달돼도 메일은 한 통이고 inbox 행은 하나다.
 *   <li>깨진 payload는 재시도 없이 DLQ로 가고 같은 partition의 뒤 record는 막히지 않는다.
 *   <li>전송이 일시 실패하면 재시도 뒤 한 통, 계속 실패하면 DLQ로 가고 inbox 청구는 반납되며, 원인을 고친 뒤 DLQ record를
 *       되돌려 보내면 한 통이 나간다.
 *   <li>감사 로그는 relay가 한 번씩만 내보내고 소비자는 중복 전달에도 한 번만 기록한다.
 * </ul>
 */
@Testcontainers
@SpringBootTest
@Import(NotificationEventKafkaIntegrationTest.TestConfig.class)
class NotificationEventKafkaIntegrationTest {
    private static final String NOTIFICATION_TOPIC = "atlas.notification.events.it";
    private static final String AUDIT_TOPIC = "atlas.audit.events.it";
    private static final String PASSWORD = "long-enough-password-123";

    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create().withLabel("atlasexp", "t1");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1").withLabel("atlasexp", "t1");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("atlas.admission.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.orders.expiry-poll-interval", () -> "PT24H");
        registry.add("atlas.account.mfa.encryption-key", () -> Base64.getEncoder().encodeToString(new byte[32]));
        registry.add("atlas.account.notification.worker.enabled", () -> "false");
        registry.add("atlas.notification.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("atlas.notification.topic", () -> NOTIFICATION_TOPIC);
        registry.add("atlas.audit.topic", () -> AUDIT_TOPIC);
        registry.add("atlas.notification.relay.enabled", () -> "true");
        registry.add("atlas.notification.consumer.enabled", () -> "true");
        registry.add("atlas.notification.consumer.initial-backoff", () -> "PT0.1S");
        registry.add("atlas.notification.consumer.max-backoff", () -> "PT0.2S");
        registry.add("atlas.notification.consumer.max-attempts", () -> "3");
    }

    @Autowired private AccountNotificationRepository outbox;
    @Autowired private AccountRepository accounts;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private RecordingEmailSender emails;
    @Autowired private MeterRegistry meters;
    @Autowired @Qualifier("notificationEventKafkaTemplate") private KafkaTemplate<String, String> kafka;
    @Autowired private EventInboxRepository inbox;
    @Autowired private DomainAuditEventRepository auditEvents;

    @Test
    void outboxRowReachesTheConsumerOnceAndRedeliveryOfTheSameEventSendsNoSecondMail() throws Exception {
        Account account = newAccount();
        outbox.enqueue(account.id(), AccountActionTokenPurpose.EMAIL_VERIFICATION, Instant.now());

        await(() -> emails.sent(account.email()).size() == 1, "relay와 consumer가 메일 한 통을 보낸다");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM account_notification_outbox WHERE account_id = ?",
                Integer.class, account.id())).as("전송이 끝난 outbox 행은 지워진다").isZero();
        String payload = firstRecordFor(NOTIFICATION_TOPIC, account.id().toString());

        double duplicatesBefore = outcomes("account-notification", "duplicate");
        kafka.send(NOTIFICATION_TOPIC, account.id().toString(), payload).get();
        kafka.send(NOTIFICATION_TOPIC, account.id().toString(), payload).get();
        await(() -> outcomes("account-notification", "duplicate") >= duplicatesBefore + 2, "중복 두 건을 소비자가 건너뛴다");

        assertThat(emails.sent(account.email())).as("같은 eventId가 세 번 전달돼도 메일은 한 통").hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_inbox WHERE consumer = 'account-notification' "
                + "AND event_id LIKE ? AND status = 'DONE'", Integer.class, account.id() + "%")).isEqualTo(1);
    }

    @Test
    void poisonMessageGoesToTheDeadLetterTopicWithoutBlockingLaterRecordsOnTheSamePartition() throws Exception {
        Account account = newAccount();
        double deadLetteredBefore = deadLettered();
        // 같은 key는 같은 partition이다. 깨진 record가 앞에 있어도 뒤의 정상 record가 처리돼야 한다.
        kafka.send(NOTIFICATION_TOPIC, account.id().toString(), "{not json").get();
        outbox.enqueue(account.id(), AccountActionTokenPurpose.EMAIL_VERIFICATION, Instant.now());

        await(() -> emails.sent(account.email()).size() == 1, "깨진 record 뒤의 정상 record가 처리된다");
        assertThat(recordsOf(NOTIFICATION_TOPIC + ".dlq", account.id().toString()))
                .as("깨진 record는 재시도 없이 DLQ에 한 건").containsExactly("{not json");
        await(() -> deadLettered() >= deadLetteredBefore + 1, "DLQ로 보낸 이벤트를 dead_lettered metric이 센다");
    }

    @Test
    void transientSendFailureIsRetriedOnceDeliveredAndPersistentFailureParksInTheDeadLetterTopicUntilReplayed()
            throws Exception {
        Account flaky = newAccount();
        emails.failNext(flaky.email(), 2);
        outbox.enqueue(flaky.id(), AccountActionTokenPurpose.EMAIL_VERIFICATION, Instant.now());
        await(() -> emails.sent(flaky.email()).size() == 1, "두 번 실패한 뒤 세 번째 시도로 한 통이 나간다");
        assertThat(recordsOf(NOTIFICATION_TOPIC + ".dlq", flaky.id().toString())).isEmpty();

        Account broken = newAccount();
        emails.failNext(broken.email(), 1_000);
        outbox.enqueue(broken.id(), AccountActionTokenPurpose.EMAIL_VERIFICATION, Instant.now());
        await(() -> !recordsOf(NOTIFICATION_TOPIC + ".dlq", broken.id().toString()).isEmpty(),
                "최대 횟수를 넘긴 record가 DLQ로 간다");
        assertThat(emails.sent(broken.email())).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_inbox WHERE consumer = 'account-notification' "
                + "AND event_id LIKE ?", Integer.class, broken.id() + "%"))
                .as("실패한 이벤트의 inbox 청구는 반납돼 재처리를 막지 않는다").isZero();

        emails.failNext(broken.email(), 0);
        String parked = recordsOf(NOTIFICATION_TOPIC + ".dlq", broken.id().toString()).getFirst();
        kafka.send(NOTIFICATION_TOPIC, broken.id().toString(), parked).get();
        kafka.send(NOTIFICATION_TOPIC, broken.id().toString(), parked).get();
        await(() -> emails.sent(broken.email()).size() == 1, "DLQ record를 되돌려 보내면 한 통이 나간다");
        await(() -> outcomes("account-notification", "duplicate") >= 1, "되돌림 중복은 건너뛴다");
        assertThat(emails.sent(broken.email())).hasSize(1);
    }

    @Test
    void auditEventsAreRelayedOnceAndRecordedOnceEvenWhenDeliveredAgain() throws Exception {
        for (int i = 0; i < 25; i++) {
            jdbc.update("""
                    INSERT INTO domain_audit_event(occurred_at, source_table, source_id, event_type, aggregate_type,
                                                   aggregate_id, actor, payload)
                    VALUES (now(), 'test', ?, 'TEST_EVENT', 'test', ?, 'tester', '{}'::jsonb)
                    """, "audit-" + i, "audit-it-" + (i % 5));
        }
        await(() -> jdbc.queryForObject("SELECT count(*) FROM event_inbox WHERE consumer = 'domain-audit' "
                + "AND event_id IN (SELECT event_id::text FROM domain_audit_event WHERE actor = 'tester')",
                Integer.class) == 25, "감사 이벤트 25건이 inbox에 한 번씩 기록된다");

        String payload = firstRecordFor(AUDIT_TOPIC, "audit-it-0");
        double duplicatesBefore = outcomes("domain-audit", "duplicate");
        kafka.send(AUDIT_TOPIC, "audit-it-0", payload).get();
        await(() -> outcomes("domain-audit", "duplicate") >= duplicatesBefore + 1, "중복 전달을 건너뛴다");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_inbox WHERE consumer = 'domain-audit' "
                + "AND event_id IN (SELECT event_id::text FROM domain_audit_event WHERE actor = 'tester')",
                Integer.class)).isEqualTo(25);
        assertThat(recordsOf(AUDIT_TOPIC, null)).as("relay는 같은 행을 두 번 내보내지 않는다")
                .filteredOn(value -> value.contains("\"actor\":\"tester\"")).hasSize(25 + 1);
    }

    @Test
    void inboxBacklogAndAuditRelayQueriesExposeOperationalState() {
        String consumer = "backlog-" + UUID.randomUUID();
        String eventPrefix = "event-" + UUID.randomUUID();
        String group = "backlog-group-" + UUID.randomUUID();
        long claimedBefore = inbox.claimedCount();
        long doneBefore = inbox.doneCount();
        long expiredBefore = inbox.expiredLeaseCount(Duration.ofSeconds(30));
        long auditBefore = auditEvents.lagEvents(group);
        try {
            jdbc.update("""
                    INSERT INTO event_inbox(consumer, event_id, status, claimed_by, claimed_at)
                    VALUES (?, ?, 'CLAIMED', ?, now() - interval '2 minutes')
                    """, consumer, eventPrefix + "-expired", UUID.randomUUID());
            jdbc.update("""
                    INSERT INTO event_inbox(consumer, event_id, status, claimed_by, claimed_at)
                    VALUES (?, ?, 'CLAIMED', ?, now())
                    """, consumer, eventPrefix + "-active", UUID.randomUUID());
            jdbc.update("""
                    INSERT INTO event_inbox(consumer, event_id, status, outcome, claimed_by, claimed_at, done_at)
                    VALUES (?, ?, 'DONE', 'recorded', ?, now() - interval '3 minutes', now() - interval '2 minutes')
                    """, consumer, eventPrefix + "-done", UUID.randomUUID());
            jdbc.update("""
                    INSERT INTO domain_audit_event(occurred_at, source_table, source_id, event_type, aggregate_type,
                                                   aggregate_id, actor, payload)
                    VALUES (now() - interval '5 minutes', 'test', ?, 'TEST_BACKLOG', 'test', 'backlog', 'backlog-tester',
                            '{}'::jsonb)
                    """, eventPrefix);

            assertThat(inbox.claimedCount()).isEqualTo(claimedBefore + 2);
            assertThat(inbox.doneCount()).isEqualTo(doneBefore + 1);
            assertThat(inbox.expiredLeaseCount(Duration.ofSeconds(30))).isEqualTo(expiredBefore + 1);
            assertThat(inbox.oldestClaimedAgeSeconds()).isGreaterThanOrEqualTo(119);
            assertThat(inbox.oldestDoneAgeSeconds()).isGreaterThanOrEqualTo(119);
            assertThat(auditEvents.lagEvents(group)).isGreaterThanOrEqualTo(auditBefore + 1);
            assertThat(auditEvents.oldestLagSeconds(group)).isGreaterThanOrEqualTo(299);
            assertThat(auditEvents.stalledSeconds()).isGreaterThanOrEqualTo(0);
            assertThat(meters.find("atlas.event.inbox.claimed").gauge()).isNotNull();
            assertThat(meters.find("atlas.event.inbox.expired_leases").gauge()).isNotNull();
            assertThat(meters.find("atlas.event.inbox.oldest_claimed_age_seconds").gauge()).isNotNull();
            assertThat(meters.find("atlas.domain.audit.relay.lag_events").gauge()).isNotNull();
            assertThat(meters.find("atlas.domain.audit.relay.oldest_lag_seconds").gauge()).isNotNull();
            assertThat(meters.find("atlas.notification.relay.oldest_pending_age_seconds").gauge()).isNotNull();
            assertThat(meters.find("atlas.domain.audit.relay.stalled_seconds").gauge()).isNotNull();
        } finally {
            jdbc.update("DELETE FROM event_inbox WHERE consumer = ?", consumer);
        }
    }

    private Account newAccount() {
        String email = "kafka-" + UUID.randomUUID() + "@example.com";
        UUID id = accounts.createAccount(email, passwordEncoder.encode(PASSWORD)).orElseThrow();
        accounts.createBuyer(id);
        return new Account(id, email);
    }

    private double outcomes(String consumer, String outcome) {
        var counter = meters.find("atlas.notification.consumer.outcomes").tag("consumer", consumer)
                .tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    private double deadLettered() {
        var counter = meters.find("atlas.notification.consumer.dead_lettered").counter();
        return counter == null ? 0 : counter.count();
    }

    private String firstRecordFor(String topic, String key) {
        List<String> values = recordsOf(topic, key);
        assertThat(values).as("topic %s key %s", topic, key).isNotEmpty();
        return values.getFirst();
    }

    /** topic 전체를 처음부터 읽어 key가 같은 record의 값을 모은다. key가 null이면 전부 모은다. */
    private List<String> recordsOf(String topic, String key) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "it-reader-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        List<String> values = new ArrayList<>();
        try (KafkaConsumer<String, String> reader = new KafkaConsumer<>(config)) {
            var partitions = reader.partitionsFor(topic, Duration.ofSeconds(5));
            if (partitions == null || partitions.isEmpty()) return values;
            var assigned = partitions.stream()
                    .map(info -> new TopicPartition(topic, info.partition())).toList();
            reader.assign(assigned);
            reader.seekToBeginning(assigned);
            var ends = reader.endOffsets(assigned);
            while (assigned.stream().anyMatch(partition -> reader.position(partition) < ends.get(partition))) {
                for (ConsumerRecord<String, String> record : reader.poll(Duration.ofMillis(200))) {
                    if (key == null || key.equals(record.key())) values.add(record.value());
                }
            }
        }
        return values;
    }

    private static void await(BooleanSupplier condition, String description) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(100);
        }
        throw new AssertionError("시간 안에 충족되지 않음: " + description);
    }

    private record Account(UUID id, String email) {
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {
        @Bean
        @Primary
        RecordingEmailSender recordingEmailSender() {
            return new RecordingEmailSender();
        }
    }

    /** SMTP 대신 받은 token을 주소별로 기록한다. {@link #failNext}로 주소별 전송 실패를 주입한다. */
    static final class RecordingEmailSender implements AccountEmailSender {
        private final Map<String, List<String>> sent = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();

        @Override
        public void sendVerification(String email, String token) {
            record(email, token);
        }

        @Override
        public void sendPasswordReset(String email, String token) {
            record(email, token);
        }

        void failNext(String email, int times) {
            failures.put(email, new AtomicInteger(times));
        }

        List<String> sent(String email) {
            return List.copyOf(sent.getOrDefault(email, List.of()));
        }

        private void record(String email, String token) {
            AtomicInteger remaining = failures.get(email);
            if (remaining != null && remaining.getAndDecrement() > 0) {
                throw new IllegalStateException("injected SMTP 451");
            }
            sent.computeIfAbsent(email, key -> Collections.synchronizedList(new ArrayList<>())).add(token);
        }
    }
}
