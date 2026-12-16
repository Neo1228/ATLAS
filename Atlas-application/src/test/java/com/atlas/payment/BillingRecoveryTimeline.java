package com.atlas.payment;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.atlas.application.service.PaymentRecoveryScheduler;
import com.atlas.application.service.SubscriptionBillingScheduler;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** 메서드 종료는 commit 증거가 아니다. 두 scheduler와 무관한 읽기 전용 DB 세션이 관찰한다. */
final class BillingRecoveryTimeline implements AutoCloseable {
    private static final ThreadLocal<BillingRecoveryTimeline> CURRENT = new ThreadLocal<>();
    private final long origin = System.nanoTime();
    private final ConcurrentLinkedQueue<Span> spans = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> warnings = new ConcurrentLinkedQueue<>();
    private final List<String> observations = new ArrayList<>();
    private final List<Logger> loggers = List.of(logger(PaymentRecoveryScheduler.class),
            logger(SubscriptionBillingScheduler.class));
    private final AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            if (event.getLevel().isGreaterOrEqual(Level.WARN)) {
                // 원문, 바인딩, 요청 식별자를 수집하지 않는다.
                warnings.add(Instant.now() + " " + event.getLevel() + " " + event.getLoggerName());
            }
        }
    };
    private final HikariDataSource pool;
    private final MeterRegistry meters;
    private final JdbcTemplate observer;
    private final Instant due;
    private final Map<UUID, Seen> visible;
    private final Map<UUID, Integer> ordinals;
    private boolean ageAlert;
    private boolean safetyAlert;
    private final ThreadPoolTaskScheduler recoveryPool;
    private final ThreadPoolTaskScheduler billingPool;

    BillingRecoveryTimeline(HikariDataSource pool, MeterRegistry meters, JdbcTemplate observer,
            Instant due, Map<UUID, Seen> visible, Map<UUID, Integer> ordinals,
            ThreadPoolTaskScheduler recoveryPool, ThreadPoolTaskScheduler billingPool) {
        this.recoveryPool = recoveryPool;
        this.billingPool = billingPool;
        this.pool = pool;
        this.meters = meters;
        this.observer = observer;
        this.due = due;
        this.visible = visible;
        this.ordinals = ordinals;
        appender.start();
        loggers.forEach(logger -> logger.addAppender(appender));
        observations.add("at,mono_ns,active,idle,pending,timeouts,acquire_ms,db_locks,unbilled,oldest_ms,"
                + "provider_pending,apply_pending,provider_oldest_ms,apply_oldest_ms,recovery_ms,"
                + "poll_failures,resumed,claim_ms,gc_ms,recovery_threads,billing_threads,captures,journals,inventory_errors");
    }

    record Seen(Instant at, String xid) { }
    record Span(String stage, int tick, Instant planned, Instant start, Instant end, long elapsedNs,
                long startNs, String thread, String outcome, int queue) { }

    Runnable recurring(String stage, Instant first, Duration delay, ThreadPoolTaskScheduler scheduler,
            Runnable task) {
        AtomicInteger iteration = new AtomicInteger();
        AtomicReference<Instant> planned = new AtomicReference<>(first);
        return () -> {
            int tick = iteration.incrementAndGet();
            Instant start = Instant.now();
            long nanos = System.nanoTime();
            String outcome = "returned";
            int queue = scheduler.getScheduledThreadPoolExecutor().getQueue().size();
            CURRENT.set(this);
            try {
                task.run();
            } catch (RuntimeException | Error failure) {
                outcome = "threw";
                throw failure;
            } finally {
                CURRENT.remove();
                Instant end = Instant.now();
                record(stage, tick, planned.getAndSet(end.plus(delay)), start, nanos, outcome, queue);
            }
        };
    }

    void record(String stage, int tick, Instant planned, Instant start, long nanos, String outcome, int queue) {
        spans.add(new Span(stage, tick, planned, start, Instant.now(), System.nanoTime() - nanos,
                nanos - origin, Thread.currentThread().getName(), outcome, queue));
    }

    void marker(int tick, Instant reference) {
        record("reference", tick, reference, Instant.now(), System.nanoTime(), "observed", 0);
    }

    Span first(String stage) {
        return spans.stream().filter(span -> span.stage().equals(stage) && span.tick() == 1)
                .findFirst().orElse(null);
    }

    void observe() {
        // 한 DB에서 유일한 과거 행은 예열용이다. 기대 집합에 속한 행만 첫 가시화 시각을 기록한다.
        observer.query("""
                SELECT subscription_id, xmin::text AS xid, clock_timestamp() AS seen
                FROM subscription_invoice
                """, rs -> {
            UUID id = rs.getObject("subscription_id", UUID.class);
            if (ordinals.containsKey(id)) {
                visible.putIfAbsent(id, new Seen(rs.getTimestamp("seen").toInstant(), rs.getString("xid")));
            }
        });
        var db = observer.queryForMap("""
                SELECT clock_timestamp() AS at,
                       (SELECT count(*) FROM pg_stat_activity
                         WHERE datname=current_database() AND wait_event_type='Lock') AS locks,
                       (SELECT count(*) FROM settlement_journal) AS journals,
                       (SELECT count(*) FROM inventory_pool
                         WHERE claimed<>0 OR available+reserved+claimed<>initial_capacity) AS inventory_errors,
                       count(*) FILTER (WHERE work_stage='PROVIDER') AS providers,
                       count(*) FILTER (WHERE work_stage='APPLY') AS applies,
                       COALESCE(max(extract(epoch FROM clock_timestamp()-available_at)*1000)
                         FILTER (WHERE work_stage='PROVIDER' AND available_at<=clock_timestamp()), 0) AS provider_age,
                       COALESCE(max(extract(epoch FROM clock_timestamp()-available_at)*1000)
                         FILTER (WHERE work_stage='APPLY' AND available_at<=clock_timestamp()), 0) AS apply_age
                FROM payment_recovery_job WHERE status='PENDING'
                """);
        Instant now = ((Timestamp) db.get("at")).toInstant();
        int missing = now.isBefore(due) ? 0 : ordinals.size() - visible.size();
        long age = missing == 0 ? 0 : Duration.between(due, now).toMillis();
        if (!ageAlert && age > 20_000) {
            ageAlert = true;
            warnings.add(now + " ALERT invoice_age_over_2T");
            System.err.println("billing-isolation ALERT invoice_age_over_2T");
        }
        int captures = PayPalIntegrationTestSupport.captureRequestCount();
        if (!safetyAlert && (captures != 0 || ((Number) db.get("journals")).longValue() != 0
                || ((Number) db.get("inventory_errors")).longValue() != 0)) {
            safetyAlert = true;
            warnings.add(now + " ALERT money_or_inventory");
            System.err.println("billing-isolation ALERT money_or_inventory");
        }
        var mx = pool.getHikariPoolMXBean();
        long gcMillis = ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(bean -> Math.max(0, bean.getCollectionTime())).sum();
        observations.add(row(now, System.nanoTime() - origin, mx.getActiveConnections(), mx.getIdleConnections(),
                mx.getThreadsAwaitingConnection(), counter("hikaricp.connections.timeout"),
                timer("hikaricp.connections.acquire"), db.get("locks"), missing, age, db.get("providers"),
                db.get("applies"), db.get("provider_age"), db.get("apply_age"), timer("atlas.payment.recovery.duration"),
                counter("atlas.payment.recovery.poll.failures"), counter("atlas.payment.recovery.approval.resumed"),
                timer("atlas.queue.claim.duration", "queue", "payment_recovery_job"), gcMillis,
                recoveryPool.getScheduledThreadPoolExecutor().getPoolSize(),
                billingPool.getScheduledThreadPoolExecutor().getPoolSize(), captures, db.get("journals"),
                db.get("inventory_errors")));
    }

    boolean unsafe() { return safetyAlert; }

    int schedulerWarnings() {
        return (int) warnings.stream().filter(line -> !line.contains(" ALERT ")).count();
    }

    void write(Path out) throws IOException {
        List<String> rows = new ArrayList<>();
        rows.add("stage,tick,planned,start,finish,elapsed_ns,mono_ns,thread,outcome,queue");
        for (Span span : spans) {
            rows.add(row(span.stage(), span.tick(), span.planned(), span.start(), span.end(),
                    span.elapsedNs(), span.startNs(), span.thread(), span.outcome(), span.queue()));
        }
        Files.write(out.resolve("timeline.csv"), rows, StandardOpenOption.CREATE_NEW);
        Files.write(out.resolve("pools.csv"), observations, StandardOpenOption.CREATE_NEW);
        Files.write(out.resolve("scheduler.log"), warnings, StandardOpenOption.CREATE_NEW);
    }

    static String row(Object... cells) {
        List<String> encoded = new ArrayList<>(cells.length);
        for (Object cell : cells) {
            String text = cell == null ? "" : cell.toString();
            encoded.add("\"" + text.replace("\"", "\"\"") + "\"");
        }
        return String.join(",", encoded);
    }

    private static Logger logger(Class<?> type) {
        return (Logger) LoggerFactory.getLogger(type);
    }

    private double counter(String name) {
        return meters.find(name).counters().stream().mapToDouble(meter -> meter.count()).sum();
    }

    private double timer(String name, String... tags) {
        return meters.find(name).tags(tags).timers().stream()
                .mapToDouble(meter -> meter.totalTime(TimeUnit.MILLISECONDS)).sum();
    }

    @Override
    public void close() {
        loggers.forEach(logger -> logger.detachAppender(appender));
        appender.stop();
    }

    /** 실행기에서 실제로 빌리는 주 연결만 잰다. 관찰 연결과 준비 SQL은 대상이 아니다. */
    @TestConfiguration(proxyBeanMethods = false)
    static class AcquisitionTiming {
        @Bean
        static BeanPostProcessor timedConnections() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!name.equals("dataSource") || !(bean instanceof DataSource source)) return bean;
                    return new DelegatingDataSource(source) {
                        @Override
                        public Connection getConnection() throws SQLException {
                            BillingRecoveryTimeline timeline = CURRENT.get();
                            if (timeline == null) return super.getConnection();
                            Instant start = Instant.now();
                            long nanos = System.nanoTime();
                            boolean ok = false;
                            try {
                                Connection connection = super.getConnection();
                                ok = true;
                                return connection;
                            } finally {
                                timeline.record("acquire", 0, start, start, nanos, ok ? "ok" : "failed", 0);
                            }
                        }
                    };
                }
            };
        }
    }
}
