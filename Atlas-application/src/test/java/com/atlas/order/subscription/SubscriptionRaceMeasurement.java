package com.atlas.order.subscription;

import static com.atlas.order.subscription.SubscriptionRows.DUE;
import static com.atlas.order.subscription.SubscriptionRows.PERIOD;
import static com.atlas.order.subscription.SubscriptionRows.START;
import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.order.exception.SubscriptionException;
import com.atlas.order.service.SubscriptionService;
import com.atlas.order.service.SubscriptionTransitionObserver;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/** EXP-226 장시간 측정. 합성 DB만 사용하며 결과 파일에는 키·구매자·실패 코드를 남기지 않는다. */
final class SubscriptionRaceMeasurement {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String BASE = "5d9d63ac27686c341274003c651ff2b2214ff9a0";
    private static final String BUYER = "load-fixture";
    private static final int SEED = 1341;

    private final JdbcTemplate jdbc;
    private final SubscriptionService service;
    private final SubscriptionRaceHarness races;
    private final PostgreSQLContainer database;
    private final Acquisitions acquisitions;
    private final SubscriptionRows rows;
    private final boolean smoke = "smoke".equals(System.getenv("ATLAS_RACE_1341_PROFILE"));
    private final int warmup = smoke ? 1 : 20;
    private final int repeats = smoke ? 2 : 100;
    private final int warmupSeconds = smoke ? 1 : 10;
    private final int seconds = smoke ? 2 : 60;

    SubscriptionRaceMeasurement(JdbcTemplate jdbc, SubscriptionService service, SubscriptionRaceHarness races,
            PostgreSQLContainer database, Acquisitions acquisitions) {
        this.jdbc = jdbc;
        this.service = service;
        this.races = races;
        this.database = database;
        this.acquisitions = acquisitions;
        this.rows = new SubscriptionRows(jdbc);
    }

    static boolean strict() {
        return System.getenv("ATLAS_RACE_1341_OUT") == null || !"A".equals(System.getenv("ATLAS_RACE_1341_VARIANT"));
    }

    /** 운영 메트릭 집계와 별도로 현재 시험 스레드에만 직전 부모 조회 시간을 전달한다. */
    static final class Acquisitions implements SubscriptionTransitionObserver {
        private final SubscriptionTransitionObserver delegate;
        private final ThreadLocal<Long> nanos = new ThreadLocal<>();

        Acquisitions(SubscriptionTransitionObserver delegate) {
            this.delegate = delegate;
        }

        @Override public void parentAcquired(long elapsedNanos) {
            nanos.set(elapsedNanos);
            delegate.parentAcquired(elapsedNanos);
        }

        @Override public void transition(String operation, String outcome) { delegate.transition(operation, outcome); }
        @Override public void mismatch() { delegate.mismatch(); }

        String take() {
            Long value = nanos.get();
            nanos.remove();
            return value == null ? "" : value.toString();
        }
    }

    void run() throws Exception {
        Path root = Files.createDirectories(Path.of(System.getenv("ATLAS_RACE_1341_OUT")));
        Path out = Files.createTempDirectory(root, strict() ? "B-" : "A-");
        Files.writeString(out.resolve("manifest.json"), JSON.writeValueAsString(manifest()));
        try (var samples = Files.newBufferedWriter(out.resolve("samples.csv"));
             var events = Files.newBufferedWriter(out.resolve("events.jsonl"));
             var plans = Files.newBufferedWriter(out.resolve("plans.txt"))) {
            samples.write("scenario,workers,parents,trial,duration_ns,parent_ns,outcome\n");
            for (int history : List.of(1, 100, 1_000)) history(history, samples, events, plans);
            for (int limit : List.of(1, 50, 100)) batch(limit, samples, events);
            for (String operation : List.of("cancel", "pause", "cancel-bill", "skip-bill", "paid")) {
                for (boolean first : List.of(true, false)) {
                    for (int i = -warmup; i < repeats; i++) ordered(operation, first, i, events);
                }
            }
            for (int threads : List.of(2, 8)) {
                for (int parents : List.of(1, 100)) {
                    contention(threads, parents, warmupSeconds, null, null);
                    contention(threads, parents, seconds, samples, events);
                }
            }
            events.write("{\"completed\":true}\n");
        }
    }

