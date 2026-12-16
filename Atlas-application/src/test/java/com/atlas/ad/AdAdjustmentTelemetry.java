package com.atlas.ad;

import com.atlas.ad.dto.response.AdResponse.CloseReport;
import com.atlas.ad.dto.response.AdResponse.CloseStage;
import com.atlas.ad.repository.AdBidRepository;
import com.atlas.ad.service.AdServingService;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import javax.sql.DataSource;
import net.ttddyy.dsproxy.support.ProxyDataSourceBuilder;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/** 앱의 회차별 JDBC 호출과 DB의 SQL별 처리 행·블록을 분리한다. 관측자 SQL은 회차에 합산하지 않는다. */
final class AdAdjustmentTelemetry implements BeanPostProcessor {
    private final ThreadLocal<Calls> current = new ThreadLocal<>();
    private final List<String> cycles = new ArrayList<>();
    private final List<String> waits = new ArrayList<>();
    final CountDownLatch firstPage = new CountDownLatch(1);
    private HikariDataSource pool;
    private long origin;
    private int cycle;
    private long due;

    AdAdjustmentTelemetry() {
        cycles.add("cycle,phase,due_ns,start_ns,end_ns,result,queries,pages,reservation_locks,errors");
        waits.add("at_ns,active,waiting,db_active,db_lock,db_io,heap_bytes");
    }

    private static final class Calls {
        int queries;
        int pages;
        int reservations;
        int errors;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String name) {
        if (!(bean instanceof HikariDataSource source)) return bean;
        pool = source;
        return ProxyDataSourceBuilder.create(source).name(name).afterQuery((exec, queries) -> {
            Calls calls = current.get();
            if (calls == null) return;
            if (!exec.isSuccess()) calls.errors++;
            for (var query : queries) {
                String sql = query.getQuery();
                calls.queries++;
                if (sql.contains("FROM ad_event conv") && sql.contains("AS conversion_event_id")) {
                    calls.pages++;
                    firstPage.countDown();
                }
                if (sql.contains("FROM ad_bid_reservation") && sql.contains("FOR UPDATE")) calls.reservations++;
            }
        }).build();
    }

    void start(long start) {
        origin = start;
    }

    void nextCycle(long nextDue) {
        cycle++;
        due = nextDue;
    }

    AdServingService timed(AdServingService target) {
        return (AdServingService) Proxy.newProxyInstance(AdServingService.class.getClassLoader(),
                new Class<?>[] {AdServingService.class}, (proxy, method, args) -> {
                    long start = System.nanoTime();
                    var calls = new Calls();
                    current.set(calls);
                    String result = "error";
                    try {
                        Object measured = method.invoke(target, args);
                        result = cycleResult(measured);
                        return measured;
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    } finally {
                        current.remove();
                        cycles.add(cycle + "," + method.getName() + "," + (due - origin) + "," + (start - origin)
                                + "," + (System.nanoTime() - origin) + "," + result + "," + calls.queries
                                + "," + calls.pages + "," + calls.reservations + "," + calls.errors);
                    }
                });
    }

    private static String cycleResult(Object value) {
        if (value instanceof CloseReport report) {
            // 회차 사유와 캠페인 ID가 CSV 열로 흘러들지 않도록 고정 코드만 기록한다.
            return report.stages().stream().anyMatch(CloseStage::blocks) ? "error" : "ok";
        }
        return value instanceof Integer count ? count.toString() : "error";
    }

    List<String> cycles() {
        return cycles;
    }

    List<String> waits() {
        return waits;
    }

    void sample(JdbcTemplate jdbc) {
        var mx = pool.getHikariPoolMXBean();
        String active = jdbc.queryForObject("""
                SELECT count(*) || ',' || count(*) FILTER (WHERE wait_event_type='Lock') || ',' ||
                       count(*) FILTER (WHERE wait_event_type='IO')
                FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid() AND state='active'
                """, String.class);
        waits.add((System.nanoTime() - origin) + "," + mx.getActiveConnections() + ","
                + mx.getThreadsAwaitingConnection() + "," + active + ","
                + ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
    }

    static Map<String, Object> resources(PostgreSQLContainer pg, JdbcTemplate jdbc)
            throws IOException, InterruptedException {
        var state = new LinkedHashMap<String, Object>();
        state.put("jvmCpuNanos", ProcessHandle.current().info().totalCpuDuration().map(Duration::toNanos).orElse(-1L));
        state.put("gcCount", ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(gc -> gc.getCollectionCount()).sum());
        state.put("gcMillis", ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(gc -> gc.getCollectionTime()).sum());
        state.put("heapBytes", ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
        var cpu = pg.execInContainer("cat", "/sys/fs/cgroup/cpu.stat");
        state.put("dbCpuStat", cpu.getExitCode() == 0 ? cpu.getStdout() : "unavailable");
        state.put("database", jdbc.queryForMap("""
                SELECT xact_commit, xact_rollback, blks_read, blks_hit, tup_returned, tup_fetched,
                       temp_bytes, deadlocks, pg_wal_lsn_diff(pg_current_wal_lsn(),'0/0') AS wal_bytes
                FROM pg_stat_database WHERE datname=current_database()
                """));
        state.put("tables", jdbc.queryForList("""
                SELECT relname, seq_scan, seq_tup_read, idx_scan, idx_tup_fetch, n_tup_ins, n_tup_upd,
                       pg_total_relation_size(relid) AS bytes
                FROM pg_stat_user_tables WHERE relname LIKE 'ad_%' OR relname IN
                  ('order_refund_request','order_refund_request_item','order_item','purchase_order',
                   'payment_provider_adjustment','payment_attempt')
                ORDER BY relname
                """));
        return state;
    }

    static List<Map<String, Object>> statements(JdbcTemplate jdbc) {
        return jdbc.queryForList("""
                SELECT queryid, query, calls, rows, total_exec_time, shared_blks_hit, shared_blks_read,
                       temp_blks_read, temp_blks_written, wal_bytes
                FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
                ORDER BY total_exec_time DESC
                """);
    }

    /** 진단 회차에서는 운영 저장소의 SQL·바인딩을 그대로 받아 계획을 수집한다. */
    static Map<String, Object> plans(JdbcTemplate jdbc, int total, int page) {
        var recorder = new ExplainTemplate(jdbc.getDataSource());
        var repository = new AdBidRepository(recorder);
        var plans = new LinkedHashMap<String, Object>();
        for (int position : List.of(0, (total - 1) / 2, total - 1)) {
            int offset = position / page * page;
            var rows = jdbc.query("SELECT paid_at, bid_id FROM exp_1339_input WHERE n=?",
                    (rs, row) -> new Cursor(rs.getTimestamp(1), rs.getObject(2, UUID.class)), offset);
            Cursor cursor = rows.isEmpty() ? null : rows.getFirst();
            repository.findConvertedCandidates(cursor == null ? null : cursor.at().toInstant(),
                    cursor == null ? null : cursor.bid(), page);
            plans.put("position_" + position + "_after_" + offset, recorder.plan);
        }
        return plans;
    }

    private record Cursor(Timestamp at, UUID bid) {
    }

    private static final class ExplainTemplate extends JdbcTemplate {
        private Object plan;

        ExplainTemplate(DataSource source) {
            super(source);
        }

        @Override
        public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            String result = super.queryForObject("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + sql, String.class, args);
            plan = new ObjectMapper().readTree(result);
            return List.of();
        }
    }
}
