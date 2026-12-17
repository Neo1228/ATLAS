package com.atlas.settlement.repository;

import com.atlas.settlement.persistence.projection.SettlementEntryChecksum;
import com.atlas.settlement.persistence.projection.SettlementProjections.SettlementEntryEvent;
import com.atlas.settlement.persistence.projection.SettlementProjections.SettlementEntryEventCursor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * 원장 항목 이벤트 로그(V41)를 relay cursor 로 읽는다. DB만 다룬다(ADR-0167).
 *
 * <p>읽기는 항상 {@code tx_id < pg_snapshot_xmin(pg_current_snapshot())} 행으로 제한하고 ({@code tx_id}, {@code event_seq})
 * 순으로 돌려준다(ADR-0067과 같은 이유: identity 값만으로 cursor 를 만들면 늦게 커밋되는 낮은 시퀀스를 건너뛴다).
 * 항목의 계정·금액은 이벤트 행에 복사하지 않고 추가 전용 원장({@code settlement_entry})에서 join 한다.
 */
@Repository
public class SettlementEntryEventRepository {
    private static final int MAX_GROUP_LENGTH = 64;
    /**
     * 항목 한 건의 대사 hash. 투영 DB(settlement_projection_entry)의 대사 질의가 같은 식을 쓴다. 한쪽을 바꾸면 다른 쪽도
     * 바꿔야 하며, 두 식이 같다는 것을 통합 시험이 지킨다.
     */
    static final String ENTRY_HASH_SQL = """
            hashtextextended(n.entry_id::text || ':' || n.seller_id::text || ':' || n.account_code || ':'
                || n.entry_side || ':' || n.amount_won::text, 0)""";
    private static final RowMapper<SettlementEntryEvent> EVENT_MAPPER = SettlementEntryEventRepository::mapEvent;

    private final JdbcTemplate jdbc;

    public SettlementEntryEventRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** cursor 뒤의 이벤트 중 horizon 아래에 있는 것만 최대 limit건 반환한다. cursor 는 옮기지 않는다. */
    @Transactional(readOnly = true)
    public List<SettlementEntryEvent> readEvents(SettlementEntryEventCursor cursor, int limit) {
        if (limit < 1 || limit > 10_000) throw new IllegalArgumentException("Invalid event read limit");
        return jdbc.query("""
                SELECT e.event_seq, CAST(e.tx_id AS text) AS tx_id, e.ledger_entry_id, e.seller_id, n.journal_id,
                       n.account_code, n.entry_side, n.amount_won, n.recorded_at, e.occurred_at
                FROM settlement_entry_event e
                JOIN settlement_entry n ON n.entry_id = e.ledger_entry_id
                WHERE e.tx_id < pg_snapshot_xmin(pg_current_snapshot())
                  AND (e.tx_id, e.event_seq) > (CAST(CAST(? AS text) AS xid8), ?)
                ORDER BY e.tx_id, e.event_seq
                LIMIT ?
                """, EVENT_MAPPER, cursor.txId(), cursor.eventSeq(), limit);
    }

    /**
     * (fromTx, fromSeq] ~ (toTx, toSeq] 구간의 판매자별 대사 값을 원장 항목에서 계산한다. 구간의 끝은 relay 가 방금 읽은
     * 안전한 끝이라 구간 안의 모든 항목이 이미 커밋돼 있다.
     */
    @Transactional(readOnly = true)
    public List<SettlementEntryChecksum> checksums(long fromTx, long fromSeq, long toTx, long toSeq) {
        return jdbc.query("""
                SELECT e.seller_id, count(*) AS entry_count,
                       COALESCE(sum(CASE WHEN n.entry_side = 'CREDIT' THEN n.amount_won ELSE -n.amount_won END), 0)
                           AS signed_amount,
                       COALESCE(bit_xor(%s), 0) AS entry_hash
                FROM settlement_entry_event e
                JOIN settlement_entry n ON n.entry_id = e.ledger_entry_id
                WHERE (e.tx_id, e.event_seq) > (CAST(CAST(? AS text) AS xid8), ?)
                  AND (e.tx_id, e.event_seq) <= (CAST(CAST(? AS text) AS xid8), ?)
                GROUP BY e.seller_id
                ORDER BY e.seller_id
                """.formatted(ENTRY_HASH_SQL), (rs, rowNumber) -> new SettlementEntryChecksum(
                rs.getObject("seller_id", UUID.class), rs.getLong("entry_count"), rs.getLong("signed_amount"),
                rs.getLong("entry_hash")), fromTx, fromSeq, toTx, toSeq);
    }

