package com.atlas.order.subscription;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/** 구독 전용 시험 DB에서만 사용하는 합성 이력. 상품·계정 경로는 기존 생명주기 시험에서 검증한다. */
public final class SubscriptionRows {
    static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    static final Duration PERIOD = Duration.ofDays(30);
    static final Instant DUE = START.plus(PERIOD);
    private final JdbcTemplate jdbc;

    SubscriptionRows(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public static UUID openInvoice(JdbcTemplate jdbc, String buyer) {
        SubscriptionRows rows = new SubscriptionRows(jdbc);
        return rows.open(rows.create(buyer, DUE), 1);
    }

    UUID create(String buyer, Instant start) {
        UUID plan = UUID.randomUUID();
        UUID subscription = UUID.randomUUID();
        UUID seller = UUID.randomUUID();
        Timestamp first = Timestamp.from(start);
        Timestamp end = Timestamp.from(start.plus(PERIOD));
        jdbc.update("""
                INSERT INTO subscription_plan
                    (plan_id,seller_id,sku_id,name,amount_won,billing_interval_days,status,created_at,updated_at)
                VALUES (?,?,'fixture','월간 커피',39000,30,'ACTIVE',?,?)
                """, plan, seller, first, first);
        jdbc.update("""
                INSERT INTO subscription (subscription_id,plan_id,seller_id,sku_id,buyer_ref,quantity,unit_amount_won,
                    billing_interval_days,status,current_period_start,current_period_end,next_billing_at,created_at,updated_at)
                VALUES (?,?,?,'fixture',?,2,39000,30,'ACTIVE',?,?,?,?,?)
                """, subscription, plan, seller, buyer, first, end, end, first, first);
        return subscription;
    }

    UUID open(UUID subscription, int periodsBack) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO subscription_invoice (invoice_id,subscription_id,period_start,period_end,amount_won,
                    status,created_at,updated_at)
                SELECT ?,subscription_id,current_period_start - (? * interval '30 days'),
                       current_period_start - (? * interval '30 days'),78000,'OPEN',current_period_start,current_period_start
                  FROM subscription WHERE subscription_id = ?
                """, id, periodsBack, periodsBack - 1, subscription);
        return id;
    }

    String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM subscription WHERE subscription_id = ?", String.class, id);
    }

    int failures(UUID id) {
        return jdbc.queryForObject("SELECT failed_payment_count FROM subscription WHERE subscription_id = ?", Integer.class, id);
    }

    int issued(UUID id) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM subscription_invoice WHERE subscription_id = ?", Integer.class, id);
    }

    int attempts(UUID invoiceId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM subscription_invoice_attempt WHERE invoice_id = ?",
                Integer.class, invoiceId);
    }

    void lockParent(Connection blocker, UUID subscriptionId) throws SQLException {
        blocker.setAutoCommit(false);
        try (var lock = blocker.prepareStatement("SELECT 1 FROM subscription WHERE subscription_id = ? FOR UPDATE")) {
            lock.setObject(1, subscriptionId);
            try (var row = lock.executeQuery()) {
                if (!row.next()) {
                    throw new IllegalStateException("No subscription to lock");
                }
            }
        }
    }
}
