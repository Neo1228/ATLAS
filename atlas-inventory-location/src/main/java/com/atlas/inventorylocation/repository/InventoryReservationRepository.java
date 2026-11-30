package com.atlas.inventorylocation.repository;

import com.atlas.inventorylocation.model.LocationReservationStatus;
import com.atlas.inventorylocation.persistence.projection.LocationReservationItemRecord;
import com.atlas.inventorylocation.persistence.projection.LocationReservationRecord;
import com.atlas.inventorylocation.persistence.projection.LocationStockRecord;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository
public class InventoryReservationRepository {
    /**
     * SKU 하나의 재고를 나누는 버킷 수. V26 마이그레이션이 이 수만큼 행을 만들고 뷰로 합계를 돌려준다.
     * 바꾸려면 마이그레이션과 이 값을 함께 바꾼다.
     */
    public static final int BUCKET_COUNT = 8;
    private static final RowMapper<LocationStockRecord> STOCK_MAPPER = (rs, row) -> new LocationStockRecord(
            rs.getObject("fulfillment_location_id", UUID.class), rs.getObject("seller_id", UUID.class),
            rs.getString("sku_id"), rs.getLong("initial_capacity"), rs.getLong("available_quantity"),
            rs.getLong("reserved_quantity"), rs.getLong("claimed_quantity"));
    private static final RowMapper<ReservationHeader> RESERVATION_MAPPER = InventoryReservationRepository::mapReservation;
    private final JdbcTemplate jdbc;

    public InventoryReservationRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /**
     * 판매 가능 수량을 버킷에 고르게 나눠 다시 채운다. 어느 버킷이든 예약·판매 확정분이 있으면 아무것도
     * 바꾸지 않고 0을 돌려준다(호출자가 transaction을 되돌린다).
     */
    public int setInitialCapacity(UUID locationId, UUID sellerId, String skuId, long capacity) {
        for (int bucket = 0; bucket < BUCKET_COUNT; bucket++) {
            // 버킷 수보다 작은 재고는 나누면 한 줄 예약도 조각에 걸리므로 bucket 0에 모은다.
            long available = capacity < BUCKET_COUNT
                    ? (bucket == 0 ? capacity : 0)
                    : capacity / BUCKET_COUNT + (bucket < capacity % BUCKET_COUNT ? 1 : 0);
            int updated = jdbc.update("""
                    INSERT INTO inventory_location_stock_bucket
                        (fulfillment_location_id, seller_id, sku_id, bucket_no, initial_capacity,
                         available_quantity, reserved_quantity, claimed_quantity)
                    VALUES (?, ?, ?, ?, ?, ?, 0, 0)
                    ON CONFLICT (fulfillment_location_id, seller_id, sku_id, bucket_no) DO UPDATE
                    SET initial_capacity = EXCLUDED.initial_capacity, available_quantity = EXCLUDED.available_quantity
                    WHERE inventory_location_stock_bucket.reserved_quantity = 0
                      AND inventory_location_stock_bucket.claimed_quantity = 0
                    """, locationId, sellerId, skuId, bucket, available, available);
            if (updated != 1) return 0;
        }
        return 1;
    }

