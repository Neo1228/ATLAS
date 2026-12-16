package com.atlas.application.service.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.settlement.LedgerAuditOracle;
import com.atlas.settlement.LedgerAuditProbe;
import com.atlas.settlement.repository.SettlementLedgerAuditRepository;
import com.atlas.settlement.service.impl.SettlementLedgerAuditServiceImpl;
import com.atlas.support.SharedPostgresContainer;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** EXP-228. 사례별 새 DB를 사용한다. 수동 호출과 예약 실행은 섞지 않는다. */
@Testcontainers
class LedgerAuditFailureIntegrationTest {
    private static final String LAST = "settlement.ledger.audit.lastrunepochseconds";
    private static final String FAILED = "settlement.ledger.audit.refreshfailures";
    private static final String VIOLATIONS = "settlement.ledger.audit.violations";

    @Container
    final SharedPostgresContainer postgres = SharedPostgresContainer.create();

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicReference<Instant> instant = new AtomicReference<>(Instant.ofEpochSecond(1));
    private DriverManagerDataSource source;
    private JdbcTemplate writer;

    @BeforeEach
    void prepare() {
        source = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        writer = new JdbcTemplate(source);
    }

    private LedgerAuditMetrics metrics(LedgerAuditProbe probe) {
        var repository = new SettlementLedgerAuditRepository(new JdbcTemplate(probe));
        return new LedgerAuditMetrics(() -> new SettlementLedgerAuditServiceImpl(repository,
                Clock.fixed(instant.get(), ZoneOffset.UTC)).audit(), meters);
    }

    private void verify(String scenario, long last) {
        assertThat(meters.get(LAST).gauge().value()).isEqualTo((double) last);
        assertThat(meters.get(VIOLATIONS).gauges()).hasSize(18);
        LedgerAuditOracle.expected(scenario).forEach(row -> assertThat(meters.get(VIOLATIONS)
                .tag("check", row.check()).gauge().value()).as(row.check()).isEqualTo((double) row.violations()));
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 5})
    void separateSnapshotsDistinguishCommitOrderFromMissedFinding(int boundary) throws SQLException {
        var probe = new LedgerAuditProbe(source);
        var metrics = metrics(probe);
        var changed = new AtomicBoolean();
        probe.after((ordinal, statement) -> {
            if (ordinal == boundary && changed.compareAndSet(false, true)) LedgerAuditOracle.commitMismatch(writer);
        });
        try (var first = source.getConnection(); var second = source.getConnection()) {
            try {
                beginSnapshot(first);
                beginSnapshot(second);
                try (var exporter = first.createStatement(); var importer = second.createStatement();
                        var id = exporter.executeQuery("SELECT pg_export_snapshot()")) {
                    assertThat(id.next()).isTrue();
                    String snapshot = id.getString(1);
                    assertThat(snapshot).matches("[0-9a-fA-F-]+");
                    importer.execute("SET TRANSACTION SNAPSHOT '" + snapshot + "'");
                }
                metrics.refresh();
                assertThat(changed).isTrue();
                verify(boundary == 4 ? "committed" : "clean", 1);
                LedgerAuditOracle.assertVector("clean", LedgerAuditOracle.readRaw(first));
                LedgerAuditOracle.assertVector("clean", LedgerAuditOracle.readRaw(second));
            } finally {
                second.rollback();
                first.rollback();
            }
        }
        instant.set(Instant.ofEpochSecond(2));
        metrics.refresh();
        verify("committed", 2);
    }

    private static void beginSnapshot(Connection connection) throws SQLException {
        connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        connection.setReadOnly(true);
        connection.setAutoCommit(false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ninthStatementTimeoutKeepsLastCompleteVector(boolean anomaly) {
        timeout(anomaly, 100);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "ATLAS_AUDIT_1343_MODE", matches = "recovery")
    void fullStatementBudgetCancelsBeforeTenthCheck() {
        timeout(true, 30_000);
    }

    private void timeout(boolean anomaly, int millis) {
        var probe = new LedgerAuditProbe(source);
        var metrics = metrics(probe);
        String scenario = anomaly ? "committed" : "clean";
        if (anomaly) LedgerAuditOracle.commitMismatch(writer);
        metrics.refresh();
        verify(scenario, 1);
        instant.set(Instant.ofEpochSecond(2));
        // 별도의 비풀링 연결이다. 문장 제한은 다른 검사·거래 연결에 전파되지 않는다.
        probe.before((ordinal, statement) -> {
            if (ordinal != 9) return;
            statement.execute("SET statement_timeout = " + millis);
            statement.execute("SELECT pg_sleep(" + (millis / 1000.0 + 0.15) + ")");
        });
        var trace = probe.begin();
        try {
            metrics.refresh();
        } finally {
            probe.end();
        }
        assertThat(trace.queries()).extracting(LedgerAuditProbe.Query::ordinal)
                .containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9);
        assertThat(trace.queries().getLast().state()).isEqualTo("57014");
        assertThat(meters.get(FAILED).counter().count()).isEqualTo(1);
        verify(scenario, 1);
        probe.before((ordinal, statement) -> {});
        metrics.refresh();
        verify(scenario, 2);
        assertThat(meters.get(FAILED).counter().count()).isEqualTo(1);
    }

    @Test
    void exhaustedPoolIsNotAQueryTimeout() throws SQLException {
        try (var pool = new HikariDataSource()) {
            pool.setDataSource(source);
            pool.setMaximumPoolSize(1);
            pool.setConnectionTimeout(500);
            var probe = new LedgerAuditProbe(pool);
            var metrics = metrics(probe);
            metrics.refresh();
            verify("clean", 1);
            instant.set(Instant.ofEpochSecond(2));
            try (var held = pool.getConnection()) {
                assertThat(held.isClosed()).isFalse();
                var trace = probe.begin();
                metrics.refresh();
                probe.end();
                assertThat(trace.acquiredNanos()).isGreaterThanOrEqualTo(490_000_000L);
                assertThat(trace.queries()).isEmpty();
                assertThat(meters.get(FAILED).counter().count()).isEqualTo(1);
                verify("clean", 1);
            }
            metrics.refresh();
            verify("clean", 2);
        }
    }
}
