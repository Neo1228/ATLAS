package com.atlas.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.settlement.repository.SettlementBalanceCheckpointRepository;
import com.atlas.settlement.service.impl.SettlementBalanceCheckpointServiceImpl;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 합성 입력과 실제 확정 경계. 과거 거래는 같은 스키마에 넣고 동적 거래는 주문 서비스로만 확정한다. */
final class LedgerAuditDataset {
    static final long SECOND = 1_000_000_000L;
    static final long SEED = 13_430_001L;
    private static final String SQL = LedgerAuditOracle.resource(LedgerAuditOracle.ROOT + "seed.sql");
    private static final String VERIFY = LedgerAuditOracle.resource(LedgerAuditOracle.ROOT + "verify.sql");

    record Job(int seq, String kind, long dueOffsetNanos, UUID orderId, UUID attemptId, UUID operationId, UUID refundId) {
    }

    record Dataset(long seed, int journalCount, int sellers, String distribution, String inputDigest) {
    }

    final Dataset input;
    final int warm;
    final int pairs;
    final int singles;
    final int refunds;
    final int rate;
    final List<Job> jobs;

    LedgerAuditDataset(long seed, int size, int rate, int warmSeconds, int seconds, boolean skew) {
        if (size < 1000 || size % 100 != 0 || rate <= 0 || rate % 2 != 0 || seconds < 1 || warmSeconds < 0) {
            throw new IllegalArgumentException("원장 규모 또는 도착표 오류");
        }
        this.rate = rate;
        warm = rate * warmSeconds;
        pairs = rate * (warmSeconds + seconds) / 2;
        singles = size * 80 / 100 - warm / 2;
        refunds = size * 9 / 100 - warm / 2;
        if (refunds < 1 || refunds + pairs > singles) throw new IllegalArgumentException("선행 매입 부족");
        var arrivals = new ArrayList<Job>();
        for (int seq = 0; seq < pairs * 2; seq++) {
            boolean capture = seq % 2 == 0;
            int index = (capture ? singles : refunds) + 1 + seq / 2;
            arrivals.add(new Job(seq, capture ? "capture" : "refund", seq * SECOND / rate,
                    id(seed, "order", index), id(seed, "attempt", index),
                    capture ? null : id(seed, "operation", index), capture ? null : id(seed, "refund", index)));
        }
        jobs = List.copyOf(arrivals);
        input = new Dataset(seed, size, 100, skew ? "skew" : "uniform",
                hash(SQL + VERIFY + seed + ":" + size + ":" + rate + ":" + skew + ":" + jobs));
    }

    static String hash(String value) {
        return HexFormat.of().formatHex(digest("SHA-256", value));
    }

    // PostgreSQL md5(text)::uuid와 같은 바이트다. nameUUIDFromBytes는 버전 비트를 바꾼다.
    private static UUID id(long seed, String label, int index) {
        var buffer = ByteBuffer.wrap(digest("MD5", seed + ":" + label + ":" + index));
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    private static byte[] digest(String algorithm, String value) {
        try {
            return MessageDigest.getInstance(algorithm).digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    Map<String, Object> load(DataSource source) throws SQLException {
        var jdbc = new JdbcTemplate(source);
        var sections = SQL.split("(?m)^-- (?:setup|batch|complete)$");
        assertThat(sections).hasSize(4);
        assertThat(journals(jdbc)).isZero();
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute(sections[0]);
            try (var insert = connection.prepareStatement("INSERT INTO audit_input VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0)")) {
                insert.setLong(1, input.seed());
                insert.setInt(2, singles);
                insert.setInt(3, input.journalCount() / 10);
                insert.setInt(4, refunds);
                insert.setInt(5, input.journalCount() / 100);
                insert.setInt(6, pairs);
                insert.setBoolean(7, "skew".equals(input.distribution()));
                insert.executeUpdate();
            }
            statement.execute(sections[1]);
            connection.commit();
            for (int first = 1; first <= singles + pairs; first += 2000) {
                statement.executeUpdate("UPDATE audit_input SET first_index=" + first + ", last_index=" + (first + 1999));
                statement.execute(sections[2]);
                connection.commit();
            }
            statement.execute(sections[3]);
            connection.commit();
        }
        assertThat(journals(jdbc)).isEqualTo(input.journalCount() - warm);
        var checkpoint = new SettlementBalanceCheckpointServiceImpl(new SettlementBalanceCheckpointRepository(jdbc));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        int batches = 0;
        boolean more;
        do {
            more = Boolean.TRUE.equals(tx.execute(status -> checkpoint.foldOnce(10_000, Duration.ofMinutes(5))));
            if (++batches > 10 + input.journalCount() / 1000) throw new IllegalStateException("마감 정체");
        } while (batches < 2 || more);
        Map<String, Object> cardinality = new LinkedHashMap<>(jdbc.queryForMap("""
                SELECT count(*) AS entries, count(*) FILTER (WHERE e.entry_id < c.entry_id) AS folded,
                       count(DISTINCT seller_id) AS sellers, sum(amount_won)::bigint AS entry_won,
                       (SELECT count(*) FROM order_item) AS lines,
                       (SELECT count(*) FROM payment_attempt) AS attempts,
                       (SELECT count(*) FROM order_refund_request) AS refunds,
                       (SELECT count(*) FROM settlement_seller_allocation) AS allocations,
                       (SELECT count(*) FROM settlement_payout) AS payouts
                FROM settlement_entry e CROSS JOIN settlement_balance_checkpoint_cursor c
                """));
        assertThat(cardinality.get("folded")).isEqualTo(cardinality.get("entries"));
        assertThat(cardinality.get("sellers")).isEqualTo(100L);
        cardinality.put("lagSeconds", checkpoint.cursorLagSeconds());
        cardinality.put("sellerCounts", jdbc.queryForList("""
                SELECT count(*) AS captures FROM settlement_journal
                WHERE source_attempt_id IS NOT NULL AND seller_id IS NOT NULL GROUP BY seller_id ORDER BY seller_id
                """, Long.class));
        try (var connection = source.getConnection()) {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            LedgerAuditOracle.assertVector("clean", LedgerAuditOracle.readRaw(connection));
            connection.rollback();
        }
        return cardinality;
    }

    long journals(JdbcTemplate jdbc) {
        return jdbc.queryForObject("SELECT count(*) FROM settlement_journal", Long.class);
    }

    List<Boolean> verify(JdbcTemplate jdbc) {
        List<Boolean> checks = jdbc.query(VERIFY, (rows, index) -> {
            assertThat(rows.getInt("seq")).isEqualTo(index);
            return rows.getBoolean("ok");
        }, input.seed(), singles, refunds, pairs);
        assertThat(checks).hasSize(jobs.size());
        return checks;
    }
}
