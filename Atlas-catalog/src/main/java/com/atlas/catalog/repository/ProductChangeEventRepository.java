package com.atlas.catalog.repository;

import com.atlas.catalog.persistence.projection.CatalogProjections.ProductChangeRow;
import com.atlas.catalog.persistence.projection.ProductSearchDocument;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 상품 변경 outbox({@code product_change_event}, V43)를 쓰고 읽고, 재색인용 상품 전체 스캔(ADR-0168)을 맡는다. */
@Repository
public class ProductChangeEventRepository {
    private final JdbcTemplate jdbc;

    public ProductChangeEventRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 상품 변경을 같은 트랜잭션에서 기록한다. 상품 변경이 롤백되면 이 행도 사라진다. */
    public void record(UUID productId, Instant now) {
        jdbc.update("INSERT INTO product_change_event (product_id, occurred_at) VALUES (?, ?)", productId,
                Timestamp.from(now));
    }

    /**
     * 나가지 않은 변경을 event_id 순으로 lease하고 읽는다. lease 시각은 DB 시각을 쓰고, 본문은 지금 시점의 product
     * 상태다(version은 변경 시점이 아니라 읽은 시점의 값이라 합쳐진 이벤트는 항상 최신 상태를 싣는다).
     * 상품이 사라진 orphan 행은 본문을 만들 수 없으므로 claim 결과에서 제외한다.
     */
    public List<ProductChangeRow> claim(int limit, UUID leaseToken, Duration leaseDuration) {
        return jdbc.query("""
                WITH claimed AS (
                    UPDATE product_change_event e
                    SET lease_token = ?, lease_until = clock_timestamp() + make_interval(secs => ?)
                    WHERE e.event_id IN (
                        SELECT event_id FROM product_change_event
                        WHERE published_at IS NULL
                          AND (lease_until IS NULL OR lease_until <= clock_timestamp())
                        ORDER BY event_id LIMIT ? FOR UPDATE SKIP LOCKED)
                    RETURNING e.event_id, e.product_id, e.occurred_at
                )
                SELECT claimed.event_id, claimed.occurred_at, p.product_id, p.version, p.seller_id,
                       p.primary_category_id, p.name, p.description, p.status,
                       COALESCE(c.available, FALSE) AS online_available
                FROM claimed
                JOIN product p ON p.product_id = claimed.product_id
                LEFT JOIN product_channel_availability c
                       ON c.product_id = p.product_id AND c.sales_channel = 'ONLINE_STORE'
                ORDER BY claimed.event_id
                """, (rs, row) -> new ProductChangeRow(rs.getLong("event_id"),
                rs.getTimestamp("occurred_at").toInstant(), rs.getObject("product_id", UUID.class),
                rs.getLong("version"), rs.getObject("seller_id", UUID.class),
                rs.getObject("primary_category_id", UUID.class), rs.getString("name"), rs.getString("description"),
                rs.getString("status"), rs.getBoolean("online_available")),
                leaseToken, leaseDuration.toMillis() / 1000.0, limit);
    }

    public int markPublished(List<Long> eventIds, UUID leaseToken) {
        return jdbc.update("""
                UPDATE product_change_event
                SET published_at = clock_timestamp(), lease_token = NULL, lease_until = NULL
                WHERE event_id = ANY (?) AND lease_token = ?
                """, (Object) eventIds.toArray(Long[]::new), leaseToken);
    }

    public int releaseLease(List<Long> eventIds, UUID leaseToken) {
        return jdbc.update("""
                UPDATE product_change_event
                SET lease_token = NULL, lease_until = NULL
                WHERE event_id = ANY (?) AND lease_token = ? AND published_at IS NULL
                """, (Object) eventIds.toArray(Long[]::new), leaseToken);
    }

    public long countUnpublished() {
        Long count = jdbc.queryForObject("SELECT count(*) FROM product_change_event WHERE published_at IS NULL",
                Long.class);
        return count == null ? 0 : count;
    }

    public int deletePublishedBefore(Instant cutoff, int limit) {
        return jdbc.update("""
                DELETE FROM product_change_event WHERE event_id IN (
                    SELECT event_id FROM product_change_event WHERE published_at < ? LIMIT ?)
                """, Timestamp.from(cutoff), limit);
    }

    /**
     * 재색인용 원본 전체 스캔. topic 보관 구간(72시간) 밖의 손실을 복구할 때만 쓰는 읽기 전용 경로이며, {@code product}를
     * 상품 id 순서로 읽는다. 업무 시간 밖에 돌린다. {@code afterProductId}보다 큰 상품을 최대 {@code limit}건 읽고, 처음에는
     * null이다.
     */
    public List<ProductSearchDocument> scanProducts(UUID afterProductId, int limit) {
        return jdbc.query("""
                SELECT p.product_id, p.version, p.seller_id, p.primary_category_id, p.name, p.description, p.status,
                       COALESCE(c.available, FALSE) AS online_available
                FROM product p
                LEFT JOIN product_channel_availability c
                       ON c.product_id = p.product_id AND c.sales_channel = 'ONLINE_STORE'
                WHERE p.product_id > COALESCE(CAST(? AS uuid), CAST('00000000-0000-0000-0000-000000000000' AS uuid))
                ORDER BY p.product_id
                LIMIT ?
                """, (rs, row) -> new ProductSearchDocument(rs.getObject("product_id", UUID.class),
                rs.getLong("version"), rs.getObject("seller_id", UUID.class),
                rs.getObject("primary_category_id", UUID.class), rs.getString("name"), rs.getString("description"),
                rs.getString("status"), rs.getBoolean("online_available")), afterProductId, limit);
    }
}
