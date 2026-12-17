package com.atlas.catalog.repository;

import com.atlas.catalog.persistence.projection.ProductInventoryPoolOutboxRow;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** SKU inventory pool 생성 event outbox의 enqueue, lease claim, defer와 완료 기록. */
@Repository
public class ProductInventoryPoolOutboxRepository {
    private final JdbcTemplate jdbc;

    public ProductInventoryPoolOutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void enqueue(UUID sellerId, String skuId, int initialStock, Instant now) {
        jdbc.update("""
                INSERT INTO product_inventory_pool_outbox(
                    seller_id, sku_id, initial_stock, status, next_attempt_at, created_at, updated_at)
                VALUES (?, ?, ?, 'PENDING', ?, ?, ?)
                ON CONFLICT (seller_id, sku_id) DO NOTHING
                """, sellerId, skuId, initialStock, Timestamp.from(now), Timestamp.from(now), Timestamp.from(now));
    }

    public List<ProductInventoryPoolOutboxRow> claimDue(UUID leaseToken, Instant now, Instant leaseUntil, int limit) {
        return jdbc.query("""
                WITH due AS (
                    SELECT seller_id, sku_id FROM product_inventory_pool_outbox
                    WHERE status = 'PENDING' AND next_attempt_at <= ?
                      AND (lease_until IS NULL OR lease_until < ?)
                    ORDER BY next_attempt_at, seller_id, sku_id
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE product_inventory_pool_outbox outbox
                SET lease_token = ?, lease_until = ?, attempts = attempts + 1, updated_at = ?
                FROM due
                WHERE outbox.seller_id = due.seller_id AND outbox.sku_id = due.sku_id
                RETURNING outbox.seller_id, outbox.sku_id, outbox.initial_stock, outbox.attempts,
                    outbox.lease_token, outbox.last_error_code
                """, ProductInventoryPoolOutboxRepository::map, Timestamp.from(now), Timestamp.from(now), limit,
                leaseToken, Timestamp.from(leaseUntil), Timestamp.from(now));
    }

    /** 방금 enqueue한 행 하나를 즉시 처리하려고 lease를 건다. worker가 먼저 잡았으면 빈 값이다. */
    public Optional<ProductInventoryPoolOutboxRow> claimOne(UUID sellerId, String skuId, UUID leaseToken,
            Instant now, Instant leaseUntil) {
        return jdbc.query("""
                UPDATE product_inventory_pool_outbox
                SET lease_token = ?, lease_until = ?, attempts = attempts + 1, updated_at = ?
                WHERE seller_id = ? AND sku_id = ? AND status = 'PENDING' AND next_attempt_at <= ?
                  AND (lease_until IS NULL OR lease_until < ?)
                RETURNING seller_id, sku_id, initial_stock, attempts, lease_token, last_error_code
                """, ProductInventoryPoolOutboxRepository::map, leaseToken, Timestamp.from(leaseUntil),
                Timestamp.from(now), sellerId, skuId, Timestamp.from(now), Timestamp.from(now)).stream().findFirst();
    }

    public boolean markDone(UUID sellerId, String skuId, UUID leaseToken, Instant now) {
        return jdbc.update("""
                UPDATE product_inventory_pool_outbox
                SET status = 'DONE', lease_token = NULL, lease_until = NULL,
                    last_error_code = NULL, updated_at = ?
                WHERE seller_id = ? AND sku_id = ? AND status = 'PENDING' AND lease_token = ?
                """, Timestamp.from(now), sellerId, skuId, leaseToken) == 1;
    }

    public boolean defer(UUID sellerId, String skuId, UUID leaseToken, String errorCode, Instant nextAttemptAt,
            Instant now) {
        return jdbc.update("""
                UPDATE product_inventory_pool_outbox
                SET lease_token = NULL, lease_until = NULL, next_attempt_at = ?,
                    attempts = GREATEST(attempts - 1, 0), last_error_code = ?, updated_at = ?
                WHERE seller_id = ? AND sku_id = ? AND status = 'PENDING' AND lease_token = ?
                """, Timestamp.from(nextAttemptAt), errorCode, Timestamp.from(now), sellerId, skuId, leaseToken) == 1;
    }

    public Optional<String> status(UUID sellerId, String skuId) {
        return jdbc.query("""
                SELECT status FROM product_inventory_pool_outbox WHERE seller_id = ? AND sku_id = ?
                """, (resultSet, rowNum) -> resultSet.getString("status"), sellerId, skuId).stream().findFirst();
    }

    public long pendingCount() {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM product_inventory_pool_outbox WHERE status = 'PENDING'
                """, Long.class);
        return count == null ? 0 : count;
    }

    public double oldestPendingAgeSeconds() {
        Double seconds = jdbc.queryForObject("""
                SELECT COALESCE(EXTRACT(EPOCH FROM (clock_timestamp() - MIN(created_at))), 0)::float8
                FROM product_inventory_pool_outbox WHERE status = 'PENDING'
                """, Double.class);
        return seconds == null ? 0 : Math.max(0, seconds);
    }

    private static ProductInventoryPoolOutboxRow map(ResultSet rs, int rowNum) throws SQLException {
        return new ProductInventoryPoolOutboxRow(
                rs.getObject("seller_id", UUID.class),
                rs.getString("sku_id"),
                rs.getInt("initial_stock"),
                rs.getInt("attempts"),
                rs.getObject("lease_token", UUID.class),
                rs.getString("last_error_code"));
    }
}
