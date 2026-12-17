package com.atlas.payment.repository;

import com.atlas.payment.persistence.projection.PaymentRefundResultOutboxRow;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 환불 결과 event outbox의 lease 청구, 전달 표시와 완료 기록. */
@Repository
public class PaymentRefundResultOutboxRepository {
    private final JdbcTemplate jdbc;

    public PaymentRefundResultOutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<PaymentRefundResultOutboxRow> claimDue(UUID leaseToken, Instant now, Instant leaseUntil, int limit) {
        return jdbc.query("""
                WITH due AS (
                    SELECT refund_operation_id FROM payment_refund_result_outbox
                    WHERE status = 'PENDING' AND next_attempt_at <= ?
                      AND (lease_until IS NULL OR lease_until < ?)
                    ORDER BY next_attempt_at, refund_operation_id
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE payment_refund_result_outbox outbox
                SET lease_token = ?, lease_until = ?, attempts = attempts + 1, updated_at = ?
                FROM due
                WHERE outbox.refund_operation_id = due.refund_operation_id
                RETURNING outbox.refund_operation_id, outbox.attempt_id, outbox.result_status,
                    outbox.provider_refund_id, outbox.amount_won, outbox.currency, outbox.aggregate_version,
                    outbox.status, outbox.attempts, outbox.created_at, outbox.lease_token, outbox.last_error_code
                """, PaymentRefundResultOutboxRepository::map, Timestamp.from(now), Timestamp.from(now), limit,
                leaseToken, Timestamp.from(leaseUntil), Timestamp.from(now));
    }

    public boolean markPublished(UUID refundOperationId, UUID leaseToken, Instant now) {
        return jdbc.update("""
                UPDATE payment_refund_result_outbox
                SET status = 'PUBLISHED', lease_token = NULL, lease_until = NULL,
                    last_error_code = NULL, updated_at = ?
                WHERE refund_operation_id = ? AND status = 'PENDING' AND lease_token = ?
                """, Timestamp.from(now), refundOperationId, leaseToken) == 1;
    }

    public boolean defer(UUID refundOperationId, UUID leaseToken, String errorCode, Instant nextAttemptAt,
            Instant now) {
        return jdbc.update("""
                UPDATE payment_refund_result_outbox
                SET lease_token = NULL, lease_until = NULL, next_attempt_at = ?,
                    attempts = GREATEST(attempts - 1, 0), last_error_code = ?, updated_at = ?
                WHERE refund_operation_id = ? AND status = 'PENDING' AND lease_token = ?
                """, Timestamp.from(nextAttemptAt), errorCode, Timestamp.from(now), refundOperationId,
                leaseToken) == 1;
    }

    public boolean markDone(UUID refundOperationId, Instant now) {
        return jdbc.update("""
                UPDATE payment_refund_result_outbox
                SET status = 'DONE', lease_token = NULL, lease_until = NULL,
                    last_error_code = NULL, updated_at = ?
                WHERE refund_operation_id = ? AND status IN ('PENDING', 'PUBLISHED')
                """, Timestamp.from(now), refundOperationId) == 1;
    }

    public Optional<PaymentRefundResultOutboxRow> find(UUID refundOperationId) {
        return jdbc.query("""
                SELECT refund_operation_id, attempt_id, result_status, provider_refund_id, amount_won,
                    currency, aggregate_version, status, attempts, created_at, lease_token, last_error_code
                FROM payment_refund_result_outbox WHERE refund_operation_id = ?
                """, PaymentRefundResultOutboxRepository::map, refundOperationId).stream().findFirst();
    }

    public long pendingCount() {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM payment_refund_result_outbox
                WHERE status = 'PENDING'
                """, Long.class);
        return count == null ? 0 : count;
    }

    public double oldestPendingAgeSeconds() {
        Double seconds = jdbc.queryForObject("""
                SELECT COALESCE(EXTRACT(EPOCH FROM (clock_timestamp() - MIN(created_at))), 0)::float8
                FROM payment_refund_result_outbox
                WHERE status = 'PENDING'
                """, Double.class);
        return seconds == null ? 0 : Math.max(0, seconds);
    }

    private static PaymentRefundResultOutboxRow map(ResultSet rs, int rowNum) throws SQLException {
        return new PaymentRefundResultOutboxRow(
                rs.getObject("refund_operation_id", UUID.class),
                rs.getObject("attempt_id", UUID.class),
                rs.getString("result_status"),
                rs.getString("provider_refund_id"),
                rs.getLong("amount_won"),
                rs.getString("currency"),
                rs.getInt("aggregate_version"),
                rs.getString("status"),
                rs.getInt("attempts"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getObject("lease_token", UUID.class),
                rs.getString("last_error_code"));
    }
}
