package com.atlas.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.catalog.dto.response.ProductSearchReadModelResponse;
import com.atlas.catalog.repository.PostgresProductSearchRepository;
import com.atlas.catalog.repository.ProductChangeEventRepository;
import com.atlas.catalog.service.impl.ProductSearchServiceImpl;
import com.atlas.support.ReadModelTestDatabase;
import com.atlas.support.SharedPostgresContainer;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * read model은 원본에서 다시 만들 수 있어야 한다(#1363). 이벤트가 유실돼 read model이 비거나 낡은 상태에서
 * 재색인이 원본과 같은 version으로 수렴하고, 다시 실행해도 변경이 없는지 확인한다.
 */
@Testcontainers
class ProductSearchReindexIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    @Test
    void reindexRebuildsLostReadModelAndIsIdempotent() {
        JdbcTemplate source = sourceDatabase();
        DataSource searchDataSource = ReadModelTestDatabase.migrated(POSTGRES, "classpath:db/catalog-search");
        JdbcTemplate search = new JdbcTemplate(searchDataSource);
        ProductSearchServiceImpl service = new ProductSearchServiceImpl(
                new PostgresProductSearchRepository(searchDataSource), new ProductChangeEventRepository(source));
        List<UUID> ids = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        for (int i = 0; i < ids.size(); i++) {
            insert(source, ids.get(i), i, i == 0);
        }

        ProductSearchReadModelResponse.Reindex first = service.reindex();
        assertThat(first.scanned()).isEqualTo(4);
        assertThat(first.applied()).isEqualTo(4);
        assertThat(search.queryForObject("SELECT count(*) FROM product_search", Integer.class)).isEqualTo(4);

        // 이벤트 유실을 흉내: read model 행을 지우고 원본 한 건은 version을 올린다.
        search.update("DELETE FROM product_search WHERE product_id = ?", ids.get(1));
        source.update("UPDATE product SET version = 9, status = 'INACTIVE' WHERE product_id = ?", ids.get(2));

        ProductSearchReadModelResponse.Reindex second = service.reindex();
        assertThat(second.scanned()).isEqualTo(4);
        assertThat(second.applied()).as("지워진 1건과 version이 오른 1건만 반영").isEqualTo(2);
        assertThat(search.queryForObject("SELECT version FROM product_search WHERE product_id = ?", Long.class,
                ids.get(2))).isEqualTo(9L);
        assertThat(search.queryForObject("SELECT online_available FROM product_search WHERE product_id = ?",
                Boolean.class, ids.get(0))).isTrue();

        assertThat(service.reindex().applied()).as("재실행은 변경 0건").isZero();
    }

    private static JdbcTemplate sourceDatabase() {
        String schema = "reindex_source_" + UUID.randomUUID().toString().replace("-", "");
        new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword())).execute("CREATE SCHEMA " + schema);
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl()
                + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "currentSchema=" + schema,
                POSTGRES.getUsername(), POSTGRES.getPassword()));
        jdbc.execute("""
                CREATE TABLE product (product_id uuid PRIMARY KEY, version bigint NOT NULL, seller_id uuid NOT NULL,
                    primary_category_id uuid NOT NULL, name text NOT NULL, description text, status varchar(16) NOT NULL)""");
        jdbc.execute("""
                CREATE TABLE product_channel_availability (product_id uuid NOT NULL, sales_channel varchar(32) NOT NULL,
                    available boolean NOT NULL, PRIMARY KEY (product_id, sales_channel))""");
        return jdbc;
    }

    private static void insert(JdbcTemplate source, UUID id, int index, boolean online) {
        source.update("INSERT INTO product VALUES (?, ?, ?, ?, ?, ?, 'ACTIVE')", id, index, UUID.randomUUID(),
                UUID.randomUUID(), "러닝화 " + index, "설명");
        if (online) {
            source.update("INSERT INTO product_channel_availability VALUES (?, 'ONLINE_STORE', TRUE)", id);
        }
    }
}
