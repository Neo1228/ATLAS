// EXP-091/EXP-100/EXP-143 "real" 모드 재현기(단일 파일, docs/03-experiments/EXP-143-kafka-real-mode-repro.md). RelayOrderRepro.java가 relay 전송 루프를 흉내 내는 것과 달리,
// 이 파일은 운영 클래스 com.atlas.application.service.impl.ReservationEventBrokerPublisher와
// com.atlas.application.config.ReservationEventConfiguration(producer 설정)을 그대로 쓴다. 수정 전(#660 이전) 클래스는
// run-real-mode.sh가 부모 커밋에서 소스를 꺼내 같은 클래스 이름으로 앞에 놓아 고른다(클래스패스 순서가 팔을 정한다).
//
// 재현하는 것: 메모리 이벤트 로그(DB 대체), 0.2초 poll, replica 2대의 cursor lease(30초), 묶음 500.
// 재현하지 않는 것: PostgreSQL, 앱 기동, DB 트랜잭션. 그래서 이 실행은 "실제 publisher 클래스" 층이지 실제 앱 스택이 아니다.
//
// 실행은 run-real-mode.sh가 한다(클래스패스·broker·pause 포함). 직접 돌릴 때의 환경 변수:
//   BOOTSTRAP=localhost:19093 KAFKA_CONTAINER=atlasexp-real143 ARM=before TRIALS=12 PHASES=3 OUT=$HOME/atlas-ev/exp143/out
//   java -cp <driver>:<app classes>:<libs> RealPublisherRepro
import com.atlas.application.config.ReservationEventConfiguration;
import com.atlas.application.service.impl.ReservationEventBrokerPublisher;
import com.atlas.order.dto.response.ReservationWorkflowResponse;
import com.atlas.order.service.ReservationEventPublisher;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.ProducerListener;
import org.springframework.kafka.support.SendResult;
import org.apache.kafka.clients.producer.ProducerRecord;

public final class RealPublisherRepro {
    static final int PARTITIONS = 3;
    static final int BATCH = intEnv("BATCH", 500);
    static final int REPLICAS = intEnv("REPLICAS", 2);
    static final int TRIALS = intEnv("TRIALS", 12);
    static final int PHASES = intEnv("PHASES", 3);
    static final int LOAD_SECONDS = intEnv("LOAD_SECONDS", 50);
    static final int RATE = intEnv("RATE", 20);
    static final int PAUSE_AFTER_S = intEnv("PAUSE_AFTER_S", 10);
    static final int PAUSE_S = intEnv("PAUSE_S", 20);
    /** 쉼표로 준 장애 길이(초). 있으면 단계마다 그 길이를 쓴다(같은 라운드에서 pause 길이 스윕). */
    static final int[] SCHEDULE = schedule();
    static final int PHASES_ACTUAL = SCHEDULE != null ? SCHEDULE.length : PHASES;
    static final String FAULT_MODE = strEnv("FAULT_MODE", "pause");
    static final int DRAIN_S = intEnv("DRAIN_S", 90);
    /**
     * poll: relay처럼 지금 있는 만큼(최대 500) 읽어 보낸다 — 앱의 poll 루프와 같다.
     * full: 500건이 모일 때까지 읽지 않고 모이면 500건을 보낸다 — relay가 밀린 상태의 묶음과 같다.
     * 두 모드 모두 publisher 호출은 같은 클래스·같은 producer 설정이다.
     */
    static final String BATCH_MODE = strEnv("BATCH_MODE", "poll");
    /**
     * claim(=DB 읽기) 지연 주입. `CLAIM_LATENCY_MS=a,b`면 a~b ms를 u^2로 편향해 뽑는다(중앙값 a+0.25(b-a),
     * p95 a+0.9(b-a)). 실제 relay는 cursor 페이지를 PostgreSQL에서 읽는다. `CLAIM_FIXED_MS`가 있으면 고정 지연.
     */
    static final double[] CLAIM_LATENCY = latency();
    static final int CLAIM_FIXED_MS = intEnv("CLAIM_FIXED_MS", -1);
    /**
     * SEND_TRACE=1이면 `KafkaTemplate.send` 호출 간 최대 간격을 시도마다 기록한다. publisher 클래스는 그대로 두고
     * 템플릿만 감싼다. 이 값이 키의 v1·v2가 다른 batch로 갈라지는 데 필요한 간격(초 단위)에 못 미치면
     * 부분 만료 경쟁이 생길 수 없다는 뜻이다.
     */
    static final boolean SEND_TRACE = "1".equals(System.getenv("SEND_TRACE"));
    /** 음성 대조군으로 직접 싣는 역행 키 수(0이면 없음). */
    static final int NEG_KEYS = intEnv("NEG_KEYS", 0);
    static final long POLL_MS = 200;
    static final long LEASE_MS = 30_000;
    static final Duration SEND_TIMEOUT = Duration.ofSeconds(10);
    static final String BOOTSTRAP = strEnv("BOOTSTRAP", "localhost:19093");
    static final String KAFKA_CONTAINER = strEnv("KAFKA_CONTAINER", "atlasexp-real143");
    static final String ARM = strEnv("ARM", "unspecified");
    static final String ROUND = strEnv("ROUND", "");
    static final String RUN_ID = strEnv("RUN_ID", Long.toHexString(System.nanoTime() & 0xff_ffffL));
    static final Path OUT = Path.of(strEnv("OUT", "out"));
    static final UUID ORDER_ID = UUID.fromString("00000000-0000-7000-8000-000000000001");
    static final Instant OCCURRED_AT = Instant.parse("2026-12-01T00:00:00Z");

