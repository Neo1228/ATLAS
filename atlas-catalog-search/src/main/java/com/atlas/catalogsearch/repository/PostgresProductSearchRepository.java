package com.atlas.catalogsearch.repository;

import com.atlas.catalogsearch.persistence.projection.ProductSearchDocument;
import com.atlas.catalogsearch.persistence.projection.ProductSearchHit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/**
 * 후보 2: 쓰기 DB와 분리한 PostgreSQL 투영(ADR-0168). 검색 SQL은 atlas-catalog {@code ProductRepository.searchPublic}(EXP-126의
 * 단계 탐색)을 투영 table에 맞춰 옮긴 것이다. 달라진 점은 두 가지다. 판매 채널은 투영 열({@code online_available})로 보고,
 * 가격 조건은 이 시나리오 범위 밖이라 뺐다.
 */
@Repository
@ConditionalOnProperty(name = "atlas.catalog-search.store", havingValue = "postgres", matchIfMissing = true)
public class PostgresProductSearchRepository implements ProductSearchRepository {
    private static final String SEARCH_SQL = """
            WITH q AS MATERIALIZED (
                SELECT grams, cardinality(grams) AS n, (2 * cardinality(grams) + 4) / 5 AS min_hits
                FROM (SELECT catalog_search_grams(catalog_search_terms(CAST(:query AS text))) AS grams) t
            ),
            level AS MATERIALIZED (
                SELECT h.step, h.hits_needed, q.grams, h.step = 2 OR q.n = q.min_hits AS final,
                       CASE WHEN h.step = 1 THEN q.grams END AS required,
                       CASE WHEN h.step = 2 THEN ARRAY(
                           SELECT g
                           FROM unnest(q.grams) AS g
                           LEFT JOIN (
                               SELECT e.elem, e.freq
                               FROM pg_stats s
                               CROSS JOIN unnest(CAST(CAST(s.most_common_elems AS text) AS text[]),
                                                 s.most_common_elem_freqs) AS e(elem, freq)
                               WHERE s.schemaname = current_schema() AND s.tablename = 'product_search'
                                   AND s.attname = 'search_grams' AND NOT s.inherited
                           ) f ON f.elem = g
                           ORDER BY f.freq NULLS FIRST, g
                           LIMIT q.n - q.min_hits + 1) END AS probe
                FROM q CROSS JOIN LATERAL (VALUES (1, q.n), (2, q.min_hits)) AS h(step, hits_needed)
                WHERE q.n > 0 AND (h.step = 2 OR q.n > q.min_hits)
                ORDER BY h.step
            )
            SELECT page.product_id, page.seller_id, page.primary_category_id, page.name, page.description, page.score
            FROM level l
            CROSS JOIN LATERAL (
                SELECT r.product_id, r.seller_id, r.primary_category_id, r.name, r.description, y.score,
                       count(*) OVER () AS found, min(y.score) OVER () AS last_score
                FROM (
                    SELECT x.product_id, x.name_size, x.score, x.online_available
                    FROM (
                        SELECT p.product_id, p.online_available, cardinality(p.search_name_grams) AS name_size,
                               CASE WHEN p.search_name_grams @> l.grams THEN 3 * cardinality(l.grams)
                                    ELSE 2 * m.name_hits + m.hits END AS score
                        FROM product_search p
                        CROSS JOIN LATERAL (
                            SELECT count(*) FILTER (WHERE g = ANY (p.search_grams)) AS hits,
                                   count(*) FILTER (WHERE g = ANY (p.search_name_grams)) AS name_hits
                            FROM unnest(l.grams) AS g
                            WHERE NOT p.search_name_grams @> l.grams
                        ) m
                        WHERE (p.search_grams @> l.required OR p.search_grams && l.probe)
                            AND p.status = 'ACTIVE'
                            AND (p.search_name_grams @> l.grams OR m.hits >= l.hits_needed)
                        ORDER BY score DESC, name_size, p.product_id
                    ) x
                    WHERE x.online_available
                LIMIT :limit
                ) y
                JOIN product_search r ON r.product_id = y.product_id
                ORDER BY y.score DESC, y.name_size, y.product_id
            ) page
            WHERE l.final OR page.found = :limit AND page.last_score > 3 * (l.hits_needed - 1)
            LIMIT :limit
            """;

    private static final String UPSERT_SQL = """
            INSERT INTO product_search (product_id, version, seller_id, primary_category_id, name, description, status,
                                        online_available)
            SELECT CAST(d ->> 'productId' AS uuid), CAST(d ->> 'version' AS bigint), CAST(d ->> 'sellerId' AS uuid),
                   CAST(d ->> 'primaryCategoryId' AS uuid), d ->> 'name', d ->> 'description', d ->> 'status',
                   CAST(d ->> 'onlineAvailable' AS boolean)
            FROM jsonb_array_elements(CAST(:documents AS jsonb)) AS d
            ON CONFLICT (product_id) DO UPDATE
            SET version = EXCLUDED.version, seller_id = EXCLUDED.seller_id,
                primary_category_id = EXCLUDED.primary_category_id, name = EXCLUDED.name,
                description = EXCLUDED.description, status = EXCLUDED.status,
                online_available = EXCLUDED.online_available, indexed_at = now()
            WHERE product_search.version < EXCLUDED.version
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public PostgresProductSearchRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public int upsertIfNewer(List<ProductSearchDocument> documents) {
        if (documents.isEmpty()) return 0;
        return jdbc.update(UPSERT_SQL, Map.of("documents", mapper.writeValueAsString(documents)));
    }

    @Override
    public List<ProductSearchHit> search(String query, int limit) {
        return jdbc.query(SEARCH_SQL, Map.of("query", query, "limit", limit),
                (rs, row) -> new ProductSearchHit(rs.getObject("product_id", UUID.class),
                        rs.getObject("seller_id", UUID.class), rs.getObject("primary_category_id", UUID.class),
                        rs.getString("name"), rs.getString("description"), rs.getDouble("score")));
    }

    @Override
    public long count() {
        Long count = jdbc.getJdbcTemplate().queryForObject("SELECT count(*) FROM product_search", Long.class);
        return count == null ? 0 : count;
    }
}
