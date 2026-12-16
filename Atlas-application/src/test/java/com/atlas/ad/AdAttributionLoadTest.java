package com.atlas.ad;

import static com.atlas.ad.AdAttributionFixture.CLICK;
import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.ad.AdAttributionFixture.Bid;
import com.atlas.ad.AdAttributionFixture.Listing;
import com.atlas.ad.AdAttributionFixture.Purchase;
import com.atlas.ad.exception.AdException;
import com.atlas.ad.service.AdServingService;
import com.atlas.support.SharedPostgresContainer;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javax.sql.DataSource;
import net.ttddyy.dsproxy.support.ProxyDataSourceBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** EXP-223. 운영 트래픽과 격리한 합성 주문만 사용한다. 결과가 남도록 판정은 기록 후에 한다. */
@EnabledIfEnvironmentVariable(named = "ATLAS_1338_LOAD", matches = "1")
class AdAttributionLoadTest {
    private static final long A_VALUE = 25_000_000_000L;
    private static final ThreadLocal<long[]> SQL = new ThreadLocal<>();

    @TestConfiguration(proxyBeanMethods = false)
    static class QueryCounts {
        @Bean
        static BeanPostProcessor attributionQueryCounts() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof DataSource source)) return bean;
                    return ProxyDataSourceBuilder.create(source).name(name)
                            .afterQuery((execution, statements) -> {
                                long[] count = SQL.get();
                                if (count != null) count[0] += statements.size();
                            }).build();
                }
            };
        }
    }

    private record Seed(int number, Bid bid, Purchase order, String inputHash) {
    }

    private record Sample(String path, int first, int bids, long nanos, long statements, String result) {
    }

    private record Observation(int events, boolean correctOrder, long gross, int items, int correctLines,
            int foreign, int charges, boolean closed) {
        boolean canonical(int density) {
            if (charges != 1) return false;
            if (density == 0) return events == 0 && closed;
            return events == 1 && correctOrder && gross == A_VALUE && items == 2 && correctLines == 2
                    && foreign == 0 && !closed;
        }

        boolean legacyCounterexample(int density) {
            return events == 1 && correctOrder && charges == 1 && !closed && correctLines == 2
                    && gross == A_VALUE + (density - 1) * 7_000_000_000L
                    && items == density + 1 && foreign == density - 1;
        }
    }

    private record Locks(long waitNanos, long heldNanos) {
        static Locks read(MeterRegistry registry, String path) {
            return new Locks(total(registry, path, "wait"), total(registry, path, "held"));
        }

        private static long total(MeterRegistry registry, String path, String phase) {
            return Math.round(registry.find("atlas.ad.attribution.lock").tag("path", path)
                    .tag("phase", phase).timers().stream()
                    .mapToDouble(timer -> timer.totalTime(TimeUnit.NANOSECONDS)).sum());
        }
    }

    private record Report(BufferedWriter cases, BufferedWriter timings, BufferedWriter summary) {
        void flush() throws IOException {
            cases.flush();
            timings.flush();
            summary.flush();
        }
    }

    @Test
    void alternateIndependentDatabasesAndRecordEveryLogicalCase() throws Exception {
        Path output = Path.of(Objects.requireNonNull(System.getenv("ATLAS_OUT"), "Set ATLAS_OUT"));
        Files.createDirectories(output);
        Map<Integer, Integer> regressions = new HashMap<>();
        int failures = 0;
        try (var cases = writer(output, "cases.csv");
             var timings = writer(output, "timings.csv");
             var summary = writer(output, "summary.csv");
             var pairs = writer(output, "pairs.csv")) {
            Report report = new Report(cases, timings, summary);
            String dimensions = "pair,position,mode,workers,orders,scenario,";
            cases.write(dimensions + "case,input_sha256,expected_micros,events,order_ok,actual_micros,"
                    + "lines,matching_lines,foreign_lines,charges,closed,canonical,expected_outcome\n");
            timings.write(dimensions + "path,first_case,bids,duration_ns,statements,result\n");
            summary.write(dimensions + "path,invocations,bids,failed,incomplete,statements,p50_ns,p95_ns,p99_ns,"
                    + "wait_total_ns,held_total_ns,gc_ms_group,processors,heap_max_bytes\n");
            pairs.write("pair,workers,legacy_p95_ns,single_order_p95_ns,ratio,over_20pct,cumulative_over_20pct\n");
            for (int pair = 1; pair <= 4; pair++) {
                Map<String, Long> p95 = new HashMap<>();
                Map<String, List<String>> manifests = new HashMap<>();
                String[] modes = pair % 2 == 1 ? new String[]{"legacy", "single-order"}
                        : new String[]{"single-order", "legacy"};
                for (int slot = 0; slot < modes.length; slot++) {
                    String mode = modes[slot];
                    String label = pair + "," + (slot + 1) + "," + mode + ",";
                    SharedPostgresContainer db = SharedPostgresContainer.create().withDatabaseName("ad_exp223");
                    try (var app = AdAttributionFixture.application(db, mode, QueryCounts.class)) {
                        Trial trial = new Trial(app, report, label, mode, manifests);
                        for (int workers : List.of(1, 8)) {
                            try (var pool = Executors.newFixedThreadPool(workers)) {
                                for (int orders : List.of(1, 2, 20, 0)) {
                                    trial.density(pool, workers, orders, p95);
                                }
                            }
                        }
                        try (var follower = Executors.newSingleThreadExecutor()) {
                            trial.races(follower, true);
                            trial.races(follower, false);
                        }
                        failures += trial.failures;
                    }
                }
                assertThat(manifests.get("single-order")).isEqualTo(manifests.get("legacy"));
                for (int workers : List.of(1, 8)) {
                    long baseline = p95.get("legacy:" + workers);
                    long candidate = p95.get("single-order:" + workers);
                    double ratio = (double) candidate / baseline;
                    int count = regressions.merge(workers, ratio > 1.2 ? 1 : 0, Integer::sum);
                    pairs.write(pair + "," + workers + "," + baseline + "," + candidate + "," + ratio
                            + "," + (ratio > 1.2) + "," + count + "\n");
                }
                pairs.flush();
            }
        }
        assertThat(failures).as("Unexpected errors, incomplete inputs or non-baseline drift").isZero();
        assertThat(regressions.values()).as("Single-order explicit p95 cost gate").allMatch(count -> count < 3);
    }

    private static BufferedWriter writer(Path output, String file) throws IOException {
        return Files.newBufferedWriter(output.resolve(file), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }

    private static final class Trial {
        private final AdAttributionFixture fixture;
        private final Listing listing;
        private final AdServingService service;
        private final JdbcTemplate jdbc;
        private final TransactionTemplate transactions;
        private final MeterRegistry metrics;
        private final Report report;
        private final String label;
        private final String mode;
        private final List<String> manifest;
        private int failures;

        private Trial(ApplicationContext app, Report report, String label, String mode,
                Map<String, List<String>> manifests) {
            this.fixture = new AdAttributionFixture(app);
            this.listing = fixture.listing();
            this.service = app.getBean(AdServingService.class);
            this.jdbc = app.getBean(JdbcTemplate.class);
            this.transactions = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            this.metrics = app.getBean(MeterRegistry.class);
            this.report = report;
            this.label = label;
            this.mode = mode;
            this.manifest = manifests.computeIfAbsent(mode, ignored -> new ArrayList<>());
        }

        private void density(ExecutorService pool, int workers, int orders, Map<String, Long> p95) throws Exception {
            String group = workers + "," + orders + ",density,";
            List<Sample> measured = new ArrayList<>();
            List<Seed> inputs = new ArrayList<>();
            for (int batch = -1; batch < 10; batch++) {
                // 한 번에 100건만 노출한다. 자동 대조가 다음 배치의 명시 요청을 먼저 처리하지 못하게 한다.
                List<Callable<Sample>> explicit = new ArrayList<>();
                int split = orders == 0 ? 0 : 80;
                for (int index = 0; index < 100; index++) {
                    Seed item = seed(group, batch * 100 + index, orders);
                    if (batch >= 0) inputs.add(item);
                    if (index < split) explicit.add(() -> explicit(item, false));
                }
                if (batch == 0) start();
                List<Sample> samples = new ArrayList<>();
                int index = 0;
                for (Future<Sample> result : pool.invokeAll(explicit, 120, TimeUnit.SECONDS)) {
                    samples.add(result.isCancelled()
                            ? new Sample("explicit", batch * 100 + index, 1, 0, 0, "incomplete") : result.get());
                    index++;
                }
                samples.add(automatic(batch * 100 + split, 100 - split, orders == 0 ? 0 : 100 - split));
                if (batch < 0) {
                    assertThat(samples).allMatch(sample -> sample.result().equals("ok"));
                } else {
                    measured.addAll(samples);
                }
            }
            for (Seed item : inputs) {
                boolean legacyMix = orders > 1 && "legacy".equals(mode) && item.number() % 100 >= 80;
                recordCase(group, item, orders, legacyMix);
            }
            long explicitP95 = summarize(group, measured);
            if (orders == 1) p95.put(mode + ":" + workers, explicitP95);
        }

        private Seed seed(String group, int number, int density) throws NoSuchAlgorithmException {
            Instant click = density == 0 ? CLICK.minusSeconds(8 * 86_400L) : CLICK;
            String input = "exp223:" + group + number + ":" + click + ":2x10000+5000:7000";
            String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8)));
            Bid bid = fixture.charged(listing, click);
            Purchase first = null;
            for (int position = 0; position < density; position++) {
                UUID id = UUID.nameUUIDFromBytes((input + ":" + position).getBytes(StandardCharsets.UTF_8));
                Purchase order = fixture.purchase(listing, bid.token(), id, CLICK.plusSeconds(position + 1L),
                        position == 0, 0);
                if (position == 0) first = order;
            }
            return new Seed(number, bid, first, hash);
        }

        private Sample explicit(Seed item, boolean conflictExpected) {
            return timed("explicit", item.number(), 1, () -> {
                try {
                    boolean duplicate = service.collectEvent(item.bid().conversion(
                            item.order().id(), CLICK.plusSeconds(25))).duplicate();
                    return duplicate || conflictExpected ? "unexpected_accept" : "ok";
                } catch (AdException rejected) {
                    return conflictExpected && rejected.code() == AdException.Code.EVENT_CONFLICT
                            ? "ok" : rejected.code().name();
                }
            });
        }

        private Sample automatic(int first, int bids, int expectedCount) {
            return timed("automatic", first, bids,
                    () -> service.reconcileConversions() == expectedCount ? "ok" : "unexpected_count");
        }

        private void races(ExecutorService follower, boolean explicitFirst) throws Exception {
            String group = "2,2," + (explicitFirst ? "explicit_first" : "automatic_first") + ",";
            List<Sample> measured = new ArrayList<>();
            start();
            for (int index = 0; index < 100; index++) {
                Seed item = seed(group, index, 2);
                // 선행 호출의 외부 트랜잭션을 유지해 반대쪽이 실제로 같은 예약을 기다리게 한다.
                Future<Sample> second = transactions.execute(status -> {
                    measured.add(explicitFirst ? explicit(item, false) : automatic(item.number(), 1, 1));
                    Future<Sample> waiting = follower.submit(() -> explicitFirst
                            ? automatic(item.number(), 1, 0) : explicit(item, true));
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (!waiting.isDone() && System.nanoTime() < deadline) {
                        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                                SELECT EXISTS (SELECT 1 FROM pg_stat_activity
                                    WHERE datname = current_database()
                                      AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                                """, Boolean.class))) return waiting;
                    }
                    measured.add(new Sample("barrier", item.number(), 1, 0, 0, "incomplete"));
                    return waiting;
                });
                measured.add(Objects.requireNonNull(second).get(30, TimeUnit.SECONDS));
                recordCase(group, item, 2, !explicitFirst && "legacy".equals(mode));
            }
            summarize(group, measured);
        }

        private void recordCase(String group, Seed item, int density, boolean legacyMix) throws IOException {
            Purchase order = item.order();
            // 종속 모듈의 선택기와 보정 테이블을 기대값 계산에 사용하지 않는다.
            Observation observed = jdbc.queryForObject("""
                    SELECT count(DISTINCT e.event_id), coalesce(bool_and(e.order_id = ?), false),
                           coalesce(max(e.value_micros), 0), count(i.order_item_id),
                           count(*) FILTER (WHERE (i.order_item_id = ? AND i.value_micros = 20000000000)
                                              OR (i.order_item_id = ? AND i.value_micros = 5000000000)),
                           count(*) FILTER (WHERE i.order_item_id IS NOT NULL
                                                AND oi.order_id IS DISTINCT FROM e.order_id),
                           (SELECT count(*) FROM ad_billing_ledger l WHERE l.bid_id = r.bid_id),
                           r.conversion_closed_at IS NOT NULL
                    FROM ad_bid_reservation r
                    LEFT JOIN ad_event e ON e.bid_id = r.bid_id AND e.event_type = 'CONVERSION'
                    LEFT JOIN ad_conversion_item i ON i.conversion_event_id = e.event_id
                    LEFT JOIN order_item oi ON oi.order_item_id = i.order_item_id
                    WHERE r.bid_id = ?
                    GROUP BY r.bid_id, r.conversion_closed_at
                    """, (row, index) -> new Observation(row.getInt(1), row.getBoolean(2), row.getLong(3),
                    row.getInt(4), row.getInt(5), row.getInt(6), row.getInt(7), row.getBoolean(8)),
                    order == null ? null : order.id(), order == null ? null : order.first(),
                    order == null ? null : order.second(), item.bid().id());
            Observation value = Objects.requireNonNull(observed);
            manifest.add(item.inputHash());
            boolean canonical = value.canonical(density);
            boolean expected = legacyMix ? value.legacyCounterexample(density) : canonical;
            if (!expected) failures++;
            report.cases().write(label + group + item.number() + "," + item.inputHash() + ","
                    + (density == 0 ? 0 : A_VALUE) + "," + value.events() + "," + value.correctOrder() + ","
                    + value.gross() + "," + value.items() + "," + value.correctLines() + "," + value.foreign()
                    + "," + value.charges() + "," + value.closed() + "," + canonical + "," + expected + "\n");
        }

        private final Map<String, Locks> before = new HashMap<>();
        private long gcStart;

        private void start() {
            for (String path : List.of("explicit", "automatic", "barrier")) {
                before.put(path, Locks.read(metrics, path));
            }
            gcStart = gcMillis();
        }

        private long summarize(String group, List<Sample> samples) throws IOException {
            long explicitP95 = 0;
            long gc = gcMillis() - gcStart;
            for (Sample sample : samples) {
                report.timings().write(label + group + sample.path() + "," + sample.first() + ","
                        + sample.bids() + "," + sample.nanos() + "," + sample.statements() + ","
                        + sample.result() + "\n");
            }
            for (String path : List.of("explicit", "automatic", "barrier")) {
                List<Sample> rows = samples.stream().filter(row -> path.equals(row.path())).toList();
                if (rows.isEmpty()) continue;
                long[] completed = rows.stream().filter(row -> "ok".equals(row.result()))
                        .mapToLong(Sample::nanos).sorted().toArray();
                long queries = rows.stream().mapToLong(Sample::statements).sum();
                int incomplete = (int) rows.stream().filter(row -> "incomplete".equals(row.result())).count();
                int failed = rows.size() - completed.length - incomplete;
                failures += failed + incomplete;
                if (queries == 0 && !"barrier".equals(path)) failures++;
                int bids = rows.stream().mapToInt(Sample::bids).sum();
                Locks after = Locks.read(metrics, path);
                long wait = after.waitNanos() - before.get(path).waitNanos();
                long held = after.heldNanos() - before.get(path).heldNanos();
                long p95 = percentile(completed, 95);
                if ("explicit".equals(path)) explicitP95 = p95;
                report.summary().write(label + group + path + "," + rows.size() + "," + bids + ","
                        + failed + "," + incomplete + "," + queries + "," + percentile(completed, 50)
                        + "," + p95 + "," + percentile(completed, 99) + "," + wait + "," + held + ","
                        + gc + "," + Runtime.getRuntime().availableProcessors() + ","
                        + Runtime.getRuntime().maxMemory() + "\n");
            }
            report.flush();
            return explicitP95;
        }
    }

    private static Sample timed(String path, int first, int bids, Supplier<String> operation) {
        long[] statements = {0};
        SQL.set(statements);
        long start = System.nanoTime();
        try {
            String outcome = operation.get();
            return new Sample(path, first, bids, System.nanoTime() - start, statements[0], outcome);
        } catch (RuntimeException error) {
            return new Sample(path, first, bids, System.nanoTime() - start, statements[0],
                    error.getClass().getSimpleName());
        } finally {
            SQL.remove();
        }
    }

    private static long percentile(long[] sorted, int percentile) {
        return sorted.length == 0 ? 0 : sorted[(sorted.length * percentile + 99) / 100 - 1];
    }

    private static long gcMillis() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(GarbageCollectorMXBean::getCollectionTime).filter(millis -> millis >= 0).sum();
    }
}
