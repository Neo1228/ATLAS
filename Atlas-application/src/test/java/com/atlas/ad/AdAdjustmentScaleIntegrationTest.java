package com.atlas.ad;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.ad.AdAdjustmentDataset.Difference;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/** EXP-224. 부하 실험은 명시적으로 켠 경우에만 실행한다. pilot은 계측 점검용이며 채택 근거가 아니다. */
@EnabledIfEnvironmentVariable(named = "ATLAS_1339_MATRIX", matches = ".+")
class AdAdjustmentScaleIntegrationTest {
    private static final List<String> ORDERS = List.of("AB", "BA", "BA", "AB");
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void compareFullScanPageSizesAgainstTheSameCommittedRefunds() throws Exception {
        String matrix = System.getenv("ATLAS_1339_MATRIX");
        String load = System.getenv().getOrDefault("ATLAS_1339_LOAD", "burst");
        String phase = System.getenv().getOrDefault("ATLAS_1339_PHASE", "before");
        assertThat(matrix).as("EXP-224: C는 사전 조건 충족 전 실행 금지").isIn("pilot", "ab");
        assertThat(load).isIn("idle", "burst", "steady-one", "steady-two");
        assertThat(phase).isIn("adjustment", "before", "after", "busy", "observer-off", "cold");
        boolean steady = load.startsWith("steady");
        if (steady) assertThat(phase).isNotIn("adjustment", "observer-off");
        if ("idle".equals(load)) assertThat(phase).isNotEqualTo("after");
        boolean pilot = "pilot".equals(matrix);
        List<Integer> histories = select("ATLAS_1339_HISTORY", List.of(0, 10000, 100000));
        List<Integer> pairs = select("ATLAS_1339_PAIR", List.of(1, 2, 3, 4));
        Path root = output();
        for (int history : pilot ? List.of(10) : histories) {
            for (int pair : pilot ? List.of(1) : pairs) {
                for (char arm : ORDERS.get(pair - 1).toCharArray()) {
                    var run = new Run(matrix, load, phase, history, pilot ? 12 : (steady ? 3600 : 600),
                            "steady-two".equals(load) ? 2 : 1, pair, arm == 'A' ? 200 : 600);
                    String name = matrix + "-" + load + "-" + phase + "-h" + history + "-p" + pair + "-" + arm;
                    execute(run, Files.createDirectory(root.resolve(name)));
                }
            }
        }
    }

    private static List<Integer> select(String key, List<Integer> choices) {
        if (System.getenv(key) == null) return choices;
        int selected = Integer.parseInt(System.getenv(key));
        assertThat(choices).contains(selected);
        return List.of(selected);
    }

    private static Path output() throws IOException {
        Path repo = Path.of("").toRealPath();
        while (repo != null && !Files.exists(repo.resolve("settings.gradle"))) repo = repo.getParent();
        assertThat(repo).isNotNull();
        Path root = Path.of(System.getenv("ATLAS_OUT")).toRealPath();
        assertThat(root.startsWith(repo.resolve(".local/out/issue-1339"))).as("격리된 ATLAS_OUT").isTrue();
        assertThat(Files.readString(root.resolve("revision.txt")).trim()).matches("[a-f0-9]{40}");
        return root;
    }

    private record Run(String matrix, String load, String phase, int history, int targets, int width,
                       int pair, int page) {
    }

