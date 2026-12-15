package com.atlas.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.catalog.persistence.projection.ProductSearchDocument;
import com.atlas.catalog.persistence.projection.ProductSearchHit;
import com.atlas.catalog.repository.PostgresProductSearchRepository;
import com.atlas.catalog.repository.ProductSearchRepository;
import com.atlas.support.ReadModelTestDatabase;
import com.atlas.support.SharedPostgresContainer;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * version-gated upsert의 불변식(ADR-0168): 어떤 순서·중복으로 이벤트가 와도 가장 높은 version의 상태로 수렴하고,
 * 낮거나 같은 version은 반영되지 않는다. 검색은 ACTIVE + ONLINE_STORE 상품만 돌려준다.
 */
@Testcontainers
class ProductSearchRepositoryIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = SharedPostgresContainer.create();

    private final DataSource dataSource = ReadModelTestDatabase.migrated(POSTGRES, "classpath:db/catalog-search");
    private final JdbcTemplate jdbc = new JdbcTemplate(dataSource);
    private final ProductSearchRepository store = new PostgresProductSearchRepository(dataSource);

    @Test
    void reversedAndDuplicatedVersionsConvergeToTheHighestVersion() {
        UUID id = UUID.randomUUID();
        // 도착 순서: v3, v1, v3(중복), v2. 마지막 상태는 v3여야 한다.
        assertThat(store.upsertIfNewer(List.of(doc(id, 3, "운동화 블랙", "ACTIVE", true)))).isEqualTo(1);
        assertThat(store.upsertIfNewer(List.of(doc(id, 1, "운동화 화이트", "ACTIVE", true)))).isZero();
        assertThat(store.upsertIfNewer(List.of(doc(id, 3, "운동화 블랙", "ACTIVE", true)))).isZero();
        assertThat(store.upsertIfNewer(List.of(doc(id, 2, "운동화 레드", "INACTIVE", false)))).isZero();

        assertThat(jdbc.queryForObject("SELECT version FROM product_search WHERE product_id = ?", Long.class, id))
                .isEqualTo(3L);
        assertThat(jdbc.queryForObject("SELECT name FROM product_search WHERE product_id = ?", String.class, id))
                .isEqualTo("운동화 블랙");
    }

    @Test
    void searchReturnsOnlyActiveOnlineProductsAndFollowsLaterStateChanges() {
        UUID id = UUID.randomUUID();
        store.upsertIfNewer(List.of(doc(id, 1, "러닝화 쿠션 좋은 블루", "ACTIVE", true)));
        assertThat(ids(store.search("러닝화", 10))).contains(id);

        store.upsertIfNewer(List.of(doc(id, 2, "러닝화 쿠션 좋은 블루", "ACTIVE", false)));
        assertThat(ids(store.search("러닝화", 10))).doesNotContain(id);

        store.upsertIfNewer(List.of(doc(id, 3, "러닝화 쿠션 좋은 블루", "INACTIVE", true)));
        assertThat(ids(store.search("러닝화", 10))).doesNotContain(id);
    }

    private static List<UUID> ids(List<ProductSearchHit> hits) {
        return hits.stream().map(ProductSearchHit::productId).toList();
    }

    private static ProductSearchDocument doc(UUID id, long version, String name, String status, boolean online) {
        return new ProductSearchDocument(id, version, UUID.randomUUID(), UUID.randomUUID(), name, "설명", status, online);
    }
}
