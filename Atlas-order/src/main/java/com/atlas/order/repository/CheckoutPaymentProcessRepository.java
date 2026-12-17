package com.atlas.order.repository;

import com.atlas.order.model.PaymentProcessOutcome;
import com.atlas.order.model.PaymentProcessStatus;
import com.atlas.order.persistence.projection.CheckoutPaymentProcessRecord;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** {@code checkout_payment_process}의 단계 완료, lease, 재시도 시각을 관리한다. */
@Repository
public class CheckoutPaymentProcessRepository {
    private final JdbcTemplate jdbc;

    public CheckoutPaymentProcessRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean schedule(UUID checkoutId, UUID attemptId, PaymentProcessOutcome outcome, int requiredSteps,
            Instant now) {
        return jdbc.update("""
                INSERT INTO checkout_payment_process(checkout_id, attempt_id, outcome, required_steps, completed_steps,
                    status, next_attempt_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, 0, 'PENDING', ?, ?, ?)
                ON CONFLICT (checkout_id) DO UPDATE
                SET attempt_id = COALESCE(checkout_payment_process.attempt_id, EXCLUDED.attempt_id),
                    required_steps = checkout_payment_process.required_steps | EXCLUDED.required_steps,
                    status = 'PENDING',
                    next_attempt_at = EXCLUDED.next_attempt_at,
                    updated_at = EXCLUDED.updated_at
                WHERE checkout_payment_process.status <> 'DONE'
                  AND checkout_payment_process.lease_token IS NULL
                  AND checkout_payment_process.outcome = EXCLUDED.outcome
                """, checkoutId, attemptId, outcome.name(), requiredSteps, Timestamp.from(now),
                Timestamp.from(now), Timestamp.from(now)) == 1;
    }

    public boolean claim(UUID checkoutId, UUID leaseToken, Instant now, Instant leaseUntil) {
        return jdbc.update("""
                UPDATE checkout_payment_process
                SET lease_token = ?, lease_until = ?, attempts = attempts + 1, updated_at = ?
                WHERE checkout_id = ? AND status = 'PENDING'
                  AND next_attempt_at <= ?
                  AND (lease_until IS NULL OR lease_until < ?)
                """, leaseToken, Timestamp.from(leaseUntil), Timestamp.from(now), checkoutId,
                Timestamp.from(now), Timestamp.from(now)) == 1;
    }

    public Optional<CheckoutPaymentProcessRecord> find(UUID checkoutId) {
        List<CheckoutPaymentProcessRecord> rows = jdbc.query("""
                SELECT checkout_id, attempt_id, outcome, required_steps, completed_steps, status,
                       lease_token, lease_until, attempts, next_attempt_at, last_error_code
                FROM checkout_payment_process WHERE checkout_id = ?
                """, CheckoutPaymentProcessRepository::map, checkoutId);
        return rows.stream().findFirst();
    }

    public boolean completeStep(UUID checkoutId, UUID leaseToken, int stepBit, Instant now) {
        return jdbc.update("""
                UPDATE checkout_payment_process
                SET completed_steps = completed_steps | ?, updated_at = ?, last_error_code = NULL
                WHERE checkout_id = ? AND status = 'PENDING' AND lease_token = ?
                """, stepBit, Timestamp.from(now), checkoutId, leaseToken) == 1;
    }

    public boolean defer(UUID checkoutId, UUID leaseToken, String errorCode, Instant nextAttemptAt, Instant now) {
        return jdbc.update("""
                UPDATE checkout_payment_process
                SET lease_token = NULL, lease_until = NULL, next_attempt_at = ?,
                    attempts = GREATEST(attempts - 1, 0), last_error_code = ?, updated_at = ?
                WHERE checkout_id = ? AND status = 'PENDING' AND lease_token = ?
                """, Timestamp.from(nextAttemptAt), errorCode, Timestamp.from(now), checkoutId, leaseToken) == 1;
    }