    /**
     * relay lease 를 얻는다. lease 가 비었거나 만료된 경우에만 성공하고, 행이 없으면 처음부터 읽는 cursor 행을 만든다.
     * 짧은 트랜잭션 하나로 끝나며 전송 동안 아무 것도 잡고 있지 않는다.
     */
    @Transactional
    public boolean claimLease(String consumerGroup, UUID leaseToken, Duration leaseDuration) {
        validate(consumerGroup);
        return jdbc.update("""
                INSERT INTO settlement_entry_event_cursor (
                    consumer_group, last_tx_id, last_event_seq, lease_token, lease_until, updated_at
                ) VALUES (?, CAST('0' AS xid8), 0, ?, clock_timestamp() + make_interval(secs => ?),
                          clock_timestamp())
                ON CONFLICT (consumer_group) DO UPDATE
                SET lease_token = EXCLUDED.lease_token,
                    lease_until = EXCLUDED.lease_until
                WHERE settlement_entry_event_cursor.lease_until IS NULL
                   OR settlement_entry_event_cursor.lease_until < clock_timestamp()
                """, consumerGroup, leaseToken, leaseDuration.toMillis() / 1000.0) == 1;
    }

    /** lease 를 쥔 쪽이 읽은 cursor 와 대사 구간의 끝. 대사 간격이 지났는지는 DB 시계로 판단한다. */
    @Transactional(readOnly = true)
    public SettlementEntryEventCursor cursor(String consumerGroup, Duration checksumInterval) {
        validate(consumerGroup);
        return jdbc.query("""
                SELECT CAST(last_tx_id AS text) AS last_tx_id, last_event_seq,
                       CAST(checksum_tx_id AS text) AS checksum_tx_id, checksum_event_seq,
                       checksum_at <= clock_timestamp() - make_interval(secs => ?) AS checksum_due
                FROM settlement_entry_event_cursor
                WHERE consumer_group = ?
                """, rs -> rs.next()
                ? new SettlementEntryEventCursor(Long.parseLong(rs.getString("last_tx_id")),
                        rs.getLong("last_event_seq"), Long.parseLong(rs.getString("checksum_tx_id")),
                        rs.getLong("checksum_event_seq"), rs.getBoolean("checksum_due"))
                : SettlementEntryEventCursor.START, checksumInterval.toMillis() / 1000.0, consumerGroup);
    }

    /**
     * lease 를 쥔 쪽만 (txId, eventSeq)까지 cursor 를 옮기고 lease 를 반납한다. lease 를 빼앗겼다면 0행이라 false 를 반환하며,
     * 그 경우 호출자는 결과를 버려야 한다(다른 relay 가 같은 이벤트를 이어서 보낸다). checksumsSent 면 대사 구간의 끝도 같은 곳으로
     * 옮긴다.
     */
    @Transactional
    public boolean advanceFenced(String consumerGroup, long txId, long eventSeq, boolean checksumsSent,
            UUID leaseToken) {
        validate(consumerGroup);
        return jdbc.update("""
                UPDATE settlement_entry_event_cursor
                SET last_tx_id = CAST(CAST(? AS text) AS xid8),
                    last_event_seq = ?,
                    checksum_tx_id = CASE WHEN ? THEN CAST(CAST(? AS text) AS xid8) ELSE checksum_tx_id END,
                    checksum_event_seq = CASE WHEN ? THEN ? ELSE checksum_event_seq END,
                    checksum_at = CASE WHEN ? THEN clock_timestamp() ELSE checksum_at END,
                    lease_token = NULL,
                    lease_until = NULL,
                    updated_at = clock_timestamp()
                WHERE consumer_group = ? AND lease_token = ? AND lease_until > clock_timestamp()
                """, txId, eventSeq, checksumsSent, txId, checksumsSent, eventSeq, checksumsSent, consumerGroup,
                leaseToken) == 1;
    }

    /** 전송할 것이 없거나 전송이 실패했을 때 lease 를 바로 반납한다. 토큰이 다르면 아무것도 하지 않는다. */
    @Transactional
    public void releaseLease(String consumerGroup, UUID leaseToken) {
        validate(consumerGroup);
        jdbc.update("""
                UPDATE settlement_entry_event_cursor
                SET lease_token = NULL, lease_until = NULL
                WHERE consumer_group = ? AND lease_token = ?
                """, consumerGroup, leaseToken);
    }

