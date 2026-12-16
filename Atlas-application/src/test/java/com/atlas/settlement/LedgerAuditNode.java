package com.atlas.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.AtlasApplication;
import com.atlas.application.service.ledger.LedgerAuditMetrics;
import com.atlas.order.service.OrderRefundService;
import com.atlas.order.service.OrderService;
import com.atlas.settlement.LedgerAuditDataset.Job;
import com.atlas.settlement.dto.response.LedgerAuditResponse;
import com.atlas.settlement.service.SettlementLedgerAuditService;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import javax.sql.DataSource;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

/** EXP-228의 전용 자식 JVM. 제어는 부모와의 표준 입출력으로만 처리한다. */
public final class LedgerAuditNode {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String LAST = "settlement.ledger.audit.lastrunepochseconds";
    static final String GENERATION = "settlement.ledger.audit.generation";
    static final String FAILED = "settlement.ledger.audit.refreshfailures";
    static final String VIOLATIONS = "settlement.ledger.audit.violations";
    private static final Set<String> EVIDENCE_METERS = Set.of(
            "settlement_ledger_audit_generation", "settlement_ledger_audit_lastrunepochseconds",
            "settlement_ledger_audit_refreshfailures", "settlement_ledger_audit_refreshfailures_total",
            "settlement_ledger_audit_violations");
    private final Queue<Map<String, Object>> events = new ConcurrentLinkedQueue<>();
    private final AtomicInteger running = new AtomicInteger();
    private final AtomicInteger generation = new AtomicInteger();
    private final PrintStream channel = System.out;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(40, 40, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(40));
    private HikariDataSource pool;
    private LedgerAuditProbe probe;
    private MeterRegistry registry;
    private PrometheusMeterRegistry prometheus;
    private OrderService orders;
    private OrderRefundService refunds;
    private LedgerAuditMetrics metrics;
    private Settings settings;
    private volatile String fault = "";
    private long lastSignal = Long.MIN_VALUE;

    record Settings(String url, String user, String password, String database, String config,
            boolean enabled, boolean measured, boolean scheduled, boolean checkpoint, long delayMs, long periodMs, boolean evidence) {
    }

    record Command(String action, long when, List<Job> jobs, String fault) {
    }

    public static void main(String[] args) throws Exception {
        var loader = LedgerAuditNode.class.getClassLoader();
        assertThat(loader.getResource("com/atlas/settlement/LedgerAuditContentionIntegrationTest.class")).isNull();
        assertThat(loader.getResource(LedgerAuditOracle.EXPECTED_RESOURCE)).isNotNull();
        assertThat(loader.getResource("ledger-audit-contention/expected-vectors.csv")).isNull();
        assertThat(loader.getResource("ledger-audit-contention/seed.sql")).isNull();
        var node = new LedgerAuditNode();
        System.setOut(System.err);
        try (var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            node.settings = JSON.readValue(input.readLine(), Settings.class);
            try (var context = node.open()) {
                node.ready(context);
                String line;
                while ((line = input.readLine()) != null) {
                    var command = JSON.readValue(line, Command.class);
                    if ("STOP".equals(command.action())) break;
                    node.reply(node.handle(command));
                }
                node.workers.shutdown();
                if (!node.workers.awaitTermination(10, TimeUnit.SECONDS)) node.workers.shutdownNow();
            }
        } finally {
            node.workers.shutdownNow();
        }
    }