    public boolean abandon(UUID checkoutId, UUID leaseToken, String errorCode, Instant now) {
        return jdbc.update("""
                UPDATE checkout_payment_process
                SET status = 'FAILED', lease_token = NULL, lease_until = NULL,
                    last_error_code = ?, updated_at = ?
                WHERE checkout_id = ? AND status = 'PENDING' AND lease_token = ?
                """, errorCode, Timestamp.from(now), checkoutId, leaseToken) == 1;
    }

    /** provider 결과가 취소에서 결제 완료로 뒤집혔을 때 아직 단계를 적용하지 않은 process만 목표를 바꾼다. */
    public boolean replan(UUID checkoutId, UUID leaseToken, UUID attemptId, PaymentProcessOutcome outcome,
            int requiredSteps, Instant now) {
        return jdbc.update("""
                UPDATE checkout_payment_process
                SET outcome = ?, required_steps = ?, attempt_id = COALESCE(attempt_id, ?),
                    completed_steps = 0, updated_at = ?
                WHERE checkout_id = ? AND status = 'PENDING' AND lease_token = ? AND completed_steps = 0
                """, outcome.name(), requiredSteps, attemptId, Timestamp.from(now), checkoutId, leaseToken) == 1;
    }

    public boolean markDone(UUID checkoutId, UUID leaseToken, Instant now) {
        return jdbc.update("""
                UPDATE checkout_payment_process
                SET status = 'DONE', lease_token = NULL, lease_until = NULL, updated_at = ?
                WHERE checkout_id = ? AND status = 'PENDING' AND lease_token = ?
                """, Timestamp.from(now), checkoutId, leaseToken) == 1;
    }

    public boolean fail(UUID checkoutId, UUID leaseToken, String errorCode, Instant nextAttemptAt, Instant now,
            int maxAttempts) {
        return jdbc.update("""
                UPDATE checkout_payment_process
                SET status = CASE WHEN attempts >= ? THEN 'FAILED' ELSE 'PENDING' END,
                    lease_token = NULL, lease_until = NULL, next_attempt_at = ?,
                    last_error_code = ?, updated_at = ?
                WHERE checkout_id = ? AND status = 'PENDING' AND lease_token = ?
                """, maxAttempts, Timestamp.from(nextAttemptAt), errorCode, Timestamp.from(now), checkoutId,
                leaseToken) == 1;
    }

    public List<UUID> dueCheckoutIds(int limit, Instant now) {
        return jdbc.query("""
                SELECT checkout_id FROM checkout_payment_process
                WHERE status = 'PENDING' AND next_attempt_at <= ?
                  AND (lease_until IS NULL OR lease_until < ?)
                ORDER BY next_attempt_at, checkout_id LIMIT ?
                """, (rs, rowNum) -> rs.getObject("checkout_id", UUID.class), Timestamp.from(now),
                Timestamp.from(now), limit);
    }

    public long pendingCount() {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM checkout_payment_process WHERE status = 'PENDING'", Long.class);
        return count == null ? 0 : count;
    }

    private static CheckoutPaymentProcessRecord map(ResultSet rs, int rowNum) throws SQLException {
        Timestamp leaseUntil = rs.getTimestamp("lease_until");
        Timestamp nextAttempt = rs.getTimestamp("next_attempt_at");
        return new CheckoutPaymentProcessRecord(rs.getObject("checkout_id", UUID.class),
                rs.getObject("attempt_id", UUID.class), PaymentProcessOutcome.valueOf(rs.getString("outcome")),
                rs.getInt("required_steps"), rs.getInt("completed_steps"),
                PaymentProcessStatus.valueOf(rs.getString("status")), rs.getObject("lease_token", UUID.class),
                leaseUntil == null ? null : leaseUntil.toInstant(), rs.getInt("attempts"),
                nextAttempt == null ? null : nextAttempt.toInstant(), rs.getString("last_error_code"));
    }
}
