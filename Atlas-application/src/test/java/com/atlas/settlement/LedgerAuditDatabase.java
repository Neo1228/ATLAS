package com.atlas.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.settlement.LedgerAuditNode.Settings;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** 컨테이너 단위로 사본과 마이그레이션을 격리한다. 외부 DB 주소나 기존 데이터 볼륨은 받지 않는다. */
final class LedgerAuditDatabase implements AutoCloseable {
    private static final String OWNER = "atlas.audit.1343";
    private static final String OPTIONS = "?options=-c%20statement_timeout%3D30000%20-c%20"
            + "idle_in_transaction_session_timeout%3D60000%20-c%20lock_timeout%3D5000"
            + "&reWriteBatchedInserts=true&tcpKeepAlive=true&connectTimeout=2";
    private final String token = UUID.randomUUID().toString();
    private final PostgreSQLContainer server;
    private final JdbcTemplate admin;
    private int next;
    final Map<String, Object> facts;

    LedgerAuditDatabase(LedgerAuditDataset dataset, boolean full) throws Exception {
        server = new PostgreSQLContainer("postgres:18.6")
                .withDatabaseName("postgres")
                .withUsername("audit1343")
                .withPassword(UUID.randomUUID().toString())
                .withLabel(OWNER, token)
                .withLabel("atlasexp", "issue1343")
                .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements", "-c",
                        "track_io_timing=on", "-c", "shared_buffers=" + (full ? "2GB" : "128MB"));
        server.withCreateContainerCmdModifier(create -> create.getHostConfig()
                .withNanoCPUs(full ? 4_000_000_000L : 2_000_000_000L)
                .withMemory(full ? 6L << 30 : 1536L << 20));
        try {
            server.start();
            String id = server.getContainerId();
            var info = server.getDockerClient().inspectContainerCmd(id).exec();
            assertThat(info.getId()).isEqualTo(id);
            assertThat(info.getConfig().getLabels()).containsEntry(OWNER, token);
            assertThat(server.getHost()).isIn("localhost", "127.0.0.1", "::1");
            admin = new JdbcTemplate(new DriverManagerDataSource(server.getJdbcUrl(),
                    server.getUsername(), server.getPassword()));
            assertThat(admin.queryForObject("SELECT current_database()", String.class)).isEqualTo("postgres");
            admin.execute("CREATE DATABASE audit_template");
            var source = source("audit_template");
            var jdbc = new JdbcTemplate(source);
            var migration = Flyway.configure().dataSource(source).locations("classpath:db/migration")
                    .configuration(Map.of("flyway.postgresql.transactional.lock", "false")).load();
            migration.migrate();
            migration.validate();
            // 확장 뷰를 먼저 만들면 Flyway가 이 스키마를 빈 DB로 인식하지 못한다.
            jdbc.execute("CREATE EXTENSION pg_stat_statements");
            facts = new LinkedHashMap<>(dataset.load(source));
            facts.put("image", info.getImageId());
            facts.put("container", id);
            facts.put("server", jdbc.queryForObject("SHOW server_version", String.class));
            facts.put("schema", migration.info().current().getVersion().getVersion());
            facts.put("buffers", jdbc.queryForObject("SHOW shared_buffers", String.class));
            facts.put("connectionLimit", jdbc.queryForObject("SHOW max_connections", String.class));
            facts.put("reservedConnections", jdbc.queryForObject("SHOW superuser_reserved_connections", String.class));
            facts.put("bytes", jdbc.queryForObject("SELECT pg_database_size(current_database())", Long.class));
            facts.put("full", full);
        } catch (Exception | Error failure) {
            close();
            throw failure;
        }
    }

    private DriverManagerDataSource source(String database) {
        String base = server.getJdbcUrl();
        return new DriverManagerDataSource(base.substring(0, base.lastIndexOf('/') + 1) + database,
                server.getUsername(), server.getPassword());
    }

    JdbcTemplate copy() {
        String database = "audit_run_" + ++next;
        admin.execute("CREATE DATABASE " + database + " TEMPLATE audit_template");
        return new JdbcTemplate(source(database));
    }

    Settings settings(JdbcTemplate jdbc, boolean enabled, boolean measured, boolean scheduled,
            boolean checkpoint, long delay, long interval) {
        return settings(jdbc, enabled, measured, scheduled, checkpoint, delay, interval, false);
    }

    Settings settings(JdbcTemplate jdbc, boolean enabled, boolean measured, boolean scheduled,
            boolean checkpoint, long delay, long interval, boolean evidence) {
        String name = jdbc.queryForObject("SELECT current_database()", String.class);
        assertThat(name).matches("audit_run_[0-9]+");
        return new Settings(source(name).getUrl() + OPTIONS, server.getUsername(), server.getPassword(), name,
                System.getProperty("atlas.audit.test.config"), enabled, measured, scheduled, checkpoint, delay, interval, evidence);
    }

    void plans(Path output) throws Exception {
        var jdbc = copy();
        Files.createDirectories(output);
        int ordinal = 0;
        for (String query : LedgerAuditOracle.QUERIES) {
            String plan = jdbc.queryForObject("EXPLAIN (ANALYZE, BUFFERS, SETTINGS, FORMAT JSON) " + query, String.class);
            Files.writeString(output.resolve(++ordinal + ".json"), plan);
        }
    }

    static Map<String, Object> stats(JdbcTemplate jdbc) {
        var metrics = new LinkedHashMap<>(jdbc.queryForMap("""
                SELECT blks_read, blks_hit, temp_bytes, deadlocks, blk_read_time, blk_write_time,
                       stats_reset::text AS reset, clock_timestamp()::text AS sampled
                FROM pg_stat_database WHERE datname = current_database()
                """));
        metrics.put("statements", jdbc.queryForList("""
                SELECT queryid, calls, total_exec_time, shared_blks_hit, shared_blks_read, temp_blks_read,
                       temp_blks_written, rows, left(query, 96) AS prefix
                FROM pg_stat_statements WHERE dbid = (SELECT oid FROM pg_database WHERE datname = current_database())
                  AND query LIKE 'SELECT % AS check_name,%'
                ORDER BY queryid
                """));
        return metrics;
    }

    @Override
    public void close() {
        server.stop();
    }
}
