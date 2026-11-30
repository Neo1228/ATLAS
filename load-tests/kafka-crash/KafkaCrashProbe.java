import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * "소비자가 부수 효과를 DB에 커밋한 뒤 Kafka offset 커밋 전에 죽는" 실험을 위한 단일 파일 프로브다.
 * ATLAS-application/src/test/java/com/atlas/order/ReservationEventReferenceConsumer.java의
 * apply 트랜잭션을 그대로 옮겼다. 중복 제거 표시(workflowId, aggregateVersion), 단조 상태 행,
 * 부수 효과 행을 한 PostgreSQL 트랜잭션에 쓰고, offset은 그 뒤에 따로 커밋한다(at-least-once).
 *
 * 하위 명령:
 *   publish  --bootstrap --topic --count --out
 *   consume  --bootstrap --topic --group --jdbc --user --apply-before-kill --dedupe on|off
 *            --marker --summary [--max-poll-records] [--max-seconds] [--session-timeout-ms]
 *   offsets  --bootstrap --group
 *
 * 비밀번호는 DB_PASSWORD 환경 변수로만 받아 argv와 로그에 남기지 않는다.
 * 이 클래스는 제품 코드가 아니라 OS 수준 kill을 관측하기 위한 프로브다.
 */
public final class KafkaCrashProbe {
    static final String EVENT_ID_HEADER = "event-id";
    static final int SCHEMA_VERSION = 1;
    static final Pattern WORKFLOW_ID = Pattern.compile("\"workflowId\"\\s*:\\s*\"([0-9a-fA-F-]{36})\"");
    static final Pattern AGGREGATE_VERSION = Pattern.compile("\"aggregateVersion\"\\s*:\\s*(\\d+)");
    static final Pattern EVENT_ID = Pattern.compile("\"eventId\"\\s*:\\s*\"([^\"]+)\"");
    static final Pattern SCHEMA = Pattern.compile("\"schemaVersion\"\\s*:\\s*(\\d+)");

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            usage();
        }
        Map<String, String> options = parse(args);
        switch (args[0]) {
            case "publish" -> publish(options);
            case "consume" -> consume(options);
            case "offsets" -> offsets(options);
            default -> usage();
        }
    }

    private static void publish(Map<String, String> o) throws Exception {
        String bootstrap = required(o, "bootstrap");
        String topic = required(o, "topic");
        String out = required(o, "out");
        int count = intOption(o, "count", 20);

        try (Admin admin = Admin.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 10_000,
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 30_000))) {
            try {
                admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1)))
                        .all().get(10, TimeUnit.SECONDS);
            } catch (ExecutionException exception) {
                if (!(exception.getCause() instanceof TopicExistsException)) {
                    throw exception;
                }
            }
        }

        Properties properties = new Properties();
        properties.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        properties.put(ProducerConfig.ACKS_CONFIG, "all");
        properties.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        properties.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        properties.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());

        StringBuilder events = new StringBuilder();
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(properties)) {
            for (int i = 0; i < count; i++) {
                UUID workflowId = UUID.randomUUID();
                UUID orderId = UUID.randomUUID();
                String eventId = workflowId + ":1";
                String payload = "{\"schemaVersion\":1,\"eventId\":\"" + eventId + "\",\"eventSeq\":" + (i + 1)
                        + ",\"workflowId\":\"" + workflowId + "\",\"orderId\":\"" + orderId
                        + "\",\"aggregateVersion\":1,\"eventType\":\"RESERVED\",\"lastErrorCode\":null"
                        + ",\"occurredAt\":\"" + Instant.now() + "\"}";
                ProducerRecord<String, String> record =
                        new ProducerRecord<>(topic, workflowId.toString(), payload);
                record.headers().add(EVENT_ID_HEADER, eventId.getBytes(StandardCharsets.UTF_8));
                producer.send(record).get(10, TimeUnit.SECONDS);
                events.append(workflowId).append('\t').append(eventId).append('\n');
            }
            producer.flush();
        }
        write(Path.of(out), events.toString());
        System.out.println("PUBLISHED\t" + count + "\t" + topic);
    }

    private static void consume(Map<String, String> o) throws Exception {
        String bootstrap = required(o, "bootstrap");
        String topic = required(o, "topic");
        String group = required(o, "group");
        String jdbc = required(o, "jdbc");
        String user = required(o, "user");
        String password = System.getenv("DB_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("DB_PASSWORD is not set");
        }
        int applyBeforeKill = intOption(o, "apply-before-kill", 0);
        boolean dedupe = !"off".equals(o.getOrDefault("dedupe", "on"));
        int maxPollRecords = intOption(o, "max-poll-records", 5);
        long maxSeconds = intOption(o, "max-seconds", 45);
        long sessionTimeoutMs = intOption(o, "session-timeout-ms", 6000);
        String marker = o.get("marker");
        String summary = required(o, "summary");

        Class.forName("org.postgresql.Driver");
        Map<String, Object> properties = new HashMap<>();
        properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, group);
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        properties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        properties.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, maxPollRecords);
        properties.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, (int) sessionTimeoutMs);
        properties.put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, (int) Math.max(1000, sessionTimeoutMs / 3));
        properties.put(ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG, 20_000);
        properties.put(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 30_000);
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());

        try (Connection connection = DriverManager.getConnection(jdbc, user, password);
                KafkaConsumer<String, String> consumer = new KafkaConsumer<>(properties)) {
            connection.setAutoCommit(false);
            consumer.subscribe(List.of(topic));

            if (applyBeforeKill > 0) {
                applyBeforeKill(consumer, connection, dedupe, applyBeforeKill, maxSeconds, marker);
                return;
            }
            drainAndCommit(consumer, connection, dedupe, maxSeconds, summary);
        }
    }

    /**
     * 부수 효과를 정확히 {@code applyBeforeKill}건 적용해 커밋하고 마커를 쓴 뒤, commit 없이 대기한다.
     * 외부 killer가 마커를 보고 SIGKILL을 보낸다.
     */
    private static void applyBeforeKill(KafkaConsumer<String, String> consumer, Connection connection,
            boolean dedupe, int applyBeforeKill, long maxSeconds, String marker) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(maxSeconds);
        Counters counters = new Counters();
        int received = 0;
        int effects = 0;
        int skipped = 0;
        while (effects < applyBeforeKill) {
            if (System.nanoTime() > deadline) {
                writeError(marker, "only " + effects + " of " + applyBeforeKill
                        + " effects committed within " + maxSeconds + "s");
                System.exit(3);
            }
            ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(200));
            for (ConsumerRecord<String, String> record : records) {
                received++;
                if (apply(connection, dedupe, record, counters)) {
                    effects++;
                } else {
                    skipped++;
                }
                if (effects >= applyBeforeKill) {
                    break;
                }
            }
        }
        Map<String, Long> position = positions(consumer);
        Map<String, Long> committed = committed(consumer);
        String json = "{\"phase\":\"applied_before_kill\",\"received\":" + received
                + ",\"effects_committed\":" + effects
                + ",\"dedupe_skipped\":" + skipped
                + ",\"stale_skipped\":" + counters.stale
                + ",\"position\":" + mapJson(position)
                + ",\"committed\":" + mapJson(committed) + "}\n";
        write(Path.of(marker), json);
        System.out.println("READY " + json.trim());
        System.out.flush();
        // 여기서 commit하지 않는다. 하네스가 이 프로세스를 SIGKILL로 죽인다.
        Thread.sleep(Duration.ofMinutes(10).toMillis());
    }

    /** 재시작 경로: 커밋된 offset부터 끝까지 읽어 적용하고 commit한다. */
    private static void drainAndCommit(KafkaConsumer<String, String> consumer, Connection connection,
            boolean dedupe, long maxSeconds, String summary) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(maxSeconds);
        Counters counters = new Counters();
        int received = 0;
        int effects = 0;
        int skipped = 0;
        boolean assigned = false;
        Map<String, Long> ends = Map.of();
        while (true) {
            if (System.nanoTime() > deadline) {
                writeError(summary, "restart did not drain within " + maxSeconds + "s; received=" + received);
                System.exit(4);
            }
            ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
            if (!assigned && !consumer.assignment().isEmpty()) {
                assigned = true;
                ends = endOffsets(consumer);
            }
            for (ConsumerRecord<String, String> record : records) {
                received++;
                if (apply(connection, dedupe, record, counters)) {
                    effects++;
                } else {
                    skipped++;
                }
            }
            if (!records.isEmpty()) {
                consumer.commitSync(Duration.ofSeconds(10));
            }
            if (assigned && caughtUp(consumer, ends)) {
                break;
            }
        }
        consumer.commitSync(Duration.ofSeconds(10));
        Map<String, Long> committed = committed(consumer);
        String json = "{\"phase\":\"restart_done\",\"received\":" + received
                + ",\"effects_inserted\":" + effects
                + ",\"dedupe_skipped\":" + skipped
                + ",\"stale_skipped\":" + counters.stale
                + ",\"end\":" + mapJson(ends)
                + ",\"committed\":" + mapJson(committed) + "}\n";
        write(Path.of(summary), json);
        System.out.println("DONE " + json.trim());
    }

    /**
     * 한 트랜잭션: 중복 제거 표시, 단조 상태, 부수 효과. dedupe=off는 표시도 단조 가드도 없는
     * 소비자를 흉내 내므로 재전달된 v1이 부수 효과 행을 하나 더 쓴다. 카운터가 중복을 볼 수 있음을
     * 증명하는 음성 대조군이다.
     */
    private static boolean apply(Connection connection, boolean dedupe, ConsumerRecord<String, String> record,
            Counters counters) throws Exception {
        Header header = record.headers().lastHeader(EVENT_ID_HEADER);
        if (header == null) {
            throw new IllegalStateException("missing " + EVENT_ID_HEADER + " header at offset " + record.offset());
        }
        String headerId = new String(header.value(), StandardCharsets.UTF_8);
        String payload = record.value();
        int schema = (int) longField(payload, SCHEMA, "schemaVersion");
        if (schema != SCHEMA_VERSION) {
            throw new IllegalStateException("unsupported schemaVersion " + schema + " at offset " + record.offset());
        }
        UUID workflowId = UUID.fromString(stringField(payload, WORKFLOW_ID, "workflowId"));
        long version = longField(payload, AGGREGATE_VERSION, "aggregateVersion");
        String eventId = stringField(payload, EVENT_ID, "eventId");
        if (!eventId.equals(headerId)) {
            throw new IllegalStateException("event-id header " + headerId + " != payload eventId " + eventId);
        }

        try {
            if (!dedupe) {
                insertEffect(connection, workflowId, version);
                connection.commit();
                return true;
            }
            int first;
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO reservation_event_applied (workflow_id, aggregate_version)
                    VALUES (?, ?) ON CONFLICT DO NOTHING""")) {
                statement.setObject(1, workflowId);
                statement.setLong(2, version);
                first = statement.executeUpdate();
            }
            if (first == 0) {
                connection.rollback();
                return false;
            }
            int advanced;
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO reservation_event_state (workflow_id, aggregate_version) VALUES (?, ?)
                    ON CONFLICT (workflow_id) DO UPDATE
                    SET aggregate_version = EXCLUDED.aggregate_version
                    WHERE reservation_event_state.aggregate_version < EXCLUDED.aggregate_version""")) {
                statement.setObject(1, workflowId);
                statement.setLong(2, version);
                advanced = statement.executeUpdate();
            }
            if (advanced == 0) {
                counters.stale++;
                connection.commit();
                return true;
            }
            insertEffect(connection, workflowId, version);
            connection.commit();
            return true;
        } catch (Exception exception) {
            connection.rollback();
            throw exception;
        }
    }

    private static void insertEffect(Connection connection, UUID workflowId, long version) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO reservation_event_effect (workflow_id, aggregate_version) VALUES (?, ?)""")) {
            statement.setObject(1, workflowId);
            statement.setLong(2, version);
            statement.executeUpdate();
        }
    }

    private static void offsets(Map<String, String> o) {
        String bootstrap = required(o, "bootstrap");
        String group = required(o, "group");
        try (Admin admin = Admin.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 10_000,
                AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 30_000))) {
            Map<TopicPartition, OffsetAndMetadata> committed =
                    admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                            .get(10, TimeUnit.SECONDS);
            Map<String, Long> values = new TreeMap<>();
            committed.forEach((partition, offset) -> values.put(key(partition), offset.offset()));
            System.out.println(mapJson(values));
        } catch (Exception exception) {
            System.out.println("{\"error\":\"" + escape(exception.toString()) + "\"}");
        }
    }

    private static boolean caughtUp(KafkaConsumer<String, String> consumer, Map<String, Long> ends) {
        long positionSum = 0;
        long endSum = 0;
        for (TopicPartition partition : consumer.assignment()) {
            endSum += ends.getOrDefault(key(partition), 0L);
            try {
                positionSum += consumer.position(partition);
            } catch (Exception ignored) {
                // 아직 초기화되지 않았다. 다음 poll이 초기화한다.
            }
        }
        return endSum > 0 && positionSum >= endSum;
    }

    private static Map<String, Long> positions(KafkaConsumer<String, String> consumer) {
        Map<String, Long> values = new TreeMap<>();
        for (TopicPartition partition : consumer.assignment()) {
            try {
                values.put(key(partition), consumer.position(partition));
            } catch (Exception ignored) {
                // 할당되지 않았거나 초기화되지 않았다.
            }
        }
        return values;
    }

    private static Map<String, Long> endOffsets(KafkaConsumer<String, String> consumer) {
        Map<String, Long> values = new TreeMap<>();
        consumer.endOffsets(consumer.assignment()).forEach((partition, offset) -> values.put(key(partition), offset));
        return values;
    }

    private static Map<String, Long> committed(KafkaConsumer<String, String> consumer) {
        Map<String, Long> values = new TreeMap<>();
        consumer.committed(consumer.assignment()).forEach((partition, offset) -> {
            if (offset != null) {
                values.put(key(partition), offset.offset());
            }
        });
        return values;
    }

    private static String key(TopicPartition partition) {
        return partition.topic() + "-" + partition.partition();
    }

    private static String stringField(String json, Pattern pattern, String name) {
        Matcher matcher = pattern.matcher(json);
        if (!matcher.find()) {
            throw new IllegalArgumentException("missing " + name + " in payload");
        }
        return matcher.group(1);
    }

    private static long longField(String json, Pattern pattern, String name) {
        return Long.parseLong(stringField(json, pattern, name));
    }

    private static String mapJson(Map<String, Long> values) {
        StringBuilder json = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Long> entry : values.entrySet()) {
            if (!first) {
                json.append(',');
            }
            json.append('"').append(escape(entry.getKey())).append("\":").append(entry.getValue());
            first = false;
        }
        return json.append('}').toString();
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private static void write(Path path, String content) throws Exception {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
        Files.writeString(temporary, content, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        try {
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void writeError(String path, String message) {
        if (path == null) {
            System.err.println("ERROR " + message);
            return;
        }
        try {
            write(Path.of(path), "{\"error\":\"" + escape(message) + "\"}\n");
        } catch (Exception exception) {
            System.err.println("ERROR " + message + " (and could not write " + path + ")");
        }
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> options = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i += 2) {
            if (!args[i].startsWith("--") || i + 1 >= args.length) {
                throw new IllegalArgumentException("options must be --name value pairs: " + args[i]);
            }
            options.put(args[i].substring(2), args[i + 1]);
        }
        return options;
    }

    private static String required(Map<String, String> options, String name) {
        String value = options.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("--" + name + " is required");
        }
        return value;
    }

    private static int intOption(Map<String, String> options, String name, int fallback) {
        String value = options.get(name);
        return value == null ? fallback : Integer.parseInt(value);
    }

    private static void usage() {
        System.err.println("usage: KafkaCrashProbe publish|consume|offsets --name value ...");
        System.exit(2);
    }

    private static final class Counters {
        int stale;
    }
}