    @Transactional(readOnly = true)
    public long lagEvents(String consumerGroup) {
        validate(consumerGroup);
        SettlementEntryEventCursor cursor = cursor(consumerGroup, Duration.ZERO);
        Long lag = jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM settlement_entry_event e
                WHERE (e.tx_id, e.event_seq) > (CAST(CAST(? AS text) AS xid8), ?)
                """, Long.class, cursor.txId(), cursor.eventSeq());
        return lag == null ? 0L : lag;
    }

    /** relay cursor 뒤에 남은 이벤트 중 가장 오래된 것의 나이(초). backlog가 없으면 0. */
    @Transactional(readOnly = true)
    public double oldestLagSeconds(String consumerGroup) {
        validate(consumerGroup);
        SettlementEntryEventCursor cursor = cursor(consumerGroup, Duration.ZERO);
        Double seconds = jdbc.queryForObject("""
                SELECT COALESCE(EXTRACT(EPOCH FROM (clock_timestamp() - MIN(e.occurred_at))), 0)::float8
                FROM settlement_entry_event e
                WHERE (e.tx_id, e.event_seq) > (CAST(CAST(? AS text) AS xid8), ?)
                """, Double.class, cursor.txId(), cursor.eventSeq());
        return seconds == null ? 0.0 : Math.max(0.0, seconds);
    }

    @Transactional(readOnly = true)
    public double stalledSeconds() {
        Double seconds = jdbc.queryForObject("""
                SELECT COALESCE(EXTRACT(EPOCH FROM (clock_timestamp() - MIN(e.occurred_at))), 0)::float8
                FROM settlement_entry_event e
                WHERE e.tx_id >= pg_snapshot_xmin(pg_current_snapshot())
                """, Double.class);
        return seconds == null ? 0.0 : Math.max(0.0, seconds);
    }

    /** coverage audit 의 이전 끝(entry_id). 행이 없으면 0 UUID(처음부터). */
    @Transactional(readOnly = true)
    public UUID auditCursor(String consumerGroup) {
        validate(consumerGroup);
        return jdbc.query("SELECT audit_entry_id FROM settlement_entry_event_cursor WHERE consumer_group = ?",
                rs -> rs.next() ? rs.getObject("audit_entry_id", UUID.class) : new UUID(0L, 0L), consumerGroup);
    }

    /**
     * [from, to) 의 판매자 항목 중 이벤트가 없는 항목 수. 항목과 이벤트는 같은 트랜잭션에서 쓰이므로 항목이 보이면 이벤트도
     * 보인다(커밋 가시성 규칙이 따로 필요 없다). 0이 아니면 트리거가 꺼졌거나 이벤트 기록 없이 항목이 들어간 것이다.
     */
    @Transactional(readOnly = true)
    public long uneventedEntries(UUID from, UUID to) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM settlement_entry n
                WHERE n.entry_id >= ? AND n.entry_id < ? AND n.seller_id IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM settlement_entry_event e WHERE e.ledger_entry_id = n.entry_id)
                """, Long.class, from, to);
        return count == null ? 0L : count;
    }

    @Transactional
    public void advanceAudit(String consumerGroup, UUID to) {
        validate(consumerGroup);
        jdbc.update("""
                INSERT INTO settlement_entry_event_cursor (consumer_group, last_tx_id, last_event_seq, audit_entry_id)
                VALUES (?, CAST('0' AS xid8), 0, ?)
                ON CONFLICT (consumer_group) DO UPDATE SET audit_entry_id = EXCLUDED.audit_entry_id
                WHERE settlement_entry_event_cursor.audit_entry_id < EXCLUDED.audit_entry_id
                """, consumerGroup, to);
    }

    private static void validate(String consumerGroup) {
        if (consumerGroup == null || consumerGroup.isBlank() || consumerGroup.length() > MAX_GROUP_LENGTH) {
            throw new IllegalArgumentException("Invalid event consumer group");
        }
    }

    private static SettlementEntryEvent mapEvent(ResultSet rs, int rowNumber) throws SQLException {
        return new SettlementEntryEvent(rs.getLong("event_seq"), Long.parseLong(rs.getString("tx_id")),
                rs.getObject("ledger_entry_id", UUID.class), rs.getObject("seller_id", UUID.class),
                rs.getObject("journal_id", UUID.class), rs.getString("account_code"), rs.getString("entry_side"),
                rs.getLong("amount_won"), rs.getTimestamp("recorded_at").toInstant(),
                rs.getTimestamp("occurred_at").toInstant());
    }
}
