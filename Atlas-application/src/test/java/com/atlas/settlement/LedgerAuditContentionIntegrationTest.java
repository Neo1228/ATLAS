package com.atlas.settlement;

import static com.atlas.settlement.LedgerAuditDataset.SECOND;
import static com.atlas.settlement.LedgerAuditDataset.SEED;
import static com.atlas.settlement.LedgerAuditNode.JSON;
import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.settlement.LedgerAuditClient.Group;
import com.atlas.settlement.LedgerAuditDataset.Job;
import com.atlas.settlement.dto.response.LedgerAuditResponse.Finding;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** EXP-228. 일반 회귀는 단일 연결 정답 대조까지만 실행한다. 이 시험은 전용 자원과 빈 출력 경로가 필요하다. */
@EnabledIfEnvironmentVariable(named = "ATLAS_AUDIT_1343_OUT", matches = ".+")
class LedgerAuditContentionIntegrationTest {
    private static final List<Integer> SIZES = List.of(22_000, 222_000, 1_000_000);
    private static final List<Integer> COUNTS = List.of(1, 2, 4);
    private final List<Map<String, Object>> runs = new ArrayList<>();
    private final Map<String, Object> manifest = new LinkedHashMap<>();
    private final Map<String, Object> statistics = new LinkedHashMap<>();
    private Path out;
    private String mode;