    record Event(long seq, UUID workflow, int version) {}

    /** publisher가 부르는 send의 호출 간격만 재는 템플릿. 전송 동작은 부모와 같다. */
    static final class TracingTemplate extends KafkaTemplate<String, String> {
        private long lastNanos;
        private volatile long maxGapMs;

        TracingTemplate(DefaultKafkaProducerFactory<String, String> factory) {
            super(factory);
            setProducerListener(new ProducerListener<>() {
            });
        }

        @Override
        public CompletableFuture<SendResult<String, String>> send(ProducerRecord<String, String> record) {
            long now = System.nanoTime();
            long previous = lastNanos;
            lastNanos = now;
            if (previous != 0) maxGapMs = Math.max(maxGapMs, (now - previous) / 1_000_000);
            return super.send(record);
        }

        void resetGap() {
            lastNanos = 0;
            maxGapMs = 0;
        }

        long maxGapMs() {
            return maxGapMs;
        }
    }

    /** 한 시행: 메모리 이벤트 로그, cursor, lease, replica마다 운영 publisher 인스턴스(앱 인스턴스 하나에 대응). */
    static final class Trial {
        final String id, topic;
        final List<Event> log = new ArrayList<>();
        final Map<UUID, Integer> phaseOf = new HashMap<>();
        final List<ReservationEventPublisher> publishers = new ArrayList<>();
        final List<TracingTemplate> templates = new ArrayList<>();
        final List<String> attempts = new ArrayList<>();
        final AtomicBoolean running = new AtomicBoolean(true);
        long cursor;
        long leaseUntil;
        int attemptNo;

        Trial(String id) {
            this.id = id;
            this.topic = "exp143." + RUN_ID + "." + id;
        }

        synchronized void appendRaw(UUID workflow, int version, int phase) {
            log.add(new Event(log.size() + 1, workflow, version));
            phaseOf.put(workflow, phase);
        }

        synchronized void append(UUID workflow, int version, int phase) {
            log.add(new Event(log.size() + 1, workflow, version));
            phaseOf.put(workflow, phase);
        }

        synchronized List<Event> claimAndRead() {
            if (System.nanoTime() < leaseUntil || cursor >= log.size()) return null;
            if (BATCH_MODE.equals("full") && log.size() - cursor < BATCH) return null;
            leaseUntil = System.nanoTime() + LEASE_MS * 1_000_000;
            return new ArrayList<>(log.subList((int) cursor, Math.min(log.size(), (int) cursor + BATCH)));
        }

        synchronized void advance(Event last) {
            cursor = last.seq();
            leaseUntil = 0;
        }

        synchronized void release() {
            leaseUntil = 0;
        }

