package com.atlas.catalogsearch;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.catalogsearch.persistence.projection.ProductSearchDocument;
import com.atlas.catalogsearch.persistence.projection.ProductSearchHit;
import com.atlas.catalogsearch.repository.ProductSearchRepository;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * version-gated upsert의 불변식(ADR-0168): 어떤 순서·중복으로 이벤트가 와도 가장 높은 version의 상태로 수렴하고,
 * 낮거나 같은 version은 반영되지 않는다. 검색은 ACTIVE + ONLINE_STORE 상품만 돌려준다.
 */
@Testcontainers
@SpringBootTest(properties = "atlas.catalog-search.indexer.enabled=false")
class ProductSearchRepositoryIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.6");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired ProductSearchRepository store;
    @Autowired JdbcTemplate jdbc;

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