    private void ordered(String operation, boolean leftFirst, int trial, BufferedWriter events) throws Exception {
        boolean billing = operation.endsWith("-bill");
        UUID id = rows.create(BUYER, billing ? START : DUE);
        UUID invoice = billing ? null : rows.open(id, 1);
        if (!billing) {
            service.recordInvoiceFailure(invoice, "DECLINED", "first");
            service.recordInvoiceFailure(invoice, "DECLINED", "second");
        }
        Supplier<?> left = switch (operation) {
            case "cancel", "cancel-bill" -> () -> service.cancel(BUYER, id);
            case "pause" -> () -> service.pause(BUYER, id);
            case "skip-bill" -> () -> service.skipNext(BUYER, id, START);
            case "paid" -> () -> service.markInvoicePaid(invoice, "paid");
            default -> throw new IllegalArgumentException(operation);
        };
        Supplier<?> right = billing ? () -> service.generateDueInvoices(1)
                : () -> service.recordInvoiceFailure(invoice, "DECLINED", "third");
        var result = races.ordered(leftFirst ? left : right, leftFirst ? right : left, strict());
        boolean rejected = result.second() == SubscriptionException.Code.CONFLICT;
        boolean expectConflict = "paid".equals(operation)
                || (!leftFirst && ("pause".equals(operation) || "skip-bill".equals(operation)));
        String expected = switch (operation) {
            case "cancel", "cancel-bill" -> "CANCELLED";
            case "pause" -> leftFirst ? "PAUSED" : "PAST_DUE";
            case "paid" -> leftFirst ? "ACTIVE" : "PAST_DUE";
            default -> "ACTIVE";
        };
        Instant next = jdbc.queryForObject("SELECT next_billing_at FROM subscription WHERE subscription_id = ?",
                Timestamp.class, id).toInstant();
        String parent = rows.status(id);
        int issued = rows.issued(id);
        int count = rows.failures(id);
        boolean valid = expected.equals(parent) && rejected == expectConflict && issued == (billing && leftFirst ? 0 : 1)
                && count == (billing || "paid".equals(operation) && leftFirst ? 0 : 3)
                && next.equals("cancel-bill".equals(operation) && leftFirst ? DUE : DUE.plus(PERIOD));
        if (!billing) {
            var child = service.listInvoices(BUYER, id).items().getFirst();
            boolean paid = "paid".equals(operation) && leftFirst;
            valid &= child.status().name().equals(paid ? "PAID" : "FAILED")
                    && child.attemptCount() == (paid ? 2 : 3) && (!strict() || rows.attempts(invoice) == 3);
        }
        if (trial >= 0 || !valid) {
            events.write(JSON.writeValueAsString(Map.of(
                    "scenario", operation, "leftFirst", leftFirst, "trial", trial, "valid", valid,
                    "parent", parent, "count", count, "issued", issued, "conflict", rejected,
                    "waiterQueryMs", result.queryElapsedMillis())) + "\n");
        }
        if (strict()) assertThat(valid).as("%s first=%s trial=%s", operation, leftFirst, trial).isTrue();
    }

    private void history(int size, BufferedWriter samples, BufferedWriter events, BufferedWriter plans) throws IOException {
        long initialBytes = 0;
        long initialCount = 0;
        for (int trial = -warmup; trial < repeats; trial++) {
            if (trial == 0) {
                initialBytes = bytes();
                initialCount = count();
            }
            UUID id = rows.create(BUYER, DUE);
            jdbc.update("""
                    INSERT INTO subscription_invoice
                        (invoice_id,subscription_id,period_start,period_end,amount_won,status,created_at,updated_at)
                    SELECT gen_random_uuid(),subscription_id,current_period_start - n * interval '30 days',
                           current_period_start - (n-1) * interval '30 days',78000,'PAID',current_period_start,current_period_start
                      FROM subscription CROSS JOIN generate_series(2, ?) n WHERE subscription_id = ?
                    """, size, id);
            UUID invoice = rows.open(id, 1);
            if (trial == 0) {
                plans.write("history=" + size + " (shadow aggregate, both variants)\n");
                for (String line : jdbc.queryForList("""
                        EXPLAIN (ANALYZE, BUFFERS)
                        SELECT COALESCE(MAX(CASE WHEN status = 'FAILED' THEN 3 ELSE attempt_count END), 0),
                               COALESCE(BOOL_OR(status = 'FAILED'), false),
                               COALESCE(BOOL_OR((status = 'OPEN' AND attempt_count >= 3)
                                      OR (status = 'FAILED' AND attempt_count <> 3)), false)
                          FROM subscription_invoice WHERE subscription_id = ? AND status IN ('OPEN', 'FAILED')
                        """, String.class, id)) plans.write(line + "\n");
            }
            acquisitions.take();
            long start = System.nanoTime();
            var result = service.recordInvoiceFailure(invoice, "DECLINED", "one");
            long duration = System.nanoTime() - start;
            if (trial >= 0) samples.write("history-" + size + ",1,1," + trial + "," + duration
                    + "," + acquisitions.take() + ",commit\n");
            assertThat(result.attemptCount()).isOne();
            assertThat(rows.failures(id)).isOne();
        }
        long attempts = count() - initialCount;
        events.write(JSON.writeValueAsString(Map.of("history", size, "attempts", attempts,
                "bytesDelta", bytes() - initialBytes)) + "\n");
        assertThat(attempts).isEqualTo(strict() ? repeats : 0);
    }

