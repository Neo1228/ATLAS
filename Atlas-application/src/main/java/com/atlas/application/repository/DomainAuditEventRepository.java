package com.atlas.application.repository;

import com.atlas.application.persistence.projection.DomainAuditEventRow;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * 감사 로그({@code domain_audit_event})를 Kafka relay가 읽는 cursor와 lease(V42, ADR-0102 후속, ADR-0169).
 *
 * <p>읽기 규칙은 ADR-0067과 같다. {@code tx_id < pg_snapshot_xmin(pg_current_snapshot())} 아래만 읽고
 * ({@code tx_id}, {@code event_id}) 순으로 돌려주므로 늦게 커밋되는 낮은 transaction의 행을 건너뛰지 않는다. 전송은
 * lease를 쥔 relay 하나만 하고, cursor는 전송이 끝난 뒤 같은 lease일 때만 앞으로 간다.
 */
@Repository
public class DomainAuditEventRepository {
    private final JdbcTemplate jdbc;

    public DomainAuditEventRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static void validate(String group) {
        if (group == null || group.isBlank() || group.length() > 128) {
            throw new IllegalArgumentException("Invalid audit relay consumer group");
        }
    }

    /** lease가 비었거나 만료됐을 때만 얻는다. cursor 행이 없으면 처음부터 읽는 행을 만든다. */
    @Transactional
    public boolean claimLease(String group, UUID leaseToken, Duration leaseDuration) {
        validate(group);
        return jdbc.update("""
                INSERT INTO domain_audit_event_relay_cursor (consumer_group, lease_token, lease_until)
                VALUES (?, ?, clock_timestamp() + make_interval(secs => ?))
                ON CONFLICT (consumer_group) DO UPDATE
                SET lease_token = EXCLUDED.lease_token, lease_until = EXCLUDED.lease_until
                WHERE domain_audit_event_relay_cursor.lease_until IS NULL
                   OR domain_audit_event_relay_cursor.lease_until < clock_timestamp()
                """, group, leaseToken, leaseDuration.toMillis() / 1000.0) == 1;
    }

    @Transactional(readOnly = true)
    public List<DomainAuditEventRow> readNext(String group, int limit) {
        validate(group);
        return jdbc.query("""
                SELECT e.event_id::text AS event_id, CAST(e.tx_id AS text) AS tx_id, e.occurred_at::text AS occurred_at,
                       e.source_table, e.source_id, e.event_type, e.aggregate_type, e.aggregate_id, e.actor,
                       e.payload::text AS payload
                FROM domain_audit_event e, domain_audit_event_relay_cursor c
                WHERE c.consumer_group = ?
                  AND e.tx_id < pg_snapshot_xmin(pg_current_snapshot())
                  AND e.tx_id >= c.last_tx_id
                  AND (e.tx_id, e.event_id) > (c.last_tx_id, c.last_event_id)
                ORDER BY e.tx_id, e.event_id
                LIMIT ?
                """, (row, number) -> new DomainAuditEventRow(row.getString("event_id"), row.getString("tx_id"),
                row.getString("occurred_at"), row.getString("source_table"), row.getString("source_id"),
                row.getString("event_type"), row.getString("aggregate_type"), row.getString("aggregate_id"),
                row.getString("actor"), row.getString("payload")), group, limit);
    }

    /** lease를 쥔 쪽만 last까지 cursor를 옮기고 lease를 반납한다. lease를 빼앗겼으면 false다. */
    @Transactional
    public boolean advanceFenced(String group, DomainAuditEventRow last, UUID leaseToken) {
        validate(group);
        return jdbc.update("""
                UPDATE domain_audit_event_relay_cursor
                SET last_tx_id = CAST(? AS xid8), last_event_id = CAST(? AS uuid), lease_token = NULL, lease_until = NULL,
                    updated_at = clock_timestamp()
                WHERE consumer_group = ? AND lease_token = ?
                """, last.txId(), last.eventId(), group, leaseToken) == 1;
    }

    @Transactional
    public void releaseLease(String group, UUID leaseToken) {
        validate(group);
        jdbc.update("""
                UPDATE domain_audit_event_relay_cursor SET lease_token = NULL, lease_until = NULL
                WHERE consumer_group = ? AND lease_token = ?
                """, group, leaseToken);
    }
}
