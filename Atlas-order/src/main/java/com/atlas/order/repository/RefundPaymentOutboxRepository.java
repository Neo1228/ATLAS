package com.atlas.order.repository;

import com.atlas.order.persistence.projection.RefundPaymentOutboxRow;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 환불 provider 실행 event outbox의 enqueue, lease 청구, 전달 표시와 완료 기록. */
@Repository
public class RefundPaymentOutboxRepository {
    private final JdbcTemplate jdbc;

    public RefundPaymentOutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean enqueue(UUID refundId, UUID paymentOperationId, UUID orderId, UUID checkoutId, long amountWon,
            String paymentIdempotencyKey, Instant now) {
        return jdbc.update("""
                INSERT INTO refund_payment_outbox(
                    refund_id, payment_operation_id, order_id, checkout_id, amount_won,
                    payment_idempotency_key, status, next_attempt_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?, ?, ?)
                ON CONFLICT (refund_id) DO NOTHING
                """, refundId, paymentOperationId, orderId, checkoutId, amountWon, paymentIdempotencyKey,
                Timestamp.from(now), Timestamp.from(now), Timestamp.from(now)) == 1;
    }

    public List<RefundPaymentOutboxRow> claimDue(UUID leaseToken, Instant now, Instant leaseUntil, int limit) {
        return jdbc.query("""
                WITH due AS (
                    SELECT refund_id FROM refund_payment_outbox
                    WHERE status = 'PENDING' AND next_attempt_at <= ?
                      AND (lease_until IS NULL OR lease_until < ?)
                    ORDER BY next_attempt_at, refund_id
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE refund_payment_outbox outbox
                SET lease_token = ?, lease_until = ?, attempts = attempts + 1, updated_at = ?
                FROM due
                WHERE outbox.refund_id = due.refund_id
                RETURNING outbox.refund_id, outbox.payment_operation_id, outbox.order_id, outbox.checkout_id,
                    outbox.amount_won, outbox.payment_idempotency_key, outbox.status, outbox.attempts,
                    outbox.created_at, outbox.lease_token, outbox.last_error_code
                """, RefundPaymentOutboxRepository::map, Timestamp.from(now), Timestamp.from(now), limit,
                leaseToken, Timestamp.from(leaseUntil), Timestamp.from(now));
    }

    public boolean markPublished(UUID refundId, UUID leaseToken, Instant now) {
        return jdbc.update("""
                UPDATE refund_payment_outbox
                SET status = 'PUBLISHED', lease_token = NULL, lease_until = NULL,
                    last_error_code = NULL, updated_at = ?
                WHERE refund_id = ? AND status = 'PENDING' AND lease_token = ?
                """, Timestamp.from(now), refundId, leaseToken) == 1;
    }

    public boolean defer(UUID refundId, UUID leaseToken, String errorCode, Instant nextAttemptAt, Instant now) {
        return jdbc.update("""
                UPDATE refund_payment_outbox
                SET lease_token = NULL, lease_until = NULL, next_attempt_at = ?,
                    attempts = GREATEST(attempts - 1, 0), last_error_code = ?, updated_at = ?
                WHERE refund_id = ? AND status = 'PENDING' AND lease_token = ?
                """, Timestamp.from(nextAttemptAt), errorCode, Timestamp.from(now), refundId, leaseToken) == 1;
    }

    public boolean markDone(UUID refundId, Instant now) {
        return jdbc.update("""
                UPDATE refund_payment_outbox
                SET status = 'DONE', lease_token = NULL, lease_until = NULL,
                    last_error_code = NULL, updated_at = ?
                WHERE refund_id = ? AND status IN ('PENDING', 'PUBLISHED')
                """, Timestamp.from(now), refundId) == 1;
    }

    public Optional<RefundPaymentOutboxRow> find(UUID refundId) {
        return jdbc.query("""
                SELECT refund_id, payment_operation_id, order_id, checkout_id, amount_won,
                    payment_idempotency_key, status, attempts, created_at, lease_token, last_error_code
                FROM refund_payment_outbox WHERE refund_id = ?
                """, RefundPaymentOutboxRepository::map, refundId).stream().findFirst();
    }

    public long pendingCount() {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM refund_payment_outbox
                WHERE status = 'PENDING'
                """, Long.class);
        return count == null ? 0 : count;
    }

    public double oldestPendingAgeSeconds() {
        Double seconds = jdbc.queryForObject("""
                SELECT COALESCE(EXTRACT(EPOCH FROM (clock_timestamp() - MIN(created_at))), 0)::float8
                FROM refund_payment_outbox
                WHERE status = 'PENDING'
                """, Double.class);
        return seconds == null ? 0 : Math.max(0, seconds);
    }

    private static RefundPaymentOutboxRow map(ResultSet rs, int rowNum) throws SQLException {
        return new RefundPaymentOutboxRow(
                rs.getObject("refund_id", UUID.class),
                rs.getObject("payment_operation_id", UUID.class),
                rs.getObject("order_id", UUID.class),
                rs.getObject("checkout_id", UUID.class),
                rs.getLong("amount_won"),
                rs.getString("payment_idempotency_key"),
                rs.getString("status"),
                rs.getInt("attempts"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getObject("lease_token", UUID.class),
                rs.getString("last_error_code"));
    }
}
