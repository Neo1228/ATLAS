package com.atlas.settlement.repository;

import com.atlas.settlement.persistence.projection.SettlementProjections.SettlementEntryEvent;
import com.atlas.settlement.persistence.projection.SettlementProjections.PeriodTotalRecord;
import com.atlas.settlement.persistence.projection.SettlementProjections.SellerBalanceRecord;
import com.atlas.settlement.persistence.projection.SettlementEntryChecksum;
import java.sql.Array;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 정산 조회 투영 표(V1)의 쓰기와 읽기. 쓰기는 문장 하나가 항목 삽입, 일별 합, 판매자 잔액을 함께 처리한다.
 *
 * <p>투영 DB는 앱 DB와 다른 PostgreSQL이라 bean이 아니라 {@code SettlementProjectionConfiguration}이 그 DB의
 * DataSource를 받아 이 저장소를 만든다. 트랜잭션도 이 DB의 것이 필요해서 {@link #inTransaction}이 같은 DataSource의
 * 트랜잭션을 연다(앱의 {@code @Transactional}은 앱 DB의 관리자를 쓰므로 이 DB에 닿지 않는다).
 *
 * <p>중복 제거는 {@code ledger_entry_id} 유일 제약이다. 이미 있는 항목은 {@code ON CONFLICT DO NOTHING}으로 건너뛰고,
 * 새로 들어간 행만 합계에 더한다(데이터를 바꾸는 WITH 절은 결과를 읽지 않아도 끝까지 실행된다). 합계는 교환 법칙이 성립하는 덧셈이라 도착 순서가 바뀌어도 같고, 순서가 의미를 갖는
 * 값(적용한 마지막 event_seq, 마지막 recorded_at)은 {@code GREATEST}로 앞으로만 간다.
 */
public class SettlementProjectionRepository {
    /**
     * 항목 한 건의 대사 hash 식. 원본(settlement 모듈의 SettlementEntryEventRepository.ENTRY_HASH_SQL)과 같은 식이다.
     * 한쪽을 바꾸면 다른 쪽도 바꿔야 한다.
     */
    private static final String ENTRY_HASH_SQL = """
            hashtextextended(ledger_entry_id::text || ':' || seller_id::text || ':' || account_code || ':'
                || entry_side || ':' || amount_won::text, 0)""";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public SettlementProjectionRepository(DataSource projectionDataSource) {
        this.jdbc = new JdbcTemplate(projectionDataSource);
        this.transactions = new TransactionTemplate(new DataSourceTransactionManager(projectionDataSource));
    }

    /** 투영 DB의 트랜잭션 하나 안에서 {@code work}를 실행한다. 예외가 나면 롤백한다. */
    public <T> T inTransaction(Supplier<T> work) {
        return transactions.execute(status -> work.get());
    }

    /** 항목을 적용하고 새로 들어간(중복이 아닌) 항목의 id 를 돌려준다. 호출자의 트랜잭션 안에서 실행된다. */
    public List<UUID> applyEntries(List<SettlementEntryEvent> entries) {
        if (entries.isEmpty()) return List.of();
        List<UUID> applied = jdbc.execute((Connection connection) -> {
            try (PreparedStatement statement = connection.prepareStatement(APPLY_SQL)) {
                statement.setArray(1, uuids(connection, entries.stream().map(SettlementEntryEvent::ledgerEntryId)));
                statement.setArray(2, uuids(connection, entries.stream().map(SettlementEntryEvent::sellerId)));
                statement.setArray(3, connection.createArrayOf("text",
                        entries.stream().map(SettlementEntryEvent::accountCode).toArray()));
                statement.setArray(4, connection.createArrayOf("text",
                        entries.stream().map(SettlementEntryEvent::entrySide).toArray()));
                statement.setArray(5, connection.createArrayOf("bigint",
                        entries.stream().map(SettlementEntryEvent::amountWon).toArray()));
                statement.setArray(6, connection.createArrayOf("timestamptz",
                        entries.stream().map(entry -> Timestamp.from(entry.recordedAt())).toArray()));
                statement.setArray(7, connection.createArrayOf("bigint",
                        entries.stream().map(SettlementEntryEvent::txId).toArray()));
                statement.setArray(8, connection.createArrayOf("bigint",
                        entries.stream().map(SettlementEntryEvent::eventSeq).toArray()));
                try (ResultSet resultSet = statement.executeQuery()) {
                    List<UUID> ids = new ArrayList<>();
                    while (resultSet.next()) ids.add(resultSet.getObject("ledger_entry_id", UUID.class));
                    return ids;
                }
            }
        });
        return applied == null ? List.of() : applied;
    }

    /** (from, to] 구간의 투영 쪽 대사 값. 원본의 구간과 같은 순서 키 규칙이다. */
    public SettlementEntryChecksum checksum(UUID sellerId, long fromTxId, long fromEventSeq, long toTxId,
            long toEventSeq) {
        return jdbc.queryForObject("""
                SELECT count(*) AS entry_count,
                       COALESCE(sum(CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END), 0)
                           AS signed_amount,
                       COALESCE(bit_xor(%s), 0) AS entry_hash
                FROM settlement_projection_entry
                WHERE seller_id = ? AND (tx_id, event_seq) > (?, ?) AND (tx_id, event_seq) <= (?, ?)
                """.formatted(ENTRY_HASH_SQL), (rs, rowNumber) -> new SettlementEntryChecksum(sellerId,
                rs.getLong("entry_count"), rs.getLong("signed_amount"), rs.getLong("entry_hash")),
                sellerId, fromTxId, fromEventSeq, toTxId, toEventSeq);
    }

    /** 대사 구간 값이 원본과 다른 구간을 남긴다. 구간은 (from, to] 순서 키다. */
    public void recordDrift(long fromTxId, long fromEventSeq, long toTxId, long toEventSeq,
            SettlementEntryChecksum source, SettlementEntryChecksum projected) {
        jdbc.update("""
                INSERT INTO settlement_projection_drift (seller_id, from_tx_id, from_event_seq, to_tx_id, to_event_seq,
                    source_count, source_signed_won, source_hash, projected_count, projected_signed_won, projected_hash)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (seller_id, from_tx_id, from_event_seq, to_tx_id, to_event_seq) DO NOTHING
                """, source.sellerId(), fromTxId, fromEventSeq, toTxId, toEventSeq, source.entryCount(),
                source.signedAmountWon(), source.entryHash(), projected.entryCount(), projected.signedAmountWon(),
                projected.entryHash());
    }

    /** 투영 대사 불일치가 남아 있는 구간 수. shadow 대사 mismatch 지표다. */
    public long driftCount() {
        Long count = jdbc.queryForObject("SELECT count(*) FROM settlement_projection_drift", Long.class);
        return count == null ? 0 : count;
    }

    public Optional<SellerBalanceRecord> findBalance(UUID sellerId) {
        return jdbc.query("""
                SELECT seller_id, payable_won, reserve_won, fee_won, last_event_seq, last_recorded_at
                FROM settlement_projection_seller
                WHERE seller_id = ?
                """, resultSet -> resultSet.next()
                ? Optional.of(new SellerBalanceRecord(resultSet.getObject("seller_id", UUID.class),
                        resultSet.getLong("payable_won"), resultSet.getLong("reserve_won"),
                        resultSet.getLong("fee_won"), resultSet.getLong("last_event_seq"),
                        resultSet.getTimestamp("last_recorded_at").toInstant()))
                : Optional.empty(), sellerId);
    }

    public List<PeriodTotalRecord> periodTotals(UUID sellerId, LocalDate from, LocalDate to) {
        return jdbc.query("""
                SELECT account_code, entry_side, sum(amount_won) AS amount_won, sum(entry_count) AS entry_count
                FROM settlement_projection_daily
                WHERE seller_id = ? AND day >= ? AND day <= ?
                GROUP BY account_code, entry_side
                ORDER BY account_code, entry_side
                """, (rs, rowNumber) -> new PeriodTotalRecord(rs.getString("account_code"),
                rs.getString("entry_side"), rs.getLong("amount_won"), rs.getLong("entry_count")),
                sellerId, Date.valueOf(from), Date.valueOf(to));
    }

    private static Array uuids(Connection connection, Stream<UUID> values) throws SQLException {
        return connection.createArrayOf("uuid", values.toArray());
    }

    private static final String APPLY_SQL = """
            WITH incoming AS (
                SELECT * FROM unnest(?::uuid[], ?::uuid[], ?::text[], ?::text[], ?::bigint[], ?::timestamptz[],
                                     ?::bigint[], ?::bigint[])
                    AS t(ledger_entry_id, seller_id, account_code, entry_side, amount_won, recorded_at, tx_id, event_seq)
            ), ins AS (
                INSERT INTO settlement_projection_entry
                    (ledger_entry_id, seller_id, account_code, entry_side, amount_won, recorded_at, tx_id, event_seq)
                SELECT ledger_entry_id, seller_id, account_code, entry_side, amount_won, recorded_at, tx_id, event_seq
                FROM incoming
                ON CONFLICT (ledger_entry_id) DO NOTHING
                RETURNING ledger_entry_id, seller_id, account_code, entry_side, amount_won, recorded_at, event_seq
            ), daily AS (
                INSERT INTO settlement_projection_daily AS d
                    (seller_id, day, account_code, entry_side, amount_won, entry_count, last_event_seq)
                SELECT seller_id, (recorded_at AT TIME ZONE 'UTC')::date, account_code, entry_side,
                       sum(amount_won), count(*), max(event_seq)
                FROM ins
                GROUP BY seller_id, (recorded_at AT TIME ZONE 'UTC')::date, account_code, entry_side
                ORDER BY seller_id, (recorded_at AT TIME ZONE 'UTC')::date, account_code, entry_side
                ON CONFLICT (seller_id, day, account_code, entry_side) DO UPDATE
                SET amount_won = d.amount_won + EXCLUDED.amount_won,
                    entry_count = d.entry_count + EXCLUDED.entry_count,
                    last_event_seq = GREATEST(d.last_event_seq, EXCLUDED.last_event_seq)
                RETURNING 1
            ), seller AS (
                INSERT INTO settlement_projection_seller AS s
                    (seller_id, payable_won, reserve_won, fee_won, last_event_seq, last_recorded_at)
                SELECT seller_id,
                    COALESCE(sum(CASE WHEN account_code = 'SELLER_PAYABLE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                    COALESCE(sum(CASE WHEN account_code = 'SELLER_RESERVE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                    COALESCE(sum(CASE WHEN account_code = 'PLATFORM_FEE'
                        THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
                    max(event_seq), max(recorded_at)
                FROM ins
                GROUP BY seller_id
                ORDER BY seller_id
                ON CONFLICT (seller_id) DO UPDATE
                SET payable_won = s.payable_won + EXCLUDED.payable_won,
                    reserve_won = s.reserve_won + EXCLUDED.reserve_won,
                    fee_won = s.fee_won + EXCLUDED.fee_won,
                    last_event_seq = GREATEST(s.last_event_seq, EXCLUDED.last_event_seq),
                    last_recorded_at = GREATEST(s.last_recorded_at, EXCLUDED.last_recorded_at)
                RETURNING 1
            )
            SELECT ledger_entry_id FROM ins
            """;
}
