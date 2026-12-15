package com.atlas.application.repository;

import com.atlas.application.persistence.projection.ReconciliationDrift;
import com.atlas.application.persistence.projection.ReconciliationFindingRow;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ReconciliationFindingRepository {
    private static final String DRIFT_QUERY = """
            SELECT 'ORDER_REFUND_PAYMENT_JOURNAL_MISMATCH' AS check_name,
                   'ORDER_REFUND' AS source_type,
                   r.refund_id::text AS source_id
            FROM order_refund_request r
            JOIN payment_refund_operation p ON p.refund_operation_id = r.payment_refund_operation_id
            LEFT JOIN settlement_journal j ON j.source_refund_id = r.refund_id
            WHERE r.payment_refund_status = 'COMPLETED'
              AND (j.journal_id IS NULL OR j.gross_amount_won <> r.amount_won OR j.seller_id <> r.seller_id)
            UNION ALL
            SELECT 'CAPTURE_WITHOUT_SETTLEMENT_JOURNAL' AS check_name,
                   'PAYMENT_ATTEMPT' AS source_type,
                   a.attempt_id::text AS source_id
            FROM payment_attempt a
            WHERE a.state = 'CAPTURED' AND a.order_id IS NOT NULL
              AND NOT EXISTS (SELECT 1 FROM settlement_journal j WHERE j.source_attempt_id = a.attempt_id)
            UNION ALL
            SELECT 'SETTLEMENT_JOURNAL_WITHOUT_PAYMENT_ATTEMPT' AS check_name,
                   'SETTLEMENT_JOURNAL' AS source_type,
                   j.journal_id::text AS source_id
            FROM settlement_journal j
            WHERE j.source_attempt_id IS NOT NULL
              AND NOT EXISTS (SELECT 1 FROM payment_attempt a WHERE a.attempt_id = j.source_attempt_id)
            """;

    private final JdbcTemplate jdbc;

    public ReconciliationFindingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<ReconciliationDrift> findDrifts() {
        return jdbc.query(DRIFT_QUERY, (result, rowNumber) -> new ReconciliationDrift(
                result.getString("check_name"), result.getString("source_type"), result.getString("source_id")));
    }

    public void upsert(ReconciliationDrift drift, Instant seenAt) {
        jdbc.update("""
                INSERT INTO reconciliation_finding
                    (finding_id, check_name, source_type, source_id, first_seen_at, last_seen_at, status)
                VALUES (?, ?, ?, ?, ?, ?, 'OPEN')
                ON CONFLICT (check_name, source_type, source_id) DO UPDATE
                SET last_seen_at = EXCLUDED.last_seen_at,
                    status = 'OPEN',
                    resolved_by = NULL,
                    resolved_at = NULL,
                    resolution_note = NULL
                """, UUID.randomUUID(), drift.checkName(), drift.sourceType(), drift.sourceId(),
                Timestamp.from(seenAt), Timestamp.from(seenAt));
    }

    public List<ReconciliationFindingRow> findPage(int limit, int offset) {
        return jdbc.query("""
                SELECT finding_id, check_name, source_type, source_id, first_seen_at, last_seen_at, status,
                       resolved_by, resolved_at, resolution_note
                FROM reconciliation_finding
                ORDER BY CASE status WHEN 'OPEN' THEN 0 ELSE 1 END, last_seen_at DESC, finding_id
                LIMIT ? OFFSET ?
                """, (result, rowNumber) -> new ReconciliationFindingRow(
                result.getObject("finding_id", UUID.class),
                result.getString("check_name"),
                result.getString("source_type"),
                result.getString("source_id"),
                result.getTimestamp("first_seen_at").toInstant(),
                result.getTimestamp("last_seen_at").toInstant(),
                result.getString("status"),
                result.getString("resolved_by"),
                result.getTimestamp("resolved_at") == null ? null : result.getTimestamp("resolved_at").toInstant(),
                result.getString("resolution_note")), limit, offset);
    }

    public long count() {
        return jdbc.queryForObject("SELECT count(*) FROM reconciliation_finding", Long.class);
    }

    public Optional<ReconciliationFindingRow> findOpenForUpdate(UUID findingId) {
        return jdbc.query("""
                SELECT finding_id, check_name, source_type, source_id, first_seen_at, last_seen_at, status,
                       resolved_by, resolved_at, resolution_note
                FROM reconciliation_finding
                WHERE finding_id = ? AND status = 'OPEN'
                FOR UPDATE
                """, (result, rowNumber) -> new ReconciliationFindingRow(
                result.getObject("finding_id", UUID.class),
                result.getString("check_name"),
                result.getString("source_type"),
                result.getString("source_id"),
                result.getTimestamp("first_seen_at").toInstant(),
                result.getTimestamp("last_seen_at").toInstant(),
                result.getString("status"),
                result.getString("resolved_by"),
                result.getTimestamp("resolved_at") == null ? null : result.getTimestamp("resolved_at").toInstant(),
                result.getString("resolution_note")), findingId).stream().findFirst();
    }

    public boolean resolve(UUID findingId, String actor, String note, Instant resolvedAt) {
        return jdbc.update("""
                UPDATE reconciliation_finding
                SET status = 'RESOLVED', resolved_by = ?, resolved_at = ?, resolution_note = ?
                WHERE finding_id = ? AND status = 'OPEN'
                """, actor, Timestamp.from(resolvedAt), note, findingId) == 1;
    }

    public void recordResolutionAudit(UUID findingId, String actor, String note, Instant occurredAt) {
        jdbc.update("""
                INSERT INTO domain_audit_event(occurred_at, source_table, source_id, event_type, aggregate_type,
                                               aggregate_id, actor, payload)
                VALUES (?, 'reconciliation_finding', ?, 'RECONCILIATION_FINDING_RESOLVED',
                        'reconciliation_finding', ?, ?, jsonb_build_object('note', ?::text))
                """, Timestamp.from(occurredAt), findingId.toString(), findingId.toString(), actor, note);
    }
}