    private static void execute(Run run, Path out) throws Exception {
        var telemetry = new AdAdjustmentTelemetry();
        try (PostgreSQLContainer pg = AdAdjustmentDataset.postgres()) {
            pg.start();
            try (var data = new AdAdjustmentDataset(pg, run.page(), true, telemetry)) {
                data.jdbc.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
                if (!"cold".equals(run.phase())) data.warmUp();
                data.seed(run.history(), run.targets(), run.width(), false);
                data.jdbc.execute("ANALYZE");
                String original = data.originalHash();
                assertThat(data.difference().clean()).isTrue();
                Map<String, Object> config = config(run, pg, data, original, out);
                var traffic = new AdAdjustmentTraffic(data, telemetry, run.phase(), run.load());
                config.put("before", AdAdjustmentTelemetry.resources(pg, data.jdbc));
                data.jdbc.execute("SELECT pg_stat_statements_reset()");
                config.put("start", Instant.now().toString());
                write(out, "config.json", config);
                try {
                    traffic.run();
                } finally {
                    config.put("finish", Instant.now().toString());
                    config.put("observedUntilNs", traffic.stoppedAt());
                    Files.write(out.resolve("input.csv"), traffic.inputs());
                    Files.write(out.resolve("commits.csv"), traffic.commits());
                    Files.write(out.resolve("cycles.csv"), telemetry.cycles());
                    Files.write(out.resolve("waits.csv"), telemetry.waits());
                    write(out, "statements.json", AdAdjustmentTelemetry.statements(data.jdbc));
                    config.put("after", AdAdjustmentTelemetry.resources(pg, data.jdbc));
                    write(out, "config.json", config);
                }
                Difference beforeReplay = data.difference();
                String after = data.originalHash();
                long start = System.nanoTime();
                telemetry.nextCycle(start);
                int replay = telemetry.timed(data.serving).reconcileConversionAdjustments();
                long replayNanos = System.nanoTime() - start;
                // 건별 예외는 반환값 0으로 숨을 수 있어 재검사를 끝낸 뒤 마지막 실패 수도 읽는다.
                long failures = data.meters.getMeters().stream()
                        .filter(m -> m.getId().getName().startsWith("atlas.ad.conversion."))
                        .filter(m -> m.getId().getName().endsWith(".failed"))
                        .mapToLong(m -> (long) data.meters.get(m.getId().getName()).counter().count()).sum();
                Difference afterReplay = data.difference();
                Files.write(out.resolve("diff.csv"), List.of(
                        "stage,missing,extra,wrong_net,duplicates,new_rows,new_micros,original_changed",
                        row("drained", beforeReplay, !original.equals(after)),
                        row("replay", afterReplay, !original.equals(data.originalHash()))));
                config.put("replayInserted", replay);
                config.put("replayNanos", replayNanos);
                config.put("replayCycle", telemetry.cycles().getLast());
                config.put("failures", failures);
                // 실행 계획은 보정 측정과 분리한다. 운영 저장소의 SELECT만 읽기 전용 트랜잭션에서 진단한다.
                var diagnostics = new TransactionTemplate(data.transactions.getTransactionManager());
                diagnostics.setReadOnly(true);
                config.put("planStartUtc", Instant.now().toString());
                Map<String, Object> plans = diagnostics.execute(status ->
                        AdAdjustmentTelemetry.plans(data.jdbc, run.history() + run.targets(), run.page()));
                config.put("planFinishUtc", Instant.now().toString());
                assertThat(plans).isNotNull();
                write(out, "plans.json", plans);
                config.put("finished", true);
                write(out, "config.json", config);
                int rows = "idle".equals(run.load()) ? 0 : run.targets();
                assertThat(beforeReplay.clean()).as("보정 종료 후 양방향 대조").isTrue();
                assertThat(beforeReplay.newRows()).isEqualTo(rows);
                assertThat(beforeReplay.newMicros()).isEqualTo(-10_000_000_000L * rows);
                assertThat(afterReplay).isEqualTo(beforeReplay);
                assertThat(replay).as("전체 재검사 추가분").isZero();
                assertThat(failures).isZero();
                assertThat(data.originalHash()).isEqualTo(original);
            }
        }
    }

    private static Map<String, Object> config(Run run, PostgreSQLContainer pg, AdAdjustmentDataset data,
                                              String original, Path out) throws IOException {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("run", run);
        config.put("schedulerEntry", "reconcileForClose");
        config.put("seed", 1339);
        config.put("paidAt", AdAdjustmentDataset.PAID_AT.toString());
        config.put("original", original);
        config.put("revision", Files.readString(out.getParent().resolve("revision.txt")).trim());
        config.put("jdk", Runtime.version().toString());
        config.put("heapLimit", Runtime.getRuntime().maxMemory());
        config.put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        config.put("image", AdAdjustmentDataset.IMAGE);
        config.put("imageId", pg.getContainerInfo().getImageId());
        config.put("nanoCpus", pg.getContainerInfo().getHostConfig().getNanoCPUs());
        config.put("memory", pg.getContainerInfo().getHostConfig().getMemory());
        config.put("db", data.jdbc.queryForMap("""
                SELECT version() AS version, current_setting('track_commit_timestamp') AS commit_clock,
                       current_setting('fsync') AS fsync, current_setting('lock_timeout') AS lock_timeout,
                       (SELECT max(installed_rank) FROM flyway_schema_history WHERE success) AS migrations
                """));
        config.put("counts", data.jdbc.queryForList("""
                SELECT prior,offered,width,count(*) AS rows FROM exp_1339_input
                GROUP BY prior,offered,width ORDER BY prior,offered,width
                """));
        config.put("finished", false);
        return config;
    }

    private static String row(String stage, Difference diff, boolean changed) {
        return stage + "," + diff.missing() + "," + diff.extra() + "," + diff.wrongNet() + ","
                + diff.duplicate() + "," + diff.newRows() + "," + diff.newMicros() + "," + changed;
    }

    private static void write(Path out, String file, Object value) throws IOException {
        Files.writeString(out.resolve(file), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value));
    }
}
