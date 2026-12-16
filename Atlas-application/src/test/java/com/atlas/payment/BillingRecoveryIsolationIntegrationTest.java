package com.atlas.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

import com.atlas.payment.BillingRecoveryAudit.Expected;
import com.atlas.payment.BillingRecoveryTimeline.Span;
import com.atlas.payment.provider.paypal.PayPalRestClient;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.json.JsonMapper;

/** 한 번 실행할 때 한 조건만. 개별 invoice 25건이 아니라 네 조건을 마친 블록이 비교 단위다. */
@EnabledIfEnvironmentVariable(named = "BILLING_ISOLATION", matches = "1")
@Testcontainers
@SpringBootTest
@Import(BillingRecoveryTimeline.AcquisitionTiming.class)
class BillingRecoveryIsolationIntegrationTest extends BillingRecoveryFixtures {
    private static final Duration INTERVAL = Duration.ofSeconds(10);
    private static final Duration RECOVERY_INTERVAL = Duration.ofSeconds(1);
    @Container static final PostgreSQLContainer POSTGRES = dedicatedDatabase();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        configure(registry, POSTGRES);
    }

    @Autowired @Qualifier("paymentRecoveryTaskScheduler") private ThreadPoolTaskScheduler recoveryPool;
    @Autowired @Qualifier("subscriptionBillingTaskScheduler") private ThreadPoolTaskScheduler billingPool;
    @Autowired private MeterRegistry meters;
    @MockitoSpyBean private PayPalRestClient client;

    @Test
    @Timeout(value = 5, unit = TimeUnit.MINUTES)
    void compareActualInvoiceVisibilityAndRecoveryOutcomes() throws Exception {
        String condition = System.getenv("BILLING_CONDITION");
        assertThat(condition).isIn("A0", "A1", "B0", "B1");
        Path out = Path.of(System.getenv("BILLING_OUT")).toAbsolutePath().normalize();
        Path root = Path.of("..", ".local", "out", "issue-1334").toAbsolutePath().normalize();
        assertThat(out.startsWith(root) && !out.equals(root)).isTrue();
        Files.createDirectories(out);
        assertThat(out.toRealPath()).isEqualTo(out);
        try (var paths = Files.list(out)) {
            assertThat(paths.toList()).isEmpty();
        }
        assertThat(recoveryPool.getScheduledThreadPoolExecutor().getCorePoolSize()).isOne();
        assertThat(billingPool.getScheduledThreadPoolExecutor().getCorePoolSize()).isOne();
        assertThat(recoveryPool).isNotSameAs(billingPool);
        assertThat(count("SELECT count(*) FROM subscription")).isZero();
        assertThat(count("SELECT count(*) FROM payment_attempt")).isZero();
        assertThat(count("SELECT count(*) FROM settlement_journal")).isZero();
        UUID plan = plan();
        warmUp(plan);
        for (String metric : List.of("hikaricp.connections.pending", "hikaricp.connections.timeout",
                "hikaricp.connections.acquire")) {
            assertThat(meters.find(metric).meter()).as("missing Hikari signal: %s", metric).isNotNull();
        }
        List<Approval> approvals = IntStream.range(0, 8).mapToObj(i -> parked()).toList();
        List<UUID> subscribers = IntStream.range(0, 25).mapToObj(i -> subscribe(plan, "ACTIVE")).toList();
        List<UUID> controls = List.of(subscribe(plan, "PAUSED"), subscribe(plan, "CANCELLED"),
                subscribe(plan, "ACTIVE"));
        assertThat(count("SELECT count(*) FROM payment_recovery_job WHERE status='WAITING_FOR_BUYER'"))
                .isEqualTo(8);
        try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(), POSTGRES.getPassword())) {
            connection.setReadOnly(true);
            assertThat(connection.getAutoCommit()).isTrue();
            JdbcTemplate reader = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            long clockBefore = clockBoundMicros(reader);
            Instant start = databaseNow(reader).plusSeconds(5);
            Instant due = start.plusSeconds(3);
            Instant cutoff = start.plusSeconds(84);
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                subscribers.forEach(id -> due(id, due));
                due(controls.get(0), due);
                due(controls.get(1), due);
                due(controls.get(2), due.plus(PERIOD));
                approvals.forEach(approval -> expire(approval, start.minusSeconds(1)));
            });
            List<Expected> expected = subscribers.stream().map(id -> Expected.read(reader, id)).toList();
            assertThat(expected).allMatch(e -> e.due().equals(due) && e.start().equals(due.minus(PERIOD))
                    && e.amount() == 78_000 && e.failures() == 0);
            var audit = new BillingRecoveryAudit(reader, cutoff, expected, approvals);
            var manifest = new LinkedHashMap<String, Object>();
            manifest.put("condition", condition);
            manifest.put("start", start.toString());
            manifest.put("due", due.toString());
            manifest.put("cutoff", cutoff.toString());
            manifest.put("clock_before_us", clockBefore);
            manifest.put("automatic", false);
            manifest.put("registered", approvals.size());
            manifest.put("subscriptions", expected.size());
            manifest.put("java", System.getProperty("java.version"));
            manifest.put("cpu", Runtime.getRuntime().availableProcessors());
            manifest.put("heap_max_bytes", Runtime.getRuntime().maxMemory());
            manifest.put("postgres", reader.queryForObject("SHOW server_version", String.class));
            manifest.put("hikari_max", pool().getMaximumPoolSize());
            manifest.put("connection_timeout_ms", pool().getConnectionTimeout());
            manifest.put("billing_s", INTERVAL.toSeconds());
            manifest.put("recovery_s", RECOVERY_INTERVAL.toSeconds());
            manifest.put("delay_ms", condition.endsWith("1") ? 3000 : 0);
            manifest.put("arm", condition.startsWith("A") ? "shared" : "separate");
            Map<String, Integer> before = providerCalls();
            try (var timeline = new BillingRecoveryTimeline(pool(), meters, reader, due,
                    audit.seen(), audit.ordinals(), recoveryPool, billingPool)) {
                try {
                    if (clockBefore > 10_000) {
                        audit.invalid().add("clock-bound-before");
                        throw new IllegalStateException("DB/JVM clock bound exceeds 10ms before scheduling");
                    }
                    armLookups(timeline, approvals, condition.endsWith("1") ? Duration.ofSeconds(3) : Duration.ZERO);
                    assertThat(databaseNow(reader)).isBefore(start);
                    assertThat(Instant.now()).isBefore(start);
                    var billingExecutor = condition.startsWith("A") ? recoveryPool : billingPool;
                    collect(timeline, start, cutoff, billingExecutor);
                    Span first = timeline.first("recovery");
                    Instant relative = first == null ? null : first.end().plusSeconds(60);
                    if (first == null) audit.invalid().add("no-first-poll");
                    else {
                        manifest.put("recovery_finish", first.end().toString());
                        manifest.put("relative_cutoff", relative.toString());
                    }
                    long clockAfter = clockBoundMicros(reader);
                    manifest.put("clock_after_us", clockAfter);
                    if (Math.max(clockBefore, clockAfter) > 10_000) audit.invalid().add("clock-bound");
                    if (!allLookupDelaysConsumed()) audit.invalid().add("missing-injection");
                    if (timeline.schedulerWarnings() != 0) audit.failures().add("scheduler-warning");
                    manifest.put("scheduler_warnings", timeline.schedulerWarnings());
                    audit.invoices(out, relative);
                    audit.jobs(out, relative, before, providerCalls());
                    checkNegativeControls(controls, due, audit, before, manifest);
                } finally {
                    if (timeline.unsafe()) audit.failures().add("money-or-inventory");
                    timeline.write(out);
                    manifest.put("failures", audit.failures());
                    manifest.put("invalid", audit.invalid());
                    writeManifest(out, manifest);
                }
            }
            assertThat(audit.failures()).as("business and recovery invariants").isEmpty();
            assertThat(audit.invalid()).as("evidence requirements").isEmpty();
        }
    }

    private void warmUp(UUID plan) {
        Approval warm = parked();
        stageExpired(warm, Instant.now().minusSeconds(1));
        recoveryWorker.poll();
        assertThat(jobStatus(warm.attempt())).isEqualTo("COMPLETED");
        assertThat(inventory.find(warm.seller(), warm.sku()).available()).isOne();
        UUID id = subscribe(plan, "ACTIVE");
        due(id, Instant.now().minusSeconds(1));
        billing.billDue();
        assertThat(count("SELECT count(*) FROM subscription_invoice WHERE subscription_id=?", id)).isOne();
        assertThat(count("SELECT count(*) FROM subscription WHERE status='ACTIVE' AND next_billing_at<=now()"))
                .isZero();
        assertThat(count("SELECT count(*) FROM payment_recovery_job WHERE status<>'COMPLETED'")).isZero();
        assertThat(captureRequestCount()).isZero();
    }

    private void armLookups(BillingRecoveryTimeline timeline, List<Approval> approvals, Duration delay) {
        Map<String, Integer> ordinals = new HashMap<>();
        for (int index = 0; index < approvals.size(); index++) {
            String id = approvals.get(index).providerId();
            ordinals.put(id, index + 1);
            delayNextOrderLookup(id, delay);
        }
        doAnswer(invocation -> {
            String id = invocation.getArgument(0);
            int ordinal = ordinals.getOrDefault(id, -1);
            Instant start = Instant.now();
            long nanos = System.nanoTime();
            boolean ok = false;
            try {
                Object result = invocation.callRealMethod();
                ok = true;
                return result;
            } finally {
                timeline.record("lookup", ordinal, start, start, nanos, ok ? "ok" : "failed", 0);
            }
        }).when(client).getOrder(anyString());
    }

    private void collect(BillingRecoveryTimeline timeline, Instant start, Instant cutoff,
            ThreadPoolTaskScheduler billingExecutor) throws Exception {
        List<ScheduledFuture<?>> handles = new ArrayList<>();
        try (var markers = Executors.newSingleThreadScheduledExecutor()) {
            try {
                for (int tick : List.of(1, 2)) {
                    Instant scheduled = start.plusSeconds(4).plus(INTERVAL.multipliedBy(tick - 1));
                    handles.add(markers.schedule(() -> timeline.marker(tick, scheduled),
                            Duration.between(Instant.now(), scheduled).toNanos(), TimeUnit.NANOSECONDS));
                }
                handles.add(recoveryPool.scheduleWithFixedDelay(
                        timeline.recurring("recovery", start, RECOVERY_INTERVAL, recoveryPool, recoveryWorker::poll),
                        start, RECOVERY_INTERVAL));
                Instant firstBill = start.plusSeconds(4);
                handles.add(billingExecutor.scheduleWithFixedDelay(
                        timeline.recurring("billing", firstBill, INTERVAL, billingExecutor, billing::billDue),
                        firstBill, INTERVAL));
                Instant stop = cutoff.plusSeconds(90);
                while (Instant.now().isBefore(stop)) {
                    timeline.observe();
                    Span recovery = timeline.first("recovery");
                    Instant now = Instant.now();
                    // 즉시 예약을 중단하고, 이미 진행 중인 일만 반환시킨 뒤 두 업무를 대사한다.
                    if (timeline.unsafe()) return;
                    // DB와 JVM의 잔여 오차를 두 마감보다 한 관찰 간격 더 기다려 흡수한다.
                    if (recovery != null && !now.isBefore(cutoff.plusMillis(200))
                            && !now.isBefore(recovery.end().plusSeconds(60).plusMillis(200))) {
                        return;
                    }
                    Thread.sleep(200);
                }
                throw new IllegalStateException("First recovery poll did not settle inside the safety bound");
            } finally {
                handles.forEach(handle -> handle.cancel(false));
                // 앞서 시작된 transaction이 모두 반환하기 전에는 결과를 확정하거나 서버를 닫지 않는다.
                recoveryPool.submit(() -> Boolean.TRUE).get(45, TimeUnit.SECONDS);
                if (billingExecutor != recoveryPool) {
                    billingExecutor.submit(() -> Boolean.TRUE).get(45, TimeUnit.SECONDS);
                }
                timeline.observe();
            }
        }
    }

    private void checkNegativeControls(List<UUID> controls, Instant due, BillingRecoveryAudit audit,
            Map<String, Integer> before, Map<String, Object> manifest) {
        int controlErrors = 0;
        for (int index = 0; index < controls.size(); index++) {
            UUID id = controls.get(index);
            Instant original = index == 2 ? due.plus(PERIOD) : due;
            if (count("""
                    SELECT count(*) FROM subscription s WHERE s.subscription_id=? AND s.status=?
                        AND current_period_start=? AND current_period_end=? AND next_billing_at=?
                        AND failed_payment_count=0
                        AND NOT EXISTS (SELECT 1 FROM subscription_invoice i WHERE i.subscription_id=s.subscription_id)
                    """, id, List.of("PAUSED", "CANCELLED", "ACTIVE").get(index),
                    Timestamp.from(original.minus(PERIOD)), Timestamp.from(original), Timestamp.from(original)) != 1) {
                controlErrors++;
            }
        }
        int journals = count("SELECT count(*) FROM settlement_journal");
        int attempts = count("SELECT count(*) FROM payment_attempt");
        int invoices = count("SELECT count(*) FROM subscription_invoice");
        int extraPosts = providerCalls().entrySet().stream()
                .filter(entry -> entry.getKey().startsWith("POST /v2/"))
                .mapToInt(entry -> entry.getValue() - before.getOrDefault(entry.getKey(), 0)).sum();
        manifest.put("control_errors", controlErrors);
        manifest.put("captures", captureRequestCount());
        manifest.put("extra_posts", extraPosts);
        manifest.put("journals", journals);
        manifest.put("attempts_including_warmup", attempts);
        manifest.put("invoices_including_warmup", invoices);
        if (controlErrors > 0 || captureRequestCount() != 0 || extraPosts != 0 || journals != 0
                || attempts != 9 || invoices != 26) audit.failures().add("control-or-global-count");
    }

    private static Instant databaseNow(JdbcTemplate reader) {
        return reader.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
    }

    private static long clockBoundMicros(JdbcTemplate reader) {
        long bound = Long.MAX_VALUE;
        for (int i = 0; i < 5; i++) {
            Instant before = Instant.now();
            Instant database = databaseNow(reader);
            Instant after = Instant.now();
            if (after.isBefore(before)) return Long.MAX_VALUE;
            long max = Math.max(Duration.between(before, database).abs().toNanos(),
                    Duration.between(after, database).abs().toNanos());
            bound = Math.min(bound, Math.ceilDiv(max, 1000L));
        }
        return bound;
    }

    private static void writeManifest(Path out, Map<String, Object> manifest) throws IOException {
        Files.writeString(out.resolve("manifest.json"), JsonMapper.builder().build().writeValueAsString(manifest),
                StandardOpenOption.CREATE_NEW);
    }
}