        synchronized boolean drained() {
            return cursor == log.size();
        }

        /** relay가 아직 보내지 않은 이벤트 수(소비자 lag의 relay 판). */
        synchronized int lag() {
            return (int) (log.size() - cursor);
        }

        synchronized String attempt(int replica, int count, boolean ok, long startedAtMs, long maxSendGapMs) {
            String row = id + "\t" + replica + "\t" + (++attemptNo) + "\t" + count + "\t" + (ok ? "ok" : "failed") + "\t"
                    + startedAtMs + "\t" + (System.currentTimeMillis() - startedAtMs) + "\t" + maxSendGapMs;
            attempts.add(row);
            return row;
        }
    }

    /** 한 replica(= 앱 인스턴스 하나)의 운영 publisher. 수정 전/후 클래스는 run-real-mode.sh의 클래스패스가 고른다. */
    static ReservationEventPublisher publisher(String topic, Trial trial) {
        ReservationEventConfiguration configuration = new ReservationEventConfiguration();
        DefaultKafkaProducerFactory<String, String> factory =
                configuration.reservationEventProducerFactory(BOOTSTRAP, SEND_TIMEOUT);
        KafkaTemplate<String, String> template = SEND_TRACE
                ? new TracingTemplate(factory)
                : configuration.reservationEventKafkaTemplate(factory);
        if (template instanceof TracingTemplate tracing) trial.templates.add(tracing);
        return new ReservationEventBrokerPublisher(template, topic, SEND_TIMEOUT);
    }

    static List<ReservationWorkflowResponse.ReservationEvent> toEvents(List<Event> batch) {
        List<ReservationWorkflowResponse.ReservationEvent> events = new ArrayList<>(batch.size());
        for (Event e : batch) {
            events.add(new ReservationWorkflowResponse.ReservationEvent(e.seq(), 0L, e.workflow(), ORDER_ID,
                    e.version(), "RESERVATION_CREATED", null, OCCURRED_AT));
        }
        return events;
    }

    static void relay(Trial trial, int replica) {
        try {
            Thread.sleep((replica * POLL_MS / 2) % POLL_MS);
            while (trial.running.get()) {
                Thread.sleep(POLL_MS);
                List<Event> batch;
                while (trial.running.get() && (batch = trial.claimAndRead()) != null) {
                    long startedAtMs = System.currentTimeMillis();
                    boolean ok;
                    TracingTemplate tracing = null;
                    if (!trial.templates.isEmpty()) {
                        tracing = trial.templates.get(replica);
                        tracing.resetGap();
                    }
                    try {
                        trial.publishers.get(replica).publish(toEvents(batch));
                        ok = true;
                    } catch (RuntimeException failure) {
                        ok = false;
                    }
                    trial.attempt(replica, batch.size(), ok, startedAtMs,
                            tracing == null ? -1 : tracing.maxGapMs());
                    if (!ok) {
                        trial.release();
                        break;
                    }
                    trial.advance(batch.get(batch.size() - 1));
                    if (batch.size() < BATCH) break;
                }
            }
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        }
    }

    static void docker(String verb) throws IOException, InterruptedException {
        new ProcessBuilder("docker", verb, KAFKA_CONTAINER).inheritIO().start().waitFor();
    }