    public LocationStockRecord findStock(UUID locationId, UUID sellerId, String skuId) {
        List<LocationStockRecord> rows = jdbc.query("""
                SELECT fulfillment_location_id, seller_id, sku_id, initial_capacity, available_quantity, reserved_quantity, claimed_quantity
                FROM inventory_location_stock WHERE fulfillment_location_id = ? AND seller_id = ? AND sku_id = ?
                """, STOCK_MAPPER, locationId, sellerId, skuId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public int insertReservation(UUID reservationId, UUID locationId, UUID orderId, String idempotencyKey,
                                 Instant createdAt, Instant expiresAt) {
        return jdbc.update("""
                INSERT INTO inventory_reservation
                    (reservation_id, fulfillment_location_id, order_id, idempotency_key, status, created_at, expires_at)
                VALUES (?, ?, ?, ?, 'RESERVED', ?, ?) ON CONFLICT DO NOTHING
                """, reservationId, locationId, orderId, idempotencyKey, Timestamp.from(createdAt), Timestamp.from(expiresAt));
    }

    public int insertCancellationTombstone(UUID reservationId, UUID locationId, UUID orderId, String idempotencyKey,
                                           Instant createdAt, Instant expiresAt) {
        return jdbc.update("""
                INSERT INTO inventory_reservation
                    (reservation_id, fulfillment_location_id, order_id, idempotency_key, status, created_at, expires_at)
                VALUES (?, ?, ?, ?, 'CANCELLED', ?, ?) ON CONFLICT DO NOTHING
                """, reservationId, locationId, orderId, idempotencyKey, Timestamp.from(createdAt), Timestamp.from(expiresAt));
    }

    public LocationReservationRecord findByIdempotencyKeyForUpdate(UUID locationId, String key) {
        List<ReservationHeader> rows = jdbc.query("""
                SELECT * FROM inventory_reservation
                WHERE fulfillment_location_id = ? AND idempotency_key = ? FOR UPDATE""", RESERVATION_MAPPER, locationId, key);
        return rows.isEmpty() ? null : withItems(rows.getFirst());
    }
    public LocationReservationRecord findForUpdate(UUID locationId, UUID reservationId) {
        List<ReservationHeader> rows = jdbc.query("""
                SELECT * FROM inventory_reservation
                WHERE fulfillment_location_id = ? AND reservation_id = ? FOR UPDATE""", RESERVATION_MAPPER, locationId, reservationId);
        return rows.isEmpty() ? null : withItems(rows.getFirst());
    }
    public LocationReservationRecord find(UUID locationId, UUID reservationId) {
        List<ReservationHeader> rows = jdbc.query("""
                SELECT * FROM inventory_reservation
                WHERE fulfillment_location_id = ? AND reservation_id = ?""", RESERVATION_MAPPER, locationId, reservationId);
        return rows.isEmpty() ? null : withItems(rows.getFirst());
    }
    public List<LocationReservationRecord> findDueForUpdate(UUID locationId, Instant now, int limit) {
        List<ReservationHeader> rows = jdbc.query("""
                SELECT * FROM inventory_reservation
                WHERE fulfillment_location_id = ? AND status = 'RESERVED' AND expires_at <= ?
                ORDER BY expires_at LIMIT ? FOR UPDATE SKIP LOCKED""", RESERVATION_MAPPER, locationId, Timestamp.from(now), limit);
        List<LocationReservationRecord> result = new ArrayList<>(rows.size());
        for (ReservationHeader row : rows) result.add(withItems(row));
        return result;
    }

    public int insertItem(UUID reservationId, UUID sellerId, String skuId, int bucket, int quantity) {
        return jdbc.update("""
                INSERT INTO inventory_reservation_item (reservation_id, seller_id, sku_id, bucket_no, quantity)
                VALUES (?, ?, ?, ?, ?)""", reservationId, sellerId, skuId, bucket, quantity);
    }
    private List<LocationReservationItemRecord> findItems(UUID reservationId) {
        return jdbc.query("""
                SELECT seller_id, sku_id, bucket_no, quantity FROM inventory_reservation_item
                WHERE reservation_id = ? ORDER BY seller_id, sku_id""",
                (rs, row) -> new LocationReservationItemRecord(rs.getObject("seller_id", UUID.class), rs.getString("sku_id"),
                        rs.getInt("bucket_no"), rs.getInt("quantity")), reservationId);
    }
    /** spreadKey가 시작하는 버킷. 같은 키는 항상 같은 버킷에서 시작한다. */
    public static int startBucket(String spreadKey) {
        return Math.floorMod(spreadKey.hashCode(), BUCKET_COUNT);
    }

    /**
     * spreadKey가 가리키는 버킷부터 시작해 버킷을 한 바퀴 돌며 판매 가능 수량을 예약한다.
     * 예약한 버킷 번호를 돌려주고, 모든 버킷이 부족하면 null을 돌려준다. 호출자가 그 bucket을
     * item에 남겨 claim·release·expiry가 같은 버킷을 되돌린다.
     */
    public Integer reserveAvailable(UUID locationId, UUID sellerId, String skuId, int quantity, String spreadKey) {
        int start = startBucket(spreadKey);
        for (int offset = 0; offset < BUCKET_COUNT; offset++) {
            int bucket = (start + offset) % BUCKET_COUNT;
            int updated = jdbc.update("""
                    UPDATE inventory_location_stock_bucket
                    SET available_quantity = available_quantity - ?, reserved_quantity = reserved_quantity + ?
                    WHERE fulfillment_location_id = ? AND seller_id = ? AND sku_id = ? AND bucket_no = ?
                      AND available_quantity >= ?
                    """, quantity, quantity, locationId, sellerId, skuId, bucket, quantity);
            if (updated == 1) return bucket;
        }
        return null;
    }
    public int claimReserved(UUID locationId, UUID sellerId, String skuId, int bucket, int quantity) {
        return jdbc.update("""
                UPDATE inventory_location_stock_bucket SET reserved_quantity = reserved_quantity - ?,
                claimed_quantity = claimed_quantity + ? WHERE fulfillment_location_id = ? AND seller_id = ? AND sku_id = ?
                AND bucket_no = ? AND reserved_quantity >= ?""",
                quantity, quantity, locationId, sellerId, skuId, bucket, quantity);
    }
    public int releaseReserved(UUID locationId, UUID sellerId, String skuId, int bucket, int quantity) {
        return jdbc.update("""
                UPDATE inventory_location_stock_bucket SET reserved_quantity = reserved_quantity - ?,
                available_quantity = available_quantity + ? WHERE fulfillment_location_id = ? AND seller_id = ? AND sku_id = ?
                AND bucket_no = ? AND reserved_quantity >= ?""",
                quantity, quantity, locationId, sellerId, skuId, bucket, quantity);
    }
    public int restoreClaimed(UUID locationId, UUID sellerId, String skuId, int bucket, int quantity) {
        return jdbc.update("""
                UPDATE inventory_location_stock_bucket SET claimed_quantity = claimed_quantity - ?,
                available_quantity = available_quantity + ? WHERE fulfillment_location_id = ? AND seller_id = ? AND sku_id = ?
                AND bucket_no = ? AND claimed_quantity >= ?""",
                quantity, quantity, locationId, sellerId, skuId, bucket, quantity);
    }
    public int transitionClaimed(UUID reservationId, LocationReservationStatus status) {
        return jdbc.update("UPDATE inventory_reservation SET status = ? WHERE reservation_id = ? AND status = 'CLAIMED'", status.name(), reservationId);
    }
    public int insertRestock(String restockKey, UUID reservationId, UUID sellerId, String skuId, int quantity,
                             Instant createdAt) {
        return jdbc.update("""
                INSERT INTO inventory_reservation_restock
                    (restock_key, reservation_id, seller_id, sku_id, quantity, created_at)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, restockKey, reservationId, sellerId, skuId, quantity, Timestamp.from(createdAt));
    }
    public List<LocationReservationItemRecord> findRestock(String restockKey) {
        return jdbc.query("""
                SELECT seller_id, sku_id, quantity FROM inventory_reservation_restock
                WHERE restock_key = ? ORDER BY seller_id, sku_id
                """, (rs, row) -> new LocationReservationItemRecord(rs.getObject("seller_id", UUID.class), rs.getString("sku_id"),
                rs.getInt("quantity")), restockKey);
    }
    public UUID findRestockReservation(String restockKey) {
        List<UUID> rows = jdbc.query("SELECT reservation_id FROM inventory_reservation_restock WHERE restock_key = ? LIMIT 1",
                (rs, row) -> rs.getObject("reservation_id", UUID.class), restockKey);
        return rows.isEmpty() ? null : rows.getFirst();
    }
    public int restockedQuantity(UUID reservationId, UUID sellerId, String skuId) {
        Integer total = jdbc.queryForObject("""
                SELECT COALESCE(SUM(quantity), 0) FROM inventory_reservation_restock
                WHERE reservation_id = ? AND seller_id = ? AND sku_id = ?
                """, Integer.class, reservationId, sellerId, skuId);
        return total == null ? 0 : total;
    }
    public int transitionReserved(UUID reservationId, LocationReservationStatus status) {
        return jdbc.update("UPDATE inventory_reservation SET status = ? WHERE reservation_id = ? AND status = 'RESERVED'", status.name(), reservationId);
    }
    private LocationReservationRecord withItems(ReservationHeader h) {
        return new LocationReservationRecord(h.reservationId(), h.fulfillmentLocationId(), h.orderId(), h.idempotencyKey(),
                h.status(), h.createdAt(), h.expiresAt(), findItems(h.reservationId()));
    }
    private static ReservationHeader mapReservation(ResultSet rs, int row) throws SQLException {
        return new ReservationHeader(rs.getObject("reservation_id", UUID.class),
                rs.getObject("fulfillment_location_id", UUID.class), rs.getObject("order_id", UUID.class),
                rs.getString("idempotency_key"), LocationReservationStatus.valueOf(rs.getString("status")),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("expires_at").toInstant());
    }

    private record ReservationHeader(UUID reservationId, UUID fulfillmentLocationId, UUID orderId, String idempotencyKey,
                                     LocationReservationStatus status, Instant createdAt, Instant expiresAt) { }
}
