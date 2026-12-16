package com.atlas.order.repository;

import com.atlas.order.model.SubscriptionInvoiceAction;
import com.atlas.order.model.SubscriptionInvoiceStatus;
import com.atlas.order.persistence.projection.SubscriptionDunningSummary;
import com.atlas.order.persistence.projection.SubscriptionInvoiceAttemptRow;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SubscriptionInvoiceAttemptRepository {
    private final JdbcTemplate jdbc;

    public SubscriptionInvoiceAttemptRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<SubscriptionInvoiceAttemptRow> find(UUID invoiceId, String key) {
        return jdbc.query("""
                SELECT action, request_failure_code, status_after, count_after, next_attempt_after, failure_code_after
                  FROM subscription_invoice_attempt
                 WHERE invoice_id = ? AND request_key = ?
                """, (rs, index) -> {
            Timestamp nextAttempt = rs.getTimestamp("next_attempt_after");
            return new SubscriptionInvoiceAttemptRow(
                    SubscriptionInvoiceAction.valueOf(rs.getString("action")), rs.getString("request_failure_code"),
                    SubscriptionInvoiceStatus.valueOf(rs.getString("status_after")), rs.getInt("count_after"),
                    nextAttempt == null ? null : nextAttempt.toInstant(), rs.getString("failure_code_after"));
        }, invoiceId, key).stream().findFirst();
    }

    public boolean claim(UUID invoiceId, String key, SubscriptionInvoiceAttemptRow row, Instant now) {
        return jdbc.update("""
                INSERT INTO subscription_invoice_attempt
                    (invoice_id, request_key, action, request_failure_code, recorded_at,
                     status_after, count_after, next_attempt_after, failure_code_after)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (invoice_id, request_key) DO NOTHING
                """, invoiceId, key, row.action().name(), row.requestFailureCode(), Timestamp.from(now),
                row.statusAfter().name(), row.countAfter(),
                row.nextAttemptAfter() == null ? null : Timestamp.from(row.nextAttemptAfter()),
                row.failureCodeAfter()) == 1;
    }

    /** 호출자는 같은 트랜잭션에서 구독 잠금을 얻고 청구서 변경을 먼저 flush한다. */
    public SubscriptionDunningSummary summarize(UUID subscriptionId, int maxAttempts) {
        return jdbc.queryForObject("""
                SELECT COALESCE(MAX(CASE WHEN status = 'FAILED' THEN ? ELSE attempt_count END), 0) AS max_failures,
                       COALESCE(BOOL_OR(status = 'FAILED'), false) AS has_failed,
                       COALESCE(BOOL_OR((status = 'OPEN' AND attempt_count >= ?)
                            OR (status = 'FAILED' AND attempt_count <> ?)), false) AS anomalous
                  FROM subscription_invoice
                 WHERE subscription_id = ? AND status IN ('OPEN', 'FAILED')
                """, (rs, index) -> new SubscriptionDunningSummary(
                        rs.getInt("max_failures"), rs.getBoolean("has_failed"), rs.getBoolean("anomalous")),
                maxAttempts, maxAttempts, maxAttempts, subscriptionId);
    }
}