    public static void main(String[] args) throws Exception {
        Files.createDirectories(OUT);
        List<Trial> trials = new ArrayList<>();
        for (int i = 0; i < TRIALS; i++) trials.add(new Trial("trial" + (i + 1)));
        System.out.println("arm=" + ARM + " run=" + RUN_ID + " clients="
                + org.apache.kafka.common.utils.AppInfoParser.getVersion() + " publisher=" + armIdentity() + " trials=" + TRIALS + " phases=" + PHASES_ACTUAL
                + " batch=" + BATCH + " replicas=" + REPLICAS + " rate=" + RATE + "/s fault=" + FAULT_MODE + " schedule="
                + java.util.Arrays.toString(SCHEDULE != null ? SCHEDULE : new int[] {PAUSE_S})
                + " claimLatency=" + (CLAIM_FIXED_MS >= 0 ? CLAIM_FIXED_MS + "ms fixed"
                        : CLAIM_LATENCY == null ? "none"
                                : CLAIM_LATENCY[0] + "~" + CLAIM_LATENCY[1] + "ms u^2"));
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", BOOTSTRAP))) {
            List<NewTopic> topics = new ArrayList<>();
            for (Trial t : trials) topics.add(new NewTopic(t.topic, PARTITIONS, (short) 1));
            admin.createTopics(topics).all().get(60, java.util.concurrent.TimeUnit.SECONDS);
        }
        for (Trial t : trials) {
            for (int r = 0; r < REPLICAS; r++) {
                t.publishers.add(publisher(t.topic, t));
                int replica = r;
                Thread thread = new Thread(() -> relay(t, replica), "relay-" + t.id + "-" + r);
                thread.setDaemon(true);
                thread.start();
            }
        }
        List<String> drains = new ArrayList<>();
        long[] pauseAtMs = new long[PHASES_ACTUAL + 1];
        long[] unpauseAtMs = new long[PHASES_ACTUAL + 1];
        long[] maxLag = new long[PHASES_ACTUAL + 1];
        String load1Start = load1();
        for (int phase = 1; phase <= PHASES_ACTUAL; phase++) {
            long begin = System.nanoTime();
            int faultSeconds = SCHEDULE != null ? SCHEDULE[phase - 1] : PAUSE_S;
            final int faultPhase = phase;
            Thread fault = new Thread(() -> {
                try {
                    Thread.sleep(PAUSE_AFTER_S * 1_000L);
                    if (FAULT_MODE.equals("kill")) {
                        pauseAtMs[faultPhase] = System.currentTimeMillis();
                        docker("kill");
                        Thread.sleep(faultSeconds * 1_000L);
                        docker("start");
                        awaitBroker();
                    } else {
                        pauseAtMs[faultPhase] = System.currentTimeMillis();
                        docker("pause");
                        Thread.sleep(faultSeconds * 1_000L);
                        docker("unpause");
                    }
                    unpauseAtMs[faultPhase] = System.currentTimeMillis();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, "fault");
            fault.start();
            Map<Integer, List<Object[]>> due = new HashMap<>();
            long ticks = LOAD_SECONDS * RATE;
            for (long tick = 0; tick < ticks + RATE; tick++) {
                long wait = begin + tick * (1_000_000_000L / RATE) - System.nanoTime();
                if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
                for (Trial t : trials) {
                    if (tick < ticks) {
                        UUID workflow = UUID.randomUUID();
                        t.append(workflow, 1, phase);
                        due.computeIfAbsent((int) tick + RATE, k -> new ArrayList<>()).add(new Object[] {t, workflow});
                    }
                }
                for (Object[] entry : due.getOrDefault((int) tick, List.of())) {
                    ((Trial) entry[0]).append((UUID) entry[1], 2, phase);
                }
                for (Trial t : trials) maxLag[phase] = Math.max(maxLag[phase], t.lag());
            }
            fault.join();
            long deadline = System.nanoTime() + Duration.ofSeconds(DRAIN_S).toNanos();
            while (System.nanoTime() < deadline && !trials.stream().allMatch(Trial::drained)) Thread.sleep(500);
            long undrained = trials.stream().filter(t -> !t.drained()).count();
            drains.add("phase=" + phase + " undrained=" + undrained);
            System.out.println("phase " + phase + " load done, undrained trials=" + undrained
                    + ", load1=" + load1());
            System.out.println("phase " + phase + " fault=" + (SCHEDULE != null ? SCHEDULE[phase - 1] : PAUSE_S) + "s "
                    + FAULT_MODE + " load1=" + load1());
            if (phase < PHASES_ACTUAL) Thread.sleep(10_000);
        }
        trials.forEach(t -> t.running.set(false));
        if (NEG_KEYS > 0) injectReversed(trials);

        Map<String, List<int[]>> steps = new TreeMap<>();
        Map<String, String> stepConditions = new HashMap<>();
        List<String> draws = new ArrayList<>();
        for (Trial t : trials) {
            int[][] result = audit(t, draws);
            for (int phase = 1; phase <= PHASES_ACTUAL; phase++) {
                int[] step = new int[] {phase, result[phase][1], result[phase][2], result[phase][3], result[phase][4]};
                stepConditions.put(t.id + "\t" + phase, conditionOf(phase));
                steps.computeIfAbsent(t.id, k -> new ArrayList<>()).add(step);
            }
        }
        StringBuilder table = new StringBuilder("trial\tphase\tcondition\tviolations\tduplicates\tlost\tevents\tpassed\n");
        int totalSteps = 0, violatingSteps = 0, violations = 0;
        for (Map.Entry<String, List<int[]>> entry : steps.entrySet()) {
            for (int[] step : entry.getValue()) {
                boolean passed = step[1] == 0 && step[3] == 0;
                totalSteps++;
                if (step[1] > 0) {
                    violatingSteps++;
                    violations += step[1];
                }
                table.append(entry.getKey()).append('\t').append(step[0]).append('\t')
                        .append(stepConditions.getOrDefault(entry.getKey() + "\t" + step[0], "?"))
                        .append('\t').append(step[1]).append('\t')
                        .append(step[2]).append('\t').append(step[3]).append('\t').append(step[4]).append('\t')
                        .append(passed ? "true" : "false").append('\n');
            }
        }
        Files.writeString(OUT.resolve("steps-" + ARM + ".tsv"), table.toString(), StandardCharsets.UTF_8);
        StringBuilder attempts =
                new StringBuilder("trial\treplica\tattempt\tcount\tresult\tstarted_at_ms\tduration_ms\tmax_send_gap_ms\n");
        for (Trial t : trials) for (String row : t.attempts) attempts.append(row).append('\n');
        Files.writeString(OUT.resolve("attempts-" + ARM + ".tsv"), attempts.toString(), StandardCharsets.UTF_8);
        if (!draws.isEmpty()) Files.writeString(OUT.resolve("draws-" + ARM + ".txt"), String.join("\n", draws) + "\n");
        Files.writeString(OUT.resolve("summary-" + ARM + ".txt"),
                "arm=" + ARM + " publisher=" + armIdentity() + "\nsteps=" + totalSteps + " violating_steps="
                        + violatingSteps + " violations=" + violations + "\n" + String.join("\n", drains) + "\n",
                StandardCharsets.UTF_8);
        writeRunJson(steps, stepConditions, totalSteps, violatingSteps, violations, pauseAtMs, unpauseAtMs, maxLag,
                load1Start, load1());
        System.out.println("arm=" + ARM + " steps=" + totalSteps + " violating_steps=" + violatingSteps
                + " violations=" + violations + " draws=" + draws.size());
        System.out.println(String.join("\n", drains));
        System.exit(0);
    }

    /**
     * 실행 조건, 단계별 값, pause 구간 시각, 단계별 relay lag 최대를 `run-<arm>.json` 한 파일로 남긴다.
     * 원자료 TSV를 대체하지 않고, 실행 출력과 조건을 한 곳에서 기계적으로 대조하기 위한 작은 요약이다.
     */
    static void writeRunJson(Map<String, List<int[]>> steps, Map<String, String> stepConditions, int totalSteps,
            int violatingSteps, int violations, long[] pauseAtMs, long[] unpauseAtMs, long[] maxLag,
            String load1Start, String load1End) throws IOException {
        StringBuilder json = new StringBuilder("{\n");
        json.append("  \"arm\": \"").append(jsonEscape(ARM)).append("\",\n");
        json.append("  \"round\": \"").append(jsonEscape(ROUND)).append("\",\n");
        json.append("  \"run_id\": \"").append(jsonEscape(RUN_ID)).append("\",\n");
        json.append("  \"clients\": \"").append(org.apache.kafka.common.utils.AppInfoParser.getVersion()).append("\",\n");
        json.append("  \"publisher\": \"").append(jsonEscape(armIdentity())).append("\",\n");
        json.append("  \"conditions\": {\"batch\": ").append(BATCH).append(", \"replicas\": ").append(REPLICAS)
                .append(", \"partitions\": ").append(PARTITIONS).append(", \"rate_per_s\": ").append(RATE)
                .append(", \"load_seconds\": ").append(LOAD_SECONDS).append(", \"pause_after_s\": ")
                .append(PAUSE_AFTER_S).append(", \"fault\": \"").append(jsonEscape(FAULT_MODE))
                .append("\", \"schedule_s\": [");
        for (int phase = 1; phase <= PHASES_ACTUAL; phase++) {
            if (phase > 1) json.append(", ");
            json.append(SCHEDULE != null ? SCHEDULE[phase - 1] : PAUSE_S);
        }
        json.append("]},\n");
        json.append("  \"load1_start\": \"").append(jsonEscape(load1Start)).append("\",\n");
        json.append("  \"load1_end\": \"").append(jsonEscape(load1End)).append("\",\n");
        json.append("  \"phases\": [\n");
        for (int phase = 1; phase <= PHASES_ACTUAL; phase++) {
            if (phase > 1) json.append(",\n");
            json.append("    {\"phase\": ").append(phase).append(", \"condition\": \"")
                    .append(jsonEscape(conditionOf(phase))).append("\", \"pause_at_ms\": ").append(pauseAtMs[phase])
                    .append(", \"unpause_at_ms\": ").append(unpauseAtMs[phase]).append(", \"pause_ms\": ")
                    .append(Math.max(0, unpauseAtMs[phase] - pauseAtMs[phase])).append(", \"max_relay_lag_events\": ")
                    .append(maxLag[phase]).append('}');
        }
        json.append("\n  ],\n  \"steps\": [\n");
        boolean first = true;
        for (Map.Entry<String, List<int[]>> entry : steps.entrySet()) {
            for (int[] step : entry.getValue()) {
                if (!first) json.append(",\n");
                first = false;
                json.append("    {\"trial\": \"").append(jsonEscape(entry.getKey())).append("\", \"phase\": ")
                        .append(step[0]).append(", \"condition\": \"")
                        .append(jsonEscape(stepConditions.getOrDefault(entry.getKey() + "\t" + step[0], "?")))
                        .append("\", \"violations\": ").append(step[1]).append(", \"duplicates\": ").append(step[2])
                        .append(", \"lost\": ").append(step[3]).append(", \"events\": ").append(step[4])
                        .append(", \"passed\": ").append(step[1] == 0 && step[3] == 0).append('}');
            }
        }
        json.append("\n  ],\n  \"totals\": {\"steps\": ").append(totalSteps).append(", \"violating_steps\": ")
                .append(violatingSteps).append(", \"violations\": ").append(violations).append("}\n}\n");
        Files.writeString(OUT.resolve("run-" + ARM + ".json"), json.toString(), StandardCharsets.UTF_8);
    }

    static String jsonEscape(String text) {
        return text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    /** 어느 클래스가 실제로 로드됐는지: 수정 후에만 CHUNK_BYTES 상수가 있다. */
    static String armIdentity() {
        boolean chunk = java.util.Arrays.stream(ReservationEventBrokerPublisher.class.getDeclaredFields())
                .anyMatch(f -> f.getName().equals("CHUNK_BYTES"));
        Map<String, Object> probe = new LinkedHashMap<>();
        DefaultKafkaProducerFactory<String, String> factory =
                new ReservationEventConfiguration().reservationEventProducerFactory(BOOTSTRAP, SEND_TIMEOUT);
        try {
            probe.put("batch.size", factory.getConfigurationProperties().get("batch.size"));
            probe.put("linger.ms", factory.getConfigurationProperties().get("linger.ms"));
        } finally {
            factory.destroy();
        }
        return "CHUNK_BYTES=" + chunk + " producer=" + probe;
    }

    /**
     * 토픽을 파티션·offset 순서로 읽어 단계마다 {단계, 첫 전달 위반 수, 중복 수, 누락 수, 이벤트 수}를 센다.
     * 위반이 있는 단계는 draws에 파티션별 eventSeq 오름차순 구간과 위반 키의 기록 순서를 남긴다.
     */
    static int[][] audit(Trial trial, List<String> draws) {
        Map<TopicPartition, List<ConsumerRecord<String, String>>> byPartition = new HashMap<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, BOOTSTRAP, ConsumerConfig.GROUP_ID_CONFIG, "audit-" + trial.id,
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false, ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class))) {
            List<TopicPartition> partitions = new ArrayList<>();
            for (int p = 0; p < PARTITIONS; p++) partitions.add(new TopicPartition(trial.topic, p));
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> ends = consumer.endOffsets(partitions);
            while (partitions.stream().anyMatch(p -> consumer.position(p) < ends.get(p))) {
                for (ConsumerRecord<String, String> r : consumer.poll(Duration.ofMillis(500))) {
                    byPartition.computeIfAbsent(new TopicPartition(r.topic(), r.partition()), k -> new ArrayList<>())
                            .add(r);
                }
            }
        }
        int[] copies = new int[PHASES_ACTUAL + 1];
        int[] duplicates = new int[PHASES_ACTUAL + 1];
        Map<String, List<Integer>> perKey = new LinkedHashMap<>();
        Map<String, List<String>> keyRecords = new HashMap<>();
        Set<String> seen = new HashSet<>();
        TreeMap<Integer, List<long[]>> runs = new TreeMap<>();
        for (int partition = 0; partition < PARTITIONS; partition++) {
            List<ConsumerRecord<String, String>> records =
                    byPartition.getOrDefault(new TopicPartition(trial.topic, partition), List.of());
            long previousSeq = Long.MIN_VALUE;
            for (ConsumerRecord<String, String> r : records) {
                int version = Integer.parseInt(r.value().replaceAll(".*\"aggregateVersion\":(\\d+).*", "$1"));
                long eventSeq = Long.parseLong(r.value().replaceAll(".*\"eventSeq\":(\\d+).*", "$1"));
                perKey.computeIfAbsent(r.key(), k -> new ArrayList<>()).add(version);
                String phase = String.valueOf(trial.phaseOf.get(UUID.fromString(r.key())));
                keyRecords.computeIfAbsent(r.key(), k -> new ArrayList<>()).add("p" + partition + "@" + r.offset()
                        + " seq=" + eventSeq + " v=" + version + " (step " + phase + ")");
                int step = Integer.parseInt(phase);
                copies[step]++;
                if (!seen.add(r.key() + ":" + version)) duplicates[step]++;
                if (eventSeq <= previousSeq) runs.computeIfAbsent(partition, k -> new ArrayList<>()).add(
                        new long[] {r.offset(), previousSeq, eventSeq});
                previousSeq = eventSeq;
            }
        }
        int[][] result = new int[PHASES_ACTUAL + 1][5];
        for (Map.Entry<String, List<Integer>> entry : perKey.entrySet()) {
            Set<Integer> first = new HashSet<>();
            int highest = 0;
            for (int version : entry.getValue()) {
                if (first.add(version)) {
                    int phase = trial.phaseOf.get(UUID.fromString(entry.getKey()));
                    if (version <= highest) {
                        result[phase][1]++;
                        if (result[phase][1] == 1) {
                            draws.add("draw " + trial.id + " step " + phase + " key " + entry.getKey()
                                    + "\n  delivery order: " + String.join(" -> ", keyRecords.get(entry.getKey())));
                        }
                    }
                    highest = Math.max(highest, version);
                }
            }
        }
        for (int phase = 1; phase <= PHASES_ACTUAL; phase++) {
            result[phase][0] = phase;
            result[phase][2] = duplicates[phase];
            result[phase][4] = copies[phase];
        }
        Set<String> expected = new HashSet<>();
        for (Event e : trial.log) expected.add(e.workflow() + ":" + e.version());
        expected.removeAll(seen);
        for (String lost : expected) {
            Integer lostPhase = trial.phaseOf.get(UUID.fromString(lost.split(":")[0]));
            if (lostPhase == null || lostPhase < 1 || lostPhase > PHASES_ACTUAL) {
                System.err.println("lost event outside phases: " + lost + " phase=" + lostPhase);
                continue;
            }
            result[lostPhase][3]++;
        }
        int totalViolations = 0;
        for (int phase = 1; phase <= PHASES_ACTUAL; phase++) totalViolations += result[phase][1];
        if (totalViolations > 0) {
            StringBuilder draw = new StringBuilder("partition eventSeq decreases (" + trial.id + "):\n");
            runs.forEach((partition, list) -> {
                draw.append("  p").append(partition).append(" decreases=").append(list.size());
                for (long[] run : list) draw.append(" offset=").append(run[0]).append(" ").append(run[1]).append("->")
                        .append(run[2]);
                draw.append('\n');
            });
            draws.add(draw.toString());
        }
        return result;
    }

    static String load1() throws IOException, InterruptedException {
        Process process = new ProcessBuilder("sh", "-c", "sysctl -n vm.loadavg").start();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        process.waitFor();
        return out.replaceAll("^\\{ *", "").replaceAll(" *}$", "");
    }

    /**
     * 음성 대조군: 토픽에 v2 다음 v1을 직접 실어 감사가 알려진 역행을 세는지 확인한다. 메모리 로그에도 같은 순서로
     * 넣어 누락으로 세지 않게 한다. 이 시행의 마지막 단계에 NEG_KEYS건의 위반이 잡혀야 한다.
     */
    static void injectReversed(List<Trial> trials) throws Exception {
        Map<String, Object> config = new HashMap<>();
        config.put("bootstrap.servers", BOOTSTRAP);
        config.put("key.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        config.put("value.serializer", "org.apache.kafka.common.serialization.StringSerializer");
        config.put("acks", "all");
        try (org.apache.kafka.clients.producer.KafkaProducer<String, String> producer =
                new org.apache.kafka.clients.producer.KafkaProducer<>(config)) {
            for (Trial t : trials) {
                for (int i = 0; i < NEG_KEYS; i++) {
                    UUID workflow = UUID.randomUUID();
                    for (int version : new int[] {2, 1}) {
                        t.appendRaw(workflow, version, PHASES_ACTUAL);
                        producer.send(new org.apache.kafka.clients.producer.ProducerRecord<>(t.topic,
                                workflow.toString(), "{\"eventSeq\":" + (t.log.size()) + ",\"workflowId\":\"" + workflow
                                        + "\",\"aggregateVersion\":" + version + "}"));
                    }
                }
                producer.flush();
            }
        }
    }

    /** step 번호(1부터)의 장애 조건 이름: pause20 / kill20. */
    static String conditionOf(int phase) {
        int seconds = SCHEDULE != null ? SCHEDULE[phase - 1] : PAUSE_S;
        return FAULT_MODE + seconds;
    }

    static double[] latency() {
        String text = System.getenv("CLAIM_LATENCY_MS");
        if (text == null || text.isBlank()) return null;
        String[] parts = text.split(",");
        return new double[] {Double.parseDouble(parts[0].trim()),
                Double.parseDouble(parts.length > 1 ? parts[1].trim() : parts[0].trim())};
    }

    /** 한 claim의 지연(ms). 고정값이 있으면 고정, 아니면 u^2 편향 구간 표본. */
    static long claimLatencyMs() {
        if (CLAIM_FIXED_MS >= 0) return CLAIM_FIXED_MS;
        if (CLAIM_LATENCY == null) return 0;
        double u = Math.random();
        return Math.round(CLAIM_LATENCY[0] + (CLAIM_LATENCY[1] - CLAIM_LATENCY[0]) * u * u);
    }

    static int[] schedule() {
        String text = System.getenv("PAUSE_SCHEDULE");
        if (text == null || text.isBlank()) return null;
        String[] parts = text.split(",");
        int[] values = new int[parts.length];
        for (int i = 0; i < parts.length; i++) values[i] = Integer.parseInt(parts[i].trim());
        return values;
    }

    /** docker kill 뒤 재기동이 끝나 다음 단계를 시작할 수 있을 때까지 기다린다. */
    static void awaitBroker() throws Exception {
        for (int attempt = 0; attempt < 60; attempt++) {
            try (Admin admin = Admin.create(Map.of("bootstrap.servers", BOOTSTRAP))) {
                admin.listTopics().names().get(2, java.util.concurrent.TimeUnit.SECONDS);
                return;
            } catch (Exception notReady) {
                Thread.sleep(1_000);
            }
        }
    }

    static String strEnv(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    static int intEnv(String name, int fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : Integer.parseInt(value);
    }
}