    @Test
    void compareFinalizationWithUnchangedLedgerChecks() throws Exception {
        mode = System.getenv("ATLAS_AUDIT_1343_MODE");
        assertThat(mode).isIn("smoke", "matrix", "recovery", "alternatives");
        Path root = Path.of(System.getProperty("atlas.audit.test.root")).toRealPath();
        Path allowed = root.resolve(".local/out/issue-1343");
        out = Path.of(System.getenv("ATLAS_AUDIT_1343_OUT")).normalize();
        assertThat(out.isAbsolute() && out.startsWith(allowed)).isTrue();
        assertThat(out.getFileName().toString()).isEqualTo(mode);
        for (Path parent = out; !parent.equals(root); parent = parent.getParent()) {
            assertThat(Files.isSymbolicLink(parent)).isFalse();
        }
        Files.createDirectories(out);
        try (var contents = Files.list(out)) {
            assertThat(contents.toList()).isEmpty();
        }
        manifest.put("mode", mode);
        manifest.put("seed", SEED);
        manifest.put("sha", git(root, "rev-parse", "HEAD"));
        manifest.put("clean", git(root, "status", "--porcelain").isBlank());
        manifest.put("java", System.getProperty("java.runtime.version"));
        manifest.put("zone", System.getProperty("user.timezone"));
        manifest.put("host", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        manifest.put("sql", LedgerAuditDataset.hash(LedgerAuditOracle.resource(LedgerAuditOracle.RESOURCE)));
        manifest.put("oracle", LedgerAuditDataset.hash(LedgerAuditOracle.resource(LedgerAuditOracle.ROOT + "expected-vectors.csv")));
        manifest.put("currency", "KRW");
        manifest.put("feeBps", 1000);
        manifest.put("reserveBps", 1000);
        manifest.put("started", Instant.now().toString());
        manifest.put("runs", runs);
        manifest.put("complete", false);
        append("vectors.csv", "run,node,round,check,violations");
        save();
        try {
            switch (mode) {
                case "smoke" -> smoke();
                case "matrix" -> matrix();
                case "recovery" -> recovery();
                case "alternatives" -> alternatives();
                default -> throw new IllegalArgumentException(mode);
            }
            manifest.put("complete", true);
        } finally {
            manifest.put("ended", Instant.now().toString());
            save();
        }
    }

    private void smoke() throws Exception {
        var input = new LedgerAuditDataset(SEED, 1000, 2, 0, 1, false);
        try (var db = new LedgerAuditDatabase(input, false)) {
            var jdbc = db.copy();
            var evidence = register("smoke", input, 1, "B", 0, 0, db);
            try (var group = new Group()) {
                var node = launch(db, jdbc, group, "smoke", 0, true, true, false, false, 60_000, 3_600_000);
                assertThat(node.ready.path("snapshot").path("last").asLong()).isZero();
                for (int repeat = 0; repeat < 2; repeat++) {
                    assertThat(node.refresh(System.nanoTime())).isTrue();
                    collect("smoke", group, jdbc, 0, System.nanoTime() + 35 * SECOND, true);
                    check(node.scrape(), "clean");
                }
                measure("smoke", "B", group, input, jdbc, evidence, false);
                check(node.scrape(), "clean");
                LedgerAuditOracle.commitMismatch(jdbc);
                for (int repeat = 0; repeat < 2; repeat++) {
                    node.refresh(System.nanoTime());
                    collect("smoke", group, jdbc, 0, System.nanoTime() + 35 * SECOND, true);
                    check(node.scrape(), "committed");
                }
                raw(jdbc, "committed");
            }
            db.plans(out.resolve("plans/smoke"));
            evidence.put("verified", true);
        }
    }

    private void requireSmoke() throws IOException {
        var smoke = JSON.readTree(Files.readString(out.resolveSibling("smoke").resolve("manifest.json")));
        assertThat(smoke.path("complete").asBoolean()).isTrue();
        for (String field : List.of("sha", "java", "sql", "oracle")) {
            assertThat(smoke.path(field).asString()).isEqualTo(manifest.get(field));
        }
        assertThat(smoke.path("clean").asBoolean()).isTrue();
        assertThat(manifest.get("clean")).isEqualTo(true);
    }

    private void matrix() throws Exception {
        requireSmoke();
        assertThat(System.getenv("ATLAS_AUDIT_1343_DEDICATED")).as("전용 DB 4 CPU·6 GiB 및 디스크 여유").isEqualTo("1");
        int rate = 40;
        for (int size : SIZES) {
            for (int count : COUNTS) {
                int pilotRate = 40;
                boolean stable;
                do {
                    var dataset = new LedgerAuditDataset(SEED, size, pilotRate, 30, 65, false);
                    try (var db = new LedgerAuditDatabase(dataset, true)) {
                        String id = "pilot-" + size + "-" + count + "-" + pilotRate;
                        stable = trial(id, dataset, count, "pilot", 0, 0, db);
                        if (stable && count == 1) db.plans(out.resolve("plans/" + size));
                    }
                    if (!stable) pilotRate -= 4;
                } while (!stable && pilotRate >= 4);
                if (!stable) throw new IllegalStateException("예비 시험에서도 확정 실패: " + size + "/" + count);
                if (count == 1) rate = Math.min(rate, pilotRate);
            }
        }
        rate = rate * 3 / 10 * 2;
        manifest.put("rate", rate);
        save();
        for (int size : SIZES) {
            for (int count : COUNTS) {
                String cell = size + "-" + count;
                var aa = new LedgerAuditDataset(SEED, size, rate, 30, 65, false);
                try (var db = new LedgerAuditDatabase(aa, true)) {
                    trial(cell + "-raw", aa, count, "raw", 0, 0, db);
                    trial(cell + "-probed", aa, count, "probed", 0, 0, db);
                }
                int pairs = 6;
                for (int pair = 1; pair <= pairs; pair++) {
                    var dataset = new LedgerAuditDataset(SEED + pair, size, rate, 30, 65, false);
                    for (int repetition = 1; repetition <= 4; repetition++) {
                        try (var db = new LedgerAuditDatabase(dataset, true)) {
                            for (String arm : pair % 2 == 1 ? List.of("A", "B") : List.of("B", "A")) {
                                String name = cell + "-" + pair + "-" + repetition + "-" + arm;
                                trial(name, dataset, count, arm, pair, repetition, db);
                            }
                        }
                    }
                    if (pair == 1) {
                        long shortest = runs.stream().filter(row -> cell.equals(row.get("cell")) && "B".equals(row.get("arm")))
                                .mapToLong(row -> ((Number) row.getOrDefault("overlap", 0)).longValue()).min().orElse(0);
                        if (shortest > 0) {
                            int required = (int) Math.ceil(1000.0 * SECOND / (rate * 2.0 * shortest));
                            pairs = Math.max(6, Math.min(24, (int) (6 * Math.ceil(required / 6.0))));
                        }
                        manifest.put("pairs-" + cell, pairs);
                        save();
                    }
                }
            }
        }
    }

    private boolean trial(String name, LedgerAuditDataset input, int count, String arm, int pair, int repetition,
            LedgerAuditDatabase db) throws Exception {
        var record = register(name, input, count, arm, pair, repetition, db);
        JdbcTemplate jdbc = db.copy();
        raw(jdbc, "clean");
        boolean scheduled = Set.of("C", "sync", "skew").contains(arm);
        boolean enabled = scheduled || "B".equals(arm);
        try (var group = new Group()) {
            for (int node = 0; node < count; node++) {
                long delay = 60_000L + ("C".equals(arm) ? node * 60_000L / count : 0);
                launch(db, jdbc, group, name, node, enabled, !"raw".equals(arm),
                        scheduled, "skew".equals(arm), delay, 60_000);
            }
            assertThat(group.nodes.stream().map(node -> node.ready.path("pid").asLong()).distinct().count()).isEqualTo(count);
            boolean verified = measure(name, arm, group, input, jdbc, record, scheduled);
            record.put("verified", verified);
            save();
            return verified;
        }
    }

    private boolean measure(String name, String arm, Group group, LedgerAuditDataset data, JdbcTemplate jdbc,
            Map<String, Object> record, boolean scheduled) throws Exception {
        var nodes = group.nodes;
        if (data.warm > 0) {
            long warmStart = System.nanoTime() + SECOND;
            emit(nodes, data.jobs.subList(0, data.warm), warmStart);
            collect(name, group, jdbc, warmStart, warmStart + (10 + data.warm / data.rate) * SECOND, true);
        }
        long initial = data.journals(jdbc);
        record.put("initial", initial);
        if (initial != data.input.journalCount()) {
            record.put("error", "예열 미완료");
            return false;
        }
        var before = LedgerAuditDatabase.stats(jdbc);
        boolean small = data.jobs.size() == 2;
        long origin = System.nanoTime() + 2 * SECOND;
        long zero = origin + (small ? 0 : 5 * SECOND);
        long end = origin + (data.jobs.size() - data.warm) * SECOND / data.rate;
        long cutoff = end + (small ? 10 : 30) * SECOND;
        record.put("nodes", nodes.stream().map(LedgerAuditClient::identity).toList());
        record.put("zero", zero);
        record.put("cutoff", cutoff);
        record.put("started", Instant.now().toString());
        emit(nodes, data.jobs.subList(data.warm, data.jobs.size()), origin - data.warm * SECOND / data.rate);
        if (!scheduled) {
            for (var node : nodes) assertThat(node.refresh(zero)).isTrue();
        }
        var events = collect(name, group, jdbc, zero, cutoff, small);
        var after = LedgerAuditDatabase.stats(jdbc);
        statistics.put(name, Map.of("before", before, "after", after));
        List<Boolean> checks = data.verify(jdbc);
        long verifiedAt = System.nanoTime();
        long journals = data.journals(jdbc);
        record.put("final", journals);
        record.put("verifiedAt", verifiedAt);
        record.put("failedSeq", data.jobs.stream().map(Job::seq).filter(seq -> !checks.get(seq)).toList());
        var audits = events.stream().filter(row -> "audit".equals(row.path("type").asString())).toList();
        if (!audits.isEmpty()) {
            long first = audits.stream().mapToLong(row -> row.path("queries").path(0).path("start").asLong()
                    - row.path("zero").asLong()).min().orElse(0);
            long last = audits.stream().mapToLong(row -> row.path("end").asLong() - row.path("zero").asLong()).max().orElse(0);
            record.put("overlap", last - first);
        }
        raw(jdbc, "clean");
        var completed = events.stream().filter(row -> "transaction".equals(row.path("type").asString())).toList();
        boolean ok = checks.stream().allMatch(Boolean::booleanValue)
                && journals == initial + data.jobs.size() - data.warm && completed.size() == data.jobs.size() - data.warm
                && completed.stream().allMatch(event -> event.path("error").asString().isEmpty()
                   && ("raw".equals(arm) || event.path("commits").asInt() == 1)
                   && event.path("response").asLong() <= event.path("zero").asLong() + cutoff - zero);
        if (small) assertThat(ok).as("매입·환불 확정 및 재고·분개 대조").isTrue();
        return ok;
    }

    private static void emit(List<LedgerAuditClient> nodes, List<Job> jobs, long base) throws Exception {
        for (var node : nodes) {
            node.start(base, jobs.stream().filter(job -> job.seq() / 2 % nodes.size() == node.number).toList());
        }
    }

    private LedgerAuditClient launch(LedgerAuditDatabase db, JdbcTemplate jdbc, Group group, String name, int number,
            boolean enabled, boolean measured, boolean scheduled, boolean checkpoint, long delay, long interval)
            throws Exception {
        var settings = db.settings(jdbc, enabled, measured, scheduled, checkpoint, delay, interval);
        var client = new LedgerAuditClient(number, settings, out.resolve(name + "-" + number + ".log"));
        group.nodes.add(client);
        return client;
    }

    private List<JsonNode> collect(String name, Group group, JdbcTemplate jdbc, long zero, long cutoff,
            boolean finishEarly) throws Exception {
        var results = new ArrayList<JsonNode>();
        do {
            boolean busy = false;
            for (var client : group.nodes) {
                var sample = client.scrape();
                busy |= sample.path("running").asInt() > 0;
                for (var item : sample.path("events")) {
                    var row = item.deepCopy();
                    var object = (ObjectNode) row;
                    object.put("run", name);
                    object.put("node", client.number);
                    object.put("zero", client.adjusted(zero));
                    String type = object.path("type").asString();
                    String target = "transaction".equals(type) ? "transactions.jsonl" : "audit.jsonl";
                    append(target, JSON.writeValueAsString(object));
                    if ("audit".equals(type)) {
                        for (String key : object.path("vector").propertyNames()) {
                            append("vectors.csv", name + "," + client.number + "," + object.path("round").asInt()
                                    + "," + key + "," + object.path("vector").path(key).asLong());
                        }
                    }
                    if ("paused".equals(type)) return List.of(object);
                    results.add(object);
                }
                ((ObjectNode) sample).remove("events");
                append("samples.jsonl", JSON.writeValueAsString(Map.of(
                        "run", name, "node", client.number, "zero", client.adjusted(zero), "sample", sample)));
            }
            if (finishEarly && !busy) return results;
            append("waits.jsonl", JSON.writeValueAsString(Map.of("run", name, "time", System.nanoTime(),
                    "waits", jdbc.queryForList("""
                            SELECT coalesce(wait_event_type, 'CPU') AS type, wait_event, count(*) AS active
                            FROM pg_stat_activity WHERE datname = current_database() AND state = 'active'
                                AND pid <> pg_backend_pid() GROUP BY wait_event_type, wait_event
                            """))));
            if (System.nanoTime() >= cutoff) break;
            TimeUnit.MILLISECONDS.sleep(250);
        } while (true);
        if (finishEarly) throw new IllegalStateException("자식 JVM의 기한 내 응답 누락: " + name);
        return results;
    }

    private Map<String, Object> register(String name, LedgerAuditDataset input, int count, String arm, int pair,
            int repetition, LedgerAuditDatabase db) throws IOException {
        var row = new LinkedHashMap<String, Object>();
        row.put("name", name);
        row.put("cell", input.input.journalCount() + "-" + count);
        row.put("count", count);
        row.put("arm", arm);
        row.put("pair", pair);
        row.put("repeat", repetition);
        row.put("dataset", input.input);
        row.put("db", db.facts);
        row.put("rate", input.rate);
        row.put("warm", input.warm);
        row.put("jobs", input.jobs.size());
        row.put("verified", false);
        runs.add(row);
        append("inputs.sha256", input.input.inputDigest() + "  " + name);
        save();
        return row;
    }

    private static void check(JsonNode snapshot, String expected) {
        assertThat(snapshot.path("last").asLong()).isPositive();
        var vector = snapshot.path("vector");
        assertThat(vector.size()).isEqualTo(18);
        var findings = vector.propertyNames().stream().map(key -> new Finding(key, vector.path(key).asLong())).toList();
        LedgerAuditOracle.assertVector(expected, findings);
    }

    private static void raw(JdbcTemplate jdbc, String expected) throws Exception {
        try (var db = jdbc.getDataSource().getConnection()) {
            db.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            db.setReadOnly(true);
            db.setAutoCommit(false);
            LedgerAuditOracle.assertVector(expected, LedgerAuditOracle.readRaw(db));
            db.rollback();
        }
    }

    private static String git(Path root, String... arguments) throws Exception {
        var command = new ArrayList<>(List.of("git", "--no-optional-locks", "-C", root.toString()));
        command.addAll(List.of(arguments));
        var process = new ProcessBuilder(command).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).isZero();
        return output.strip();
    }

