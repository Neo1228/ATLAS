package com.atlas.order.repository;

import java.time.Duration;
import java.util.List;
import com.atlas.order.persistence.projection.ReservationWebhookDelivery;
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

    /**
     * SENDING은 worker가 lease 안에 delivered/retry를 쓰지 못한 행이다. lease가 만료되면 다시 claim한다.
     * due 판정과 lease 만료를 모두 DB 시각으로 계산해 노드 Clock 차이가 중복 전송을 만들지 않게 한다.
     */
    @Transactional
    public List<ReservationWebhookDelivery> claim(int limit, Duration leaseDuration, UUID leaseToken) {
        return jdbc.query("""
                WITH due AS (
                    SELECT outbox_id FROM order_inventory_webhook_outbox
                    WHERE delivery_state IN ('PENDING', 'RETRY', 'SENDING') AND next_attempt_at <= clock_timestamp()
                    ORDER BY next_attempt_at, outbox_id
                    LIMIT ? FOR UPDATE SKIP LOCKED
                )
                UPDATE order_inventory_webhook_outbox outbox
                SET delivery_state = 'SENDING', next_attempt_at = clock_timestamp() + make_interval(secs => ?),
                    lease_token = ?
                FROM due WHERE outbox.outbox_id = due.outbox_id
                RETURNING outbox.outbox_id, outbox.workflow_id, outbox.callback_url,
                          outbox.workflow_state, outbox.last_error_code, outbox.attempts
                """, (rs, rowNum) -> new ReservationWebhookDelivery(rs.getLong("outbox_id"),
                        rs.getObject("workflow_id", UUID.class), rs.getString("callback_url"),
                        rs.getString("workflow_state"), rs.getString("last_error_code"), rs.getInt("attempts")),
                limit, leaseDuration.toMillis() / 1000.0, leaseToken);
    }

    @Transactional
    public boolean delivered(long outboxId, UUID leaseToken) {
        return jdbc.update("""
                UPDATE order_inventory_webhook_outbox
                SET delivery_state = 'DELIVERED', delivered_at = clock_timestamp(), last_error = NULL, lease_token = NULL
                WHERE outbox_id = ? AND delivery_state = 'SENDING' AND lease_token = ?
                """, outboxId, leaseToken) == 1;
    }

    @Transactional
    public boolean retry(long outboxId, int attempts, String error, Duration delay, boolean dead, UUID leaseToken) {
        return jdbc.update("""
                UPDATE order_inventory_webhook_outbox
                SET delivery_state = ?, attempts = ?, last_error = ?,
                    next_attempt_at = CASE WHEN ? THEN clock_timestamp()
                        ELSE clock_timestamp() + make_interval(secs => ?) END,
                    lease_token = NULL
                WHERE outbox_id = ? AND delivery_state = 'SENDING' AND lease_token = ?
                """, dead ? "DEAD" : "RETRY", attempts, truncate(error), dead, delay.toMillis() / 1000.0,
                outboxId, leaseToken) == 1;
    }

    /** retry budget이 소진됐을 때 시도 횟수를 올리지 않고 다음 window로 미룬다. 전달 보장은 유지한다. */
    @Transactional
    public boolean defer(long outboxId, Duration delay, UUID leaseToken) {
        return jdbc.update("""
                UPDATE order_inventory_webhook_outbox
                SET delivery_state = 'RETRY',
                    next_attempt_at = clock_timestamp() + make_interval(secs => ?),
                    lease_token = NULL
                WHERE outbox_id = ? AND delivery_state = 'SENDING' AND lease_token = ?
                """, delay.toMillis() / 1000.0, outboxId, leaseToken) == 1;
    }

    private static String truncate(String value) {
        if (value == null) return null;
        return value.length() <= 500 ? value : value.substring(0, 500);
    }


}
