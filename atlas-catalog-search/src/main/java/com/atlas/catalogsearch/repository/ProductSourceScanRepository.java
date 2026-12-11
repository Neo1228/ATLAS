package com.atlas.catalogsearch.repository;

import com.atlas.catalogsearch.persistence.projection.ProductSearchDocument;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Repository;

/**
 * 재색인용 원본 전체 스캔(ADR-0168). topic 보관 구간(72시간) 밖의 손실을 복구할 때만 쓰는 읽기 전용 경로이며, 원본 PostgreSQL의
 * {@code product}를 상품 id 순서로 읽는다. 원본 DB는 catalog가 소유하므로 읽기 전용 계정을 쓰고 업무 시간 밖에 돌린다.
 * 두 번째 DataSource를 bean으로 만들면 이 서비스의 JdbcTemplate 자동 구성이 꺼지므로 이 클래스가 직접 들고 있는다.
 */
@Repository
@ConditionalOnProperty(name = "atlas.catalog-search.source.url")
public class ProductSourceScanRepository {
    private final JdbcTemplate jdbc;

    public ProductSourceScanRepository(@Value("${atlas.catalog-search.source.url}") String url,
            @Value("${atlas.catalog-search.source.username}") String username,
            @Value("${atlas.catalog-search.source.password}") String password) {
        this.jdbc = new JdbcTemplate(new DriverManagerDataSource(url, username, password));
    }

    /** {@code afterProductId}보다 큰 상품을 id 순서로 최대 {@code limit}건 읽는다. 처음에는 null이다. */
    public List<ProductSearchDocument> scan(UUID afterProductId, int limit) {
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
