package com.atlas.order.repository;

import com.atlas.order.model.OrderRefundPaymentStatus;
import com.atlas.order.model.PaymentProcessStatus;
import com.atlas.order.persistence.projection.RefundProcessRecord;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** {@code refund_payment_process}의 단계 완료, lease, 재시도 시각을 관리한다. */
@Repository
public class RefundPaymentProcessRepository {
    private final JdbcTemplate jdbc;

    public RefundPaymentProcessRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean schedule(UUID refundId, UUID paymentOperationId, OrderRefundPaymentStatus outcome,
            int requiredSteps, Instant now) {
        return jdbc.update("""
                INSERT INTO refund_payment_process(refund_id, payment_operation_id, outcome, required_steps,
                    completed_steps, status, next_attempt_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, 0, 'PENDING', ?, ?, ?)
                ON CONFLICT (refund_id) DO UPDATE
                SET required_steps = refund_payment_process.required_steps | EXCLUDED.required_steps,
                    status = 'PENDING',
                    next_attempt_at = EXCLUDED.next_attempt_at,
                    updated_at = EXCLUDED.updated_at
                WHERE refund_payment_process.status <> 'DONE'
                  AND refund_payment_process.lease_token IS NULL
                  AND refund_payment_process.outcome = EXCLUDED.outcome
                """, refundId, paymentOperationId, outcome.name(), requiredSteps, Timestamp.from(now),
                Timestamp.from(now), Timestamp.from(now)) == 1;
    }

    public boolean claim(UUID refundId, UUID leaseToken, Instant now, Instant leaseUntil) {
        return jdbc.update("""
                UPDATE refund_payment_process
                SET lease_token = ?, lease_until = ?, attempts = attempts + 1, updated_at = ?
                WHERE refund_id = ? AND status = 'PENDING'
                  AND next_attempt_at <= ?
                  AND (lease_until IS NULL OR lease_until < ?)
                """, leaseToken, Timestamp.from(leaseUntil), Timestamp.from(now), refundId,
                Timestamp.from(now), Timestamp.from(now)) == 1;
    }

    public Optional<RefundProcessRecord> find(UUID refundId) {
        List<RefundProcessRecord> rows = jdbc.query("""
                SELECT refund_id, payment_operation_id, outcome, required_steps, completed_steps, status,
                       lease_token, lease_until, attempts, next_attempt_at, last_error_code
                FROM refund_payment_process WHERE refund_id = ?
                """, RefundPaymentProcessRepository::map, refundId);
        return rows.stream().findFirst();
    }

    public boolean completeStep(UUID refundId, UUID leaseToken, int stepBit, Instant now) {
        return jdbc.update("""
                UPDATE refund_payment_process
                SET completed_steps = completed_steps | ?, updated_at = ?, last_error_code = NULL
                WHERE refund_id = ? AND status = 'PENDING' AND lease_token = ?
                """, stepBit, Timestamp.from(now), refundId, leaseToken) == 1;
    }

    public boolean markDone(UUID refundId, UUID leaseToken, Instant now) {
        return jdbc.update("""
                UPDATE refund_payment_process
                SET status = 'DONE', lease_token = NULL, lease_until = NULL, updated_at = ?
                WHERE refund_id = ? AND status = 'PENDING' AND lease_token = ?
                """, Timestamp.from(now), refundId, leaseToken) == 1;
    }

    public boolean fail(UUID refundId, UUID leaseToken, String errorCode, Instant nextAttemptAt, Instant now,
            int maxAttempts) {
        return jdbc.update("""
                UPDATE refund_payment_process
                SET status = CASE WHEN attempts >= ? THEN 'FAILED' ELSE 'PENDING' END,
                    lease_token = NULL, lease_until = NULL, next_attempt_at = ?,
                    last_error_code = ?, updated_at = ?
                WHERE refund_id = ? AND status = 'PENDING' AND lease_token = ?
                """, maxAttempts, Timestamp.from(nextAttemptAt), errorCode, Timestamp.from(now), refundId,
                leaseToken) == 1;
    }

    public List<UUID> dueRefundIds(int limit, Instant now) {
        return jdbc.query("""
                SELECT refund_id FROM refund_payment_process
                WHERE status = 'PENDING' AND next_attempt_at <= ?
                  AND (lease_until IS NULL OR lease_until < ?)
                ORDER BY next_attempt_at, refund_id LIMIT ?
                """, (rs, rowNum) -> rs.getObject("refund_id", UUID.class), Timestamp.from(now),
                Timestamp.from(now), limit);
    }

    public long pendingCount() {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM refund_payment_process WHERE status = 'PENDING'", Long.class);
        return count == null ? 0 : count;
    }

    private static RefundProcessRecord map(ResultSet rs, int rowNum) throws SQLException {
        Timestamp leaseUntil = rs.getTimestamp("lease_until");
        Timestamp nextAttempt = rs.getTimestamp("next_attempt_at");
        return new RefundProcessRecord(rs.getObject("refund_id", UUID.class),
                rs.getObject("payment_operation_id", UUID.class),
                OrderRefundPaymentStatus.valueOf(rs.getString("outcome")),
                rs.getInt("required_steps"), rs.getInt("completed_steps"),
                PaymentProcessStatus.valueOf(rs.getString("status")), rs.getObject("lease_token", UUID.class),
                leaseUntil == null ? null : leaseUntil.toInstant(), rs.getInt("attempts"),
                nextAttempt == null ? null : nextAttempt.toInstant(), rs.getString("last_error_code"));
    }
}