    private long bytes() {
        return jdbc.queryForObject("SELECT pg_total_relation_size('subscription_invoice_attempt')", Long.class);
    }

    private long count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM subscription_invoice_attempt", Long.class);
    }

    private void batch(int limit, BufferedWriter samples, BufferedWriter events) throws IOException {
        for (int trial = -warmup; trial < repeats; trial++) {
            UUID planParent = rows.create(BUYER, START);
            jdbc.update("""
                    INSERT INTO subscription
                        (subscription_id,plan_id,seller_id,sku_id,buyer_ref,quantity,unit_amount_won,billing_interval_days,
                         status,current_period_start,current_period_end,next_billing_at,created_at,updated_at)
                    SELECT gen_random_uuid(),plan_id,seller_id,sku_id,buyer_ref,quantity,unit_amount_won,billing_interval_days,
                           status,current_period_start,current_period_end,next_billing_at,created_at,updated_at
                      FROM subscription CROSS JOIN generate_series(1,99) WHERE subscription_id = ?
                    """, planParent);
            int processed = 0;
            acquisitions.take();
            long start = System.nanoTime();
            while (processed < 100) {
                int advanced = service.generateDueInvoices(limit);
                assertThat(advanced).isPositive();
                processed += advanced;
            }
            long duration = System.nanoTime() - start;
            assertThat(processed).isEqualTo(100);
            int issued = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM subscription_invoice JOIN subscription USING (subscription_id)
                    WHERE plan_id = (SELECT plan_id FROM subscription WHERE subscription_id = ?)
                      AND period_start = ? AND next_billing_at = ?
                    """, Integer.class, planParent, Timestamp.from(START), Timestamp.from(DUE.plus(PERIOD)));
            assertThat(issued).isEqualTo(100);
            if (trial >= 0) {
                samples.write("batch-" + limit + ",1,100," + trial + "," + duration + ",,commit\n");
                events.write(JSON.writeValueAsString(Map.of("batch", limit, "trial", trial,
                        "processed", processed, "issued", issued)) + "\n");
            }
        }
    }

    private void contention(int threads, int parents, int durationSeconds, BufferedWriter samples,
            BufferedWriter events) throws Exception {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < parents; i++) ids.add(rows.create(BUYER, DUE));
        var ready = new CountDownLatch(threads + 1);
        var start = new CountDownLatch(1);
        var running = new AtomicBoolean(true);
        long[] deadline = new long[1];
        try (var executor = Executors.newFixedThreadPool(threads + 1)) {
            var observer = executor.submit(() -> {
                sampleWaits(ready, start, running, threads, parents, events);
                return true;
            });
            List<Future<Integer>> workers = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int worker = i;
                workers.add(executor.submit(() -> {
                    SplittableRandom random = new SplittableRandom(SEED + worker);
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError("Missing start");
                    int n = 0;
                    while (System.nanoTime() < deadline[0]) {
                        UUID id = ids.get(random.nextInt(parents));
                        boolean pause = random.nextBoolean();
                        String outcome = "commit";
                        acquisitions.take();
                        long before = System.nanoTime();
                        try {
                            if (pause) service.pause(BUYER, id);
                            else service.resume(BUYER, id);
                        } catch (SubscriptionException rejected) {
                            if (rejected.code() != SubscriptionException.Code.CONFLICT) throw rejected;
                            outcome = "conflict";
                        } catch (RuntimeException failure) {
                            outcome = sqlOutcome(failure);
                        }
                        long elapsed = System.nanoTime() - before;
                        if (samples != null) {
                            samples.write("change," + threads + "," + parents + "," + worker + "-" + n + ","
                                    + elapsed + "," + acquisitions.take() + "," + outcome + "\n");
                        }
                        n++;
                    }
                    return n;
                }));
            }
            try {
                if (!ready.await(8, TimeUnit.SECONDS)) throw new AssertionError("Missing measurement worker");
                deadline[0] = System.nanoTime() + Duration.ofSeconds(durationSeconds).toNanos();
                start.countDown();
                for (var worker : workers) assertThat(worker.get(durationSeconds + 35, TimeUnit.SECONDS)).isPositive();
            } finally {
                running.set(false);
                start.countDown();
            }
            observer.get(10, TimeUnit.SECONDS);
        }
        for (UUID id : ids) {
            assertThat(rows.status(id)).isIn("PAUSED", "ACTIVE");
            assertThat(rows.failures(id)).isZero();
            assertThat(rows.issued(id)).isZero();
        }
    }

    private static String sqlOutcome(RuntimeException failure) {
        Throwable root = failure;
        while (root.getCause() != null) root = root.getCause();
        if (root instanceof SQLException sql) {
            if ("55P03".equals(sql.getSQLState())) return "lock-timeout";
            if ("40P01".equals(sql.getSQLState())) return "deadlock";
        }
        return "error-" + failure.getClass().getSimpleName();
    }

    private void sampleWaits(CountDownLatch ready, CountDownLatch start, AtomicBoolean running, int threads,
            int parents, BufferedWriter events) throws Exception {
        try (var connection = DriverManager.getConnection(
                database.getJdbcUrl(), database.getUsername(), database.getPassword());
             var statement = connection.prepareStatement("""
                     SELECT DISTINCT pid, waitstart, EXTRACT(EPOCH FROM (clock_timestamp() - waitstart)) * 1000000
                       FROM pg_locks
                      WHERE NOT granted AND waitstart IS NOT NULL
                        AND pid IN (SELECT pid FROM pg_stat_activity WHERE datname = current_database())
                     """)) {
            SubscriptionRaceHarness.configureObserver(connection);
            ready.countDown();
            if (!start.await(10, TimeUnit.SECONDS)) throw new AssertionError("Missing measurement start");
            Map<String, Long> waiting = new HashMap<>();
            long previous = System.nanoTime();
            while (running.get() || !waiting.isEmpty()) {
                Map<String, Long> current = new HashMap<>();
                try (var result = statement.executeQuery()) {
                    while (result.next()) {
                        String key = result.getInt(1) + ":" + result.getTimestamp(2).toInstant();
                        current.put(key, result.getLong(3));
                    }
                }
                long observed = System.nanoTime();
                if (events != null) {
                    for (var wait : waiting.entrySet()) {
                        if (!current.containsKey(wait.getKey())) {
                            events.write(JSON.writeValueAsString(Map.of("threads", threads, "parents", parents,
                                    "waitLowerUs", wait.getValue(), "pollGapUs", (observed - previous) / 1_000)) + "\n");
                        }
                    }
                }
                if (!running.get() && !current.isEmpty()) {
                    if (events != null) events.write(JSON.writeValueAsString(Map.of("censored", current.size(),
                            "threads", threads, "parents", parents)) + "\n");
                    break;
                }
                waiting = current;
                previous = observed;
                TimeUnit.MILLISECONDS.sleep(5);
            }
        }
    }

    private Map<String, Object> manifest() throws Exception {
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("variant", strict() ? "B" : "A-compatibility");
        manifest.put("sha", git("rev-parse", "HEAD"));
        manifest.put("base", BASE);
        manifest.put("dirty", !git("status", "--porcelain").isBlank());
        Path root = Path.of(git("rev-parse", "--show-toplevel"));
        var hashes = new LinkedHashMap<String, String>();
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        for (String file : git("diff", "--name-only", BASE, "--").lines().toList()) {
            Path path = root.resolve(file);
            if (Files.isRegularFile(path)) {
                hashes.put(file, HexFormat.of().formatHex(sha.digest(Files.readAllBytes(path))));
            }
        }
        manifest.put("sha256", hashes);
        manifest.put("started", Instant.now().toString());
        manifest.put("jdk", System.getProperty("java.version"));
        manifest.put("postgres", jdbc.queryForObject("SHOW server_version", String.class));
        manifest.put("lockTimeout", jdbc.queryForObject("SHOW lock_timeout", String.class));
        manifest.put("statementTimeout", jdbc.queryForObject("SHOW statement_timeout", String.class));
        manifest.put("seed", SEED);
        manifest.put("warmup", warmup);
        manifest.put("repeats", repeats);
        manifest.put("warmupSeconds", warmupSeconds);
        manifest.put("seconds", seconds);
        return manifest;
    }

    private static String git(String... args) throws Exception {
        var command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) throw new IOException("Missing experiment source metadata");
        return output.strip();
    }
}