    private ConfigurableApplicationContext open() {
        String secret = Base64.getEncoder().encodeToString(UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
        var config = Path.of(settings.config()).toUri().toString();
        if (!settings.database().matches("audit_run_[0-9]+") || !settings.url().contains("/" + settings.database() + "?")) {
            throw new IllegalArgumentException("격리 DB 이름 불일치");
        }
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("spring.config.location", config);
        properties.put("spring.datasource.url", settings.url());
        properties.put("spring.datasource.username", settings.user());
        properties.put("spring.datasource.password", settings.password());
        properties.put("spring.flyway.enabled", "false");
        properties.put("spring.datasource.hikari.maximum-pool-size", "10");
        properties.put("spring.datasource.hikari.connection-timeout", "500");
        properties.put("server.address", "127.0.0.1");
        properties.put("server.port", "0");
        // 계정 서비스의 전송 빈은 필요하지만 이 시험은 메일을 보내지 않는다.
        properties.put("spring.mail.host", "127.0.0.1");
        properties.put("spring.mail.port", "1");
        properties.put("spring.mail.test-connection", "false");
        properties.put("atlas.security.jwt.signing-secret", secret);
        properties.put("atlas.payment.provider", "disabled");
        properties.put("atlas.settlement.fee-rate-bps", "1000");
        properties.put("atlas.settlement.reserve-rate-bps", "1000");
        for (String feature : List.of("order-inventory-reservation", "catalog.search-read-pool",
                "catalog.search-read-model", "settlement.projection", "payment.recovery.worker",
                "payment.paypal.webhook-retry.worker", "account.notification.worker")) {
            properties.put("atlas." + feature + ".enabled", "false");
        }
        properties.put("atlas.settlement.balance-checkpoint.enabled", settings.checkpoint());
        properties.put("atlas.scheduling.enabled", settings.scheduled());
        properties.put("atlas.settlement.ledger-audit.enabled", settings.enabled());
        properties.put("atlas.settlement.ledger-audit.initial-delay", Duration.ofMillis(settings.delayMs()).toString());
        properties.put("atlas.settlement.ledger-audit.poll-interval", Duration.ofMillis(settings.periodMs()).toString());
        properties.put("logging.level.root", "WARN");
        properties.forEach((key, value) -> System.setProperty(key, value.toString()));
        return new SpringApplicationBuilder(AtlasApplication.class)
                .initializers(context -> context.getBeanFactory().addBeanPostProcessor(new Instrumentation()))
                .run();
    }

    private final class Instrumentation implements BeanPostProcessor {
        @Override
        public Object postProcessAfterInitialization(Object bean, String name) {
            if (bean instanceof HikariDataSource hikari) {
                assertThat(pool).isNull();
                pool = hikari;
                probe = new LedgerAuditProbe(hikari);
                probe.before((ordinal, statement) -> {
                    if (ordinal == 9 && "pause9".equals(fault)) pause(9);
                    if (ordinal == 9 && "slow9".equals(fault)) statement.execute("SELECT pg_sleep(2)");
                    if (ordinal == 9 && "cancel9".equals(fault)) {
                        // 세션의 시간 제한은 바꾸지 않는다. 다음 새 연결은 정상 설정을 그대로 쓴다.
                        statement.execute("DO $$ BEGIN RAISE EXCEPTION USING ERRCODE = '57014'; END $$");
                    }
                });
                probe.after((ordinal, statement) -> {
                    if (ordinal == 18 && "pause18".equals(fault)) pause(18);
                });
                return settings.measured() ? probe : hikari;
            }
            if (settings.evidence() && bean instanceof SettlementLedgerAuditService target) {
                var factory = new ProxyFactory(target);
                factory.setProxyTargetClass(true);
                factory.addAdvice((MethodInterceptor) invocation -> {
                    Object result = invocation.proceed();
                    if ("reject-incomplete".equals(fault) && result instanceof LedgerAuditResponse report) {
                        // 원본 질의 18개를 끝낸 뒤에만 마지막 결과 누락을 주입한다.
                        return new LedgerAuditResponse(report.checkedAt(), report.findings().subList(0, 17));
                    }
                    return result;
                });
                return factory.getProxy();
            }
            if (bean instanceof LedgerAuditMetrics target) {
                var factory = new ProxyFactory(target);
                factory.setProxyTargetClass(true);
                factory.addAdvice((MethodInterceptor) invocation -> {
                    if (!"refresh".equals(invocation.getMethod().getName())) return invocation.proceed();
                    long start = System.nanoTime();
                    var trace = probe.begin();
                    int round = generation.incrementAndGet();
                    double failures = failures();
                    try {
                        return invocation.proceed();
                    } finally {
                        long end = System.nanoTime();
                        probe.end();
                        var event = snapshot();
                        event.put("type", "audit");
                        event.put("start", start);
                        event.put("end", end);
                        event.put("round", round);
                        event.put("failed", failures() != failures);
                        event.put("queries", trace.queries());
                        event.put("acquire", trace.acquiredNanos());
                        events.add(event);
                    }
                });
                return factory.getProxy();
            }
            return bean;
        }
    }

    private void pause(int ordinal) {
        events.add(Map.of("type", "paused", "ordinal", ordinal));
        while (!Thread.currentThread().isInterrupted()) LockSupport.parkNanos(100_000_000);
    }

    private void ready(ConfigurableApplicationContext context) {
        orders = context.getBean(OrderService.class);
        refunds = context.getBean(OrderRefundService.class);
        registry = context.getBean(MeterRegistry.class);
        if (settings.evidence()) prometheus = context.getBean(PrometheusMeterRegistry.class);
        metrics = context.getBeanProvider(LedgerAuditMetrics.class).getIfAvailable();
        assertThat(metrics != null).isEqualTo(settings.enabled());
        assertThat(context.getBeansOfType(DataSource.class)).hasSize(1);
        assertThat(context.getEnvironment().getProperty("atlas.payment.provider")).isEqualTo("disabled");
        assertThat(context.getEnvironment().getProperty("atlas.scheduling.enabled", Boolean.class))
                .isEqualTo(settings.scheduled());
        assertThat(pool.getMaximumPoolSize()).isEqualTo(10);
        assertThat(pool.getConnectionTimeout()).isEqualTo(500);
        var jdbc = new JdbcTemplate(pool);
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).isEqualTo(settings.database());
        assertThat(jdbc.queryForObject("SHOW lock_timeout", String.class)).isEqualTo("5s");
        assertThat(jdbc.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("30s");
        assertThat(jdbc.queryForObject("SHOW idle_in_transaction_session_timeout", String.class)).isEqualTo("1min");
        reply(Map.of("status", "READY", "pid", ProcessHandle.current().pid(), "pool", pool.getMaximumPoolSize(),
                "enabled", settings.enabled(), "schedule", settings.scheduled(), "snapshot", snapshot(),
                "databaseClock", jdbc.queryForObject("SELECT extract(epoch FROM clock_timestamp())", Double.class)));
    }

    private void reply(Object message) {
        channel.println(JSON.writeValueAsString(message));
        channel.flush();
    }

    private Object handle(Command command) {
        return switch (command.action()) {
            case "PING" -> Map.of("now", System.nanoTime());
            case "START" -> {
                running.incrementAndGet();
                Thread.startVirtualThread(() -> emit(command));
                yield Map.of("accepted", command.jobs().size());
            }
            case "REFRESH" -> {
                if (settings.scheduled()) throw new IllegalStateException("예약 실행 중 수동 호출 금지");
                boolean fresh = command.when() > lastSignal;
                if (fresh) {
                    lastSignal = command.when();
                    running.incrementAndGet();
                    Thread.startVirtualThread(() -> {
                        try {
                            await(command.when());
                            if (metrics != null) metrics.refresh();
                        } finally {
                            running.decrementAndGet();
                        }
                    });
                }
                yield Map.of("fresh", fresh);
            }
            case "FAULT" -> {
                fault = command.fault();
                yield Map.of("fault", fault);
            }
            case "SCRAPE" -> scrape();
            case "METRICS" -> scrapeEvidence();
            default -> throw new IllegalArgumentException("알 수 없는 실험 명령");
        };
    }

    private void emit(Command command) {
        try {
            for (var job : command.jobs()) {
                long due = command.when() + job.dueOffsetNanos();
                await(due);
                long admitted = System.nanoTime();
                running.incrementAndGet();
                try {
                    workers.execute(() -> transact(job, due, admitted));
                } catch (RejectedExecutionException full) {
                    events.add(Map.of("type", "transaction", "seq", job.seq(), "kind", job.kind(),
                            "due", due, "admitted", admitted, "error", "rejected", "commit", 0));
                    running.decrementAndGet();
                }
            }
        } finally {
            running.decrementAndGet();
        }
    }

    private void transact(Job job, long due, long admitted) {
        var trace = probe.begin();
        long start = System.nanoTime();
        String error = "";
        try {
            if ("capture".equals(job.kind())) orders.reconcilePayment(job.orderId(), "audit:" + job.orderId());
            else if ("refund".equals(job.kind())) refunds.reconcilePayPalRefund(job.operationId());
            else throw new IllegalArgumentException("거래 유형 오류");
        } catch (RuntimeException failure) {
            error = failure.getClass().getSimpleName();
        } finally {
            long end = System.nanoTime();
            probe.end();
            var event = new LinkedHashMap<String, Object>();
            event.put("type", "transaction");
            event.put("seq", job.seq());
            event.put("kind", job.kind());
            event.put("due", due);
            event.put("admitted", admitted);
            event.put("start", start);
            event.put("commit", trace.committed());
            event.put("commits", trace.commits());
            event.put("response", end);
            event.put("error", error);
            event.put("acquire", trace.acquiredNanos());
            events.add(event);
            running.decrementAndGet();
        }
    }

    private Map<String, Object> scrape() {
        var result = snapshot();
        var pending = running.get();
        var batch = new ArrayList<Map<String, Object>>();
        Map<String, Object> event;
        while ((event = events.poll()) != null) batch.add(event);
        var bean = pool.getHikariPoolMXBean();
        result.put("running", pending);
        result.put("events", batch);
        result.put("now", System.nanoTime());
        result.put("active", bean.getActiveConnections());
        result.put("pending", bean.getThreadsAwaitingConnection());
        result.put("cpu", ProcessHandle.current().info().totalCpuDuration().orElse(Duration.ZERO).toNanos());
        result.put("heap", ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
        result.put("gcMillis", ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(gc -> gc.getCollectionTime()).sum());
        return result;
    }

    private double failures() {
        var counter = registry.find(FAILED).counter();
        return counter == null ? 0 : counter.count();
    }

    private Map<String, Object> scrapeEvidence() {
        if (prometheus == null) throw new IllegalStateException("증거 모드 미지정");
        long before = System.currentTimeMillis();
        String metricsText = prometheus.scrape("application/openmetrics-text", EVIDENCE_METERS);
        long after = System.currentTimeMillis();
        return Map.of("atMs", before + (after - before) / 2, "endMs", after, "metrics", metricsText);
    }

    private Map<String, Object> snapshot() {
        var result = new LinkedHashMap<String, Object>();
        var generationGauge = registry.find(GENERATION).gauge();
        long first = generationGauge == null ? 0 : (long) generationGauge.value();
        var last = registry.find(LAST).gauge();
        result.put("last", last == null ? 0 : (long) last.value());
        result.put("failures", failures());
        var findings = new LinkedHashMap<String, Long>();
        for (String name : LedgerAuditOracle.names()) {
            var value = registry.find(VIOLATIONS).tag("check", name).gauge();
            if (value != null) findings.put(name, (long) value.value());
        }
        long second = generationGauge == null ? 0 : (long) generationGauge.value();
        result.put("stable", first == second);
        result.put("generation", second);
        result.put("vector", first == second && first > 0 ? findings : Map.of());
        return result;
    }

    static void await(long nanos) {
        while (System.nanoTime() < nanos) LockSupport.parkNanos(Math.max(1, nanos - System.nanoTime()));
    }
}