    private void append(String file, String line) throws IOException {
        Files.writeString(out.resolve(file), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private void save() throws IOException {
        Files.writeString(out.resolve("manifest.json"), JSON.writeValueAsString(manifest));
        Files.writeString(out.resolve("db-before-after.json"), JSON.writeValueAsString(statistics));
    }

    private void recovery() throws Exception {
        requireSmoke();
        var input = new LedgerAuditDataset(SEED, 1000, 2, 0, 1, false);
        try (var db = new LedgerAuditDatabase(input, false)) {
            var jdbc = db.copy();
            var row = register("retry", input, 2, "retry", 0, 0, db);
            try (var group = new Group()) {
                for (int n = 0; n < 2; n++) launch(db, jdbc, group, "retry", n, true, true, false,
                        false, 60_000, 3_600_000);
                // 첫 응답의 성공 여부와 무관하게 같은 키로만 재시도한다.
                for (int trial = 0; trial < 2; trial++) {
                    long base = System.nanoTime() + SECOND;
                    for (var node : group.nodes) node.start(base, input.jobs);
                    collect("retry", group, jdbc, base, base + 15 * SECOND, true);
                    assertThat(input.verify(jdbc)).containsOnly(true);
                    assertThat(input.journals(jdbc)).isEqualTo(1002);
                    raw(jdbc, "clean");
                }
                for (var node : group.nodes) node.fault("cancel9");
                executeRound(group, jdbc, "retry", true);
                for (var node : group.nodes) {
                    var failed = node.scrape();
                    assertThat(failed.path("last").asLong()).isZero();
                    assertThat(failed.path("failures").asInt()).isOne();
                    node.fault("");
                }
                long restored = System.nanoTime();
                executeRound(group, jdbc, "retry", true);
                for (var node : group.nodes) check(node.scrape(), "clean");
                row.put("recoveryNanos", System.nanoTime() - restored);
                LedgerAuditOracle.commitMismatch(jdbc);
                executeRound(group, jdbc, "retry", false);
                for (var node : group.nodes) check(node.scrape(), "committed");
                raw(jdbc, "committed");
                row.put("verified", true);
            }
            for (int ordinal : List.of(9, 18)) restart(db, input, ordinal);
            for (int shift : List.of(-1, 0, 1)) {
                schedule(db, input, "short-" + shift, 3000 + shift, 2000);
            }
            if ("1".equals(System.getenv("ATLAS_AUDIT_1343_LONG"))) {
                schedule(db, input, "hour", 60_000, 3_600_000);
            } else {
                manifest.put("hour", "미실행");
            }
        }
        if ("1".equals(System.getenv("ATLAS_AUDIT_1343_DEDICATED"))) {
            var heavy = new LedgerAuditDataset(SEED, 1_000_000, 24, 30, 65, true);
            try (var db = new LedgerAuditDatabase(heavy, true)) {
                trial("skew", heavy, 4, "skew", 0, 0, db);
            }
        } else {
            manifest.put("skew", "미실행");
        }
    }

    private void executeRound(Group group, JdbcTemplate jdbc, String name, boolean duplicate) throws Exception {
        long at = System.nanoTime() + SECOND;
        for (var node : group.nodes) {
            assertThat(node.refresh(at)).isTrue();
            if (duplicate) assertThat(node.refresh(at)).isFalse();
        }
        var reports = collect(name, group, jdbc, at, at + 20 * SECOND, true);
        assertThat(reports).hasSize(group.nodes.size());
    }

    private void restart(LedgerAuditDatabase db, LedgerAuditDataset input, int ordinal) throws Exception {
        String name = "restart-" + ordinal;
        var jdbc = db.copy();
        var row = register(name, input, 1, "restart", 0, 0, db);
        long stopped;
        try (var group = new Group()) {
            var node = launch(db, jdbc, group, name, 0, true, true, false, false, 60_000, 3_600_000);
            executeRound(group, jdbc, name, false);
            check(node.scrape(), "clean");
            node.fault("pause" + ordinal);
            node.refresh(System.nanoTime());
            var stoppedAt = collect(name, group, jdbc, 0, System.nanoTime() + 15 * SECOND, true);
            assertThat(stoppedAt.getFirst().path("ordinal").asInt()).isEqualTo(ordinal);
            stopped = System.nanoTime();
            node.stopAtBarrier();
        }
        long deadline = System.nanoTime() + 5 * SECOND;
        long remaining;
        do {
            remaining = jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND pid <> pg_backend_pid() AND backend_type = 'client backend'
                    """, Long.class);
            if (remaining == 0) break;
            TimeUnit.MILLISECONDS.sleep(100);
        } while (System.nanoTime() < deadline);
        assertThat(remaining).isZero();
        try (var group = new Group()) {
            var next = launch(db, jdbc, group, name, 1, true, true, false, false, 60_000, 3_600_000);
            assertThat(next.ready.path("snapshot").path("last").asLong()).isZero();
            assertThat(next.ready.path("snapshot").path("vector").size()).isZero();
            executeRound(group, jdbc, name, false);
            check(next.scrape(), "clean");
            row.put("takeoverNanos", System.nanoTime() - stopped);
            row.put("verified", true);
        }
    }

    private void schedule(LedgerAuditDatabase db, LedgerAuditDataset input, String name,
            long delay, long period) throws Exception {
        var jdbc = db.copy();
        var row = register(name, input, 1, "scheduled", 0, 0, db);
        try (var group = new Group()) {
            var node = launch(db, jdbc, group, name, 0, true, true, true, false, delay, period);
            long base = System.nanoTime();
            node.fault("slow9");
            List<JsonNode> reports = new ArrayList<>();
            long deadline = base + (delay + 2 * period + 20_000) * 1_000_000L;
            while (reports.size() < 3 && System.nanoTime() < deadline) {
                var batch = collect(name, group, jdbc, base, System.nanoTime() + 500_000_000, false);
                for (var item : batch) {
                    if (!"audit".equals(item.path("type").asString())) continue;
                    reports.add(item);
                    node.fault(reports.size() == 1 ? "cancel9" : "");
                }
                if (period > 60_000 && !batch.isEmpty() && reports.size() < 3) {
                    TimeUnit.MILLISECONDS.sleep(period - 2000);
                }
            }
            assertThat(reports).hasSize(3);
            assertThat(reports.stream().map(report -> report.path("failed").asBoolean())).containsExactly(false, true, false);
            for (int i = 1; i < reports.size(); i++) {
                long gap = reports.get(i).path("start").asLong() - reports.get(i - 1).path("end").asLong();
                assertThat(gap).isGreaterThanOrEqualTo(period * 1_000_000L);
            }
            check(node.scrape(), "clean");
            long recovery = reports.getLast().path("end").asLong() - reports.get(1).path("end").asLong();
            row.put("recoveryNanos", recovery);
            row.put("withinPeriod", recovery <= period * 1_000_000L);
            row.put("verified", true);
            raw(jdbc, "clean");
        }
    }

    private void alternatives() throws Exception {
        requireSmoke();
        assertThat(System.getenv("ATLAS_AUDIT_1343_DEDICATED")).isEqualTo("1");
        var gate = JSON.readTree(Files.readString(out.resolveSibling("matrix").resolve("gate.json")));
        assertThat(gate.path("sha").asString()).isEqualTo(manifest.get("sha"));
        assertThat(gate.path("contention").size()).isPositive();
        for (var cell : gate.path("contention")) {
            int size = cell.path("size").asInt();
            int nodes = cell.path("nodes").asInt();
            assertThat(size).isIn(SIZES);
            assertThat(nodes).isIn(2, 4);
            int rate = gate.path("rate").asInt();
            for (int pair = 1; pair <= 6; pair++) {
                var dataset = new LedgerAuditDataset(SEED + pair, size, rate, 30, 65, false);
                for (int repeat = 1; repeat <= 4; repeat++) {
                    try (var db = new LedgerAuditDatabase(dataset, true)) {
                        var arms = List.of("A", "sync", "C");
                        for (int i = 0; i < arms.size(); i++) {
                            String arm = arms.get((i + pair - 1) % arms.size());
                            trial(size + "-" + nodes + "-" + pair + "-" + repeat + "-" + arm,
                                    dataset, nodes, arm, pair, repeat, db);
                        }
                    }
                }
            }
        }
    }
}
