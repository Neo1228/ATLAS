package com.atlas.inventorylocation;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * V26 마이그레이션이 이미 재고·예약이 있는 V4 스키마를 8개 버킷으로 옮기면서 합계를 바꾸지 않는지 확인한다.
 * 빈 데이터베이스로 V1~V26을 한 번에 돌리는 통합 테스트로는 이 backfill을 재현할 수 없어 V4에서 멈춰 seed한다.
 */
@Testcontainers
class InventoryStockBucketMigrationTest {
    private static final UUID LOCATION_ID = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID SELLER_ID = UUID.fromString("00000000-0000-0000-0000-000000000010");

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6");

    @Test
    void legacyStockRowIsSplitIntoBucketsWithoutChangingTheAggregate() {
        String schema = "bucket_migration_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())).execute("CREATE SCHEMA " + schema);
        String url = POSTGRES.getJdbcUrl();
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword()));
        migrateTo("4", schema);

        jdbc.update("""
                INSERT INTO inventory_location_stock
                    (fulfillment_location_id, seller_id, sku_id, initial_capacity, available_quantity,
                     reserved_quantity, claimed_quantity)
                VALUES (?, ?, 'legacy-sku', 1000, 990, 7, 3)
                """, LOCATION_ID, SELLER_ID);
        UUID reservationId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO inventory_reservation
                    (reservation_id, fulfillment_location_id, order_id, idempotency_key, status, created_at, expires_at)
                VALUES (?, ?, ?, 'legacy-key', 'RESERVED', ?, ?)
                """, reservationId, LOCATION_ID, UUID.randomUUID(), Timestamp.from(Instant.now()),
                Timestamp.from(Instant.now().plusSeconds(120)));
        jdbc.update("""
                INSERT INTO inventory_reservation_item (reservation_id, seller_id, sku_id, quantity)
                VALUES (?, ?, 'legacy-sku', 7)
                """, reservationId, SELLER_ID);

        migrateTo("latest", schema);

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM inventory_location_stock_bucket
                WHERE fulfillment_location_id = ? AND seller_id = ? AND sku_id = 'legacy-sku'
                """, Integer.class, LOCATION_ID, SELLER_ID)).isEqualTo(8);
        assertThat(jdbc.queryForMap("""
                SELECT SUM(initial_capacity)::BIGINT AS initial_capacity,
                       SUM(available_quantity)::BIGINT AS available_quantity,
                       SUM(reserved_quantity)::BIGINT AS reserved_quantity,
                       SUM(claimed_quantity)::BIGINT AS claimed_quantity
                FROM inventory_location_stock_bucket
                WHERE fulfillment_location_id = ? AND seller_id = ? AND sku_id = 'legacy-sku'
                """, LOCATION_ID, SELLER_ID))
                .containsEntry("initial_capacity", 1000L).containsEntry("available_quantity", 990L)
                .containsEntry("reserved_quantity", 7L).containsEntry("claimed_quantity", 3L);
        assertThat(jdbc.queryForMap("""
                SELECT initial_capacity, available_quantity, reserved_quantity, claimed_quantity
                FROM inventory_location_stock_bucket
                WHERE fulfillment_location_id = ? AND seller_id = ? AND sku_id = 'legacy-sku' AND bucket_no = 0
                """, LOCATION_ID, SELLER_ID))
                .containsEntry("reserved_quantity", 7L).containsEntry("claimed_quantity", 3L);
        assertThat(jdbc.queryForMap("""
                SELECT initial_capacity, available_quantity, reserved_quantity, claimed_quantity
                FROM inventory_location_stock
                WHERE fulfillment_location_id = ? AND seller_id = ? AND sku_id = 'legacy-sku'
                """, LOCATION_ID, SELLER_ID))
                .containsEntry("initial_capacity", 1000L).containsEntry("available_quantity", 990L)
                .containsEntry("reserved_quantity", 7L).containsEntry("claimed_quantity", 3L);
        List<Integer> buckets = jdbc.queryForList("""
                SELECT bucket_no FROM inventory_reservation_item WHERE reservation_id = ?
                """, Integer.class, reservationId);
        assertThat(buckets).containsExactly(0);
    }

    private static void migrateTo(String target, String schema) {
        var configuration = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas(schema)
                .defaultSchema(schema)
                .locations("classpath:db/migration");
        if (!"latest".equals(target)) configuration = configuration.target(target);
        configuration.load().migrate();
    }
}
