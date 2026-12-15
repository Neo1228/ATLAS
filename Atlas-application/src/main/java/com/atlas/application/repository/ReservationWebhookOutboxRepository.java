package com.atlas.application.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import com.atlas.application.persistence.projection.ReservationWebhookDelivery;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ReservationWebhookOutboxRepository {
    private final JdbcTemplate jdbc;

    public ReservationWebhookOutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** SENDING은 worker가 lease 안에 delivered/retry를 쓰지 못한 행이다. lease가 만료되면 다시 claim한다. */
    @Transactional
    public List<ReservationWebhookDelivery> claim(int limit, Instant now, Instant leaseUntil, UUID leaseToken) {
        return jdbc.query("""
                WITH due AS (
                    SELECT outbox_id FROM order_inventory_webhook_outbox
                    WHERE delivery_state IN ('PENDING', 'RETRY', 'SENDING') AND next_attempt_at <= ?
                    ORDER BY next_attempt_at, outbox_id
                    LIMIT ? FOR UPDATE SKIP LOCKED
                )
                UPDATE order_inventory_webhook_outbox outbox
                SET delivery_state = 'SENDING', next_attempt_at = ?, lease_token = ?
                FROM due WHERE outbox.outbox_id = due.outbox_id
                RETURNING outbox.outbox_id, outbox.workflow_id, outbox.callback_url,
                          outbox.workflow_state, outbox.last_error_code, outbox.attempts
                """, (rs, rowNum) -> new ReservationWebhookDelivery(rs.getLong("outbox_id"),
                        rs.getObject("workflow_id", UUID.class), rs.getString("callback_url"),
                        rs.getString("workflow_state"), rs.getString("last_error_code"), rs.getInt("attempts")),
                Timestamp.from(now), limit, Timestamp.from(leaseUntil), leaseToken);
    }

    @Transactional
    public void delivered(long outboxId, Instant now, UUID leaseToken) {
        jdbc.update("""
                UPDATE order_inventory_webhook_outbox
                SET delivery_state = 'DELIVERED', delivered_at = ?, last_error = NULL, lease_token = NULL
                WHERE outbox_id = ? AND delivery_state = 'SENDING' AND lease_token = ?
                """, Timestamp.from(now), outboxId, leaseToken);
    }

    @Transactional
    public void retry(long outboxId, int attempts, String error, Instant nextAttemptAt, boolean dead, UUID leaseToken) {
        jdbc.update("""
                UPDATE order_inventory_webhook_outbox
                SET delivery_state = ?, attempts = ?, last_error = ?, next_attempt_at = ?, lease_token = NULL
                WHERE outbox_id = ? AND delivery_state = 'SENDING' AND lease_token = ?
                """, dead ? "DEAD" : "RETRY", attempts, truncate(error), Timestamp.from(nextAttemptAt), outboxId,
                leaseToken);
    }

    /** retry budget이 소진됐을 때 시도 횟수를 올리지 않고 다음 window로 미룬다. 전달 보장은 유지한다. */
    @Transactional
    public void defer(long outboxId, Instant nextAttemptAt, UUID leaseToken) {
        jdbc.update("""
                UPDATE order_inventory_webhook_outbox
                SET delivery_state = 'RETRY', next_attempt_at = ?, lease_token = NULL
                WHERE outbox_id = ? AND delivery_state = 'SENDING' AND lease_token = ?
                """, Timestamp.from(nextAttemptAt), outboxId, leaseToken);
    }

    private static String truncate(String value) {
        if (value == null) return null;
        return value.length() <= 500 ? value : value.substring(0, 500);
    }


}
