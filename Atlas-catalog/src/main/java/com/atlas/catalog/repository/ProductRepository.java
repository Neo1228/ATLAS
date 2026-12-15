package com.atlas.catalog.repository;

import com.atlas.catalog.persistence.entity.Product;
import com.atlas.catalog.persistence.projection.ProductChannelAvailability;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ProductRepository extends JpaRepository<Product, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select product from Product product where product.productId = :productId and product.sellerId = :sellerId")
    Optional<Product> findByProductIdAndSellerIdForUpdate(@Param("productId") UUID productId,
            @Param("sellerId") UUID sellerId);
    List<Product> findAllByProductIdIn(List<UUID> productIds);

    @Query(value = """
            SELECT product_id AS "productId", sales_channel AS "salesChannel"
            FROM product_channel_availability
            WHERE product_id IN (:productIds) AND available = TRUE
            """, nativeQuery = true)
    List<ProductChannelAvailability> findAvailableChannelsByProductIdIn(
            @Param("productIds") List<UUID> productIds);

    default List<Product> findListingPage(UUID sellerId, UUID categoryId, String keyword, UUID cursorSeller,
            UUID cursorProduct, int limit) {
        return findListingPageByScope(sellerId, categoryId, keyword, cursorSeller, cursorProduct, limit,
                null, null, Instant.EPOCH, false);
    }

    default List<Product> findListingPage(UUID sellerId, UUID categoryId, String keyword, UUID cursorSeller,
            UUID cursorProduct, int limit, Long minPriceWon, Long maxPriceWon, Instant asOf) {
        return findListingPageByScope(sellerId, categoryId, keyword, cursorSeller, cursorProduct, limit,
                minPriceWon, maxPriceWon, asOf, false);
    }

    @Query(value = """
            SELECT p.*
            FROM product p
            WHERE p.product_id = :productId
                AND p.status = 'ACTIVE'
                AND EXISTS (SELECT 1 FROM product_channel_availability c
                    WHERE c.product_id = p.product_id AND c.sales_channel = 'ONLINE_STORE' AND c.available = TRUE)
            """, nativeQuery = true)
    Optional<Product> findPublicOrderableByProductId(@Param("productId") UUID productId);
    @Query(value = """
            SELECT EXISTS (
                SELECT 1 FROM product p
                WHERE p.product_id = :productId
                    AND p.status = 'ACTIVE'
                    AND EXISTS (SELECT 1 FROM product_channel_availability c
                        WHERE c.product_id = p.product_id AND c.sales_channel = 'ONLINE_STORE' AND c.available = TRUE)
            )
            """, nativeQuery = true)
    boolean existsPublicOrderableByProductId(@Param("productId") UUID productId);
    @Query(value = """
            SELECT DISTINCT p.product_id
            FROM product p
            JOIN product_channel_availability c ON c.product_id = p.product_id
            WHERE p.product_id IN (:productIds)
                AND p.status = 'ACTIVE'
                AND c.sales_channel = :channel AND c.available = TRUE
            """, nativeQuery = true)
    List<UUID> findOrderableProductIds(@Param("productIds") List<UUID> productIds,
            @Param("channel") String channel);
    @Query(value = """
            WITH RECURSIVE product_listing AS (
                SELECT p.*,
                    encode(set_byte(set_byte(uuid_send(p.seller_id), 0,
                        get_byte(uuid_send(p.seller_id), 0) # 128), 8,
                        get_byte(uuid_send(p.seller_id), 8) # 128), 'hex') COLLATE "C" AS seller_sort_key,
                    encode(set_byte(set_byte(uuid_send(p.product_id), 0,
                        get_byte(uuid_send(p.product_id), 0) # 128), 8,
                        get_byte(uuid_send(p.product_id), 8) # 128), 'hex') COLLATE "C" AS product_sort_key
                FROM product p
            ),
            effective_sku_price AS (
                SELECT sku.product_id,
                       CASE WHEN sku.sale_price_won IS NOT NULL
                                 AND sku.sale_starts_at <= CAST(:asOf AS timestamptz)
                                 AND CAST(:asOf AS timestamptz) < sku.sale_ends_at
                            THEN sku.sale_price_won ELSE sku.price_won END AS effective_price
                FROM seller_sku sku
            ),
            category_tree(category_id) AS (
                SELECT CAST(:categoryId AS uuid) WHERE CAST(:categoryId AS uuid) IS NOT NULL
                UNION
                SELECT child.category_id FROM product_category child
                JOIN category_tree parent ON child.parent_category_id = parent.category_id
                WHERE child.seller_id = CAST(:sellerId AS uuid)
            ),
            cursor_key AS (
                SELECT
                    encode(set_byte(set_byte(uuid_send(CAST(:cursorSeller AS uuid)), 0,
                        get_byte(uuid_send(CAST(:cursorSeller AS uuid)), 0) # 128), 8,
                        get_byte(uuid_send(CAST(:cursorSeller AS uuid)), 8) # 128), 'hex') COLLATE "C"
                        AS seller_sort_key,
                    encode(set_byte(set_byte(uuid_send(CAST(:cursorProduct AS uuid)), 0,
                        get_byte(uuid_send(CAST(:cursorProduct AS uuid)), 0) # 128), 8,
                        get_byte(uuid_send(CAST(:cursorProduct AS uuid)), 8) # 128), 'hex') COLLATE "C"
                        AS product_sort_key
            )
            SELECT p.product_id, p.seller_id, p.primary_category_id, p.name, p.description, p.status, p.version
            FROM product_listing p CROSS JOIN cursor_key c
            WHERE (CAST(:sellerId AS uuid) IS NULL OR p.seller_id = CAST(:sellerId AS uuid))
                AND (CAST(:managementScope AS boolean) OR (p.status = 'ACTIVE'
                    AND EXISTS (SELECT 1 FROM product_channel_availability c
                        WHERE c.product_id = p.product_id AND c.sales_channel = 'ONLINE_STORE'
                            AND c.available = TRUE)))
                AND (CAST(:categoryId AS uuid) IS NULL OR p.primary_category_id IN
                    (SELECT category_id FROM category_tree) OR EXISTS (
                        SELECT 1 FROM product_category_assignment assignment
                        WHERE assignment.seller_id = p.seller_id AND assignment.product_id = p.product_id
                            AND assignment.category_id IN (SELECT category_id FROM category_tree)))
                -- `position(... in lower(name))` cannot use a trigram index, so every
                -- keyword search scanned the whole product table in listing order
                -- until LIMIT rows matched (measured 409 ms over 100k rows). The
                -- LIKE form is equivalent for our normalization (keyword is already
                -- trimmed and lowercased, see ProductServiceImpl) and is indexable.
                -- LIKE metacharacters in the user keyword are escaped so they keep
                -- matching literally, exactly as they did with position().
                AND (CAST(:keyword AS text) = ''
                    OR lower(p.name) LIKE '%' || replace(replace(replace(
                            CAST(:keyword AS text), '\\', '\\\\'), '%', '\\%'), '_', '\\_')
                        || '%' ESCAPE '\\')
            AND (CAST(:minPriceWon AS bigint) IS NULL AND CAST(:maxPriceWon AS bigint) IS NULL
                OR EXISTS (
                    SELECT 1
                    FROM effective_sku_price price
                    WHERE price.product_id = p.product_id
                      AND (CAST(:minPriceWon AS bigint) IS NULL
                           OR price.effective_price >= CAST(:minPriceWon AS bigint))
                      AND (CAST(:maxPriceWon AS bigint) IS NULL
                           OR price.effective_price <= CAST(:maxPriceWon AS bigint))
                ))
                AND (CAST(:cursorSeller AS uuid) IS NULL OR p.seller_sort_key > c.seller_sort_key
                    OR (p.seller_sort_key = c.seller_sort_key AND p.product_sort_key > c.product_sort_key))
            ORDER BY CASE WHEN CAST(:sellerId AS uuid) IS NOT NULL THEN NULL ELSE p.seller_sort_key END,
                     p.product_sort_key
            LIMIT :limit
            """, nativeQuery = true)
    List<Product> findListingPageByScope(@Param("sellerId") UUID sellerId, @Param("categoryId") UUID categoryId,
            @Param("keyword") String keyword, @Param("cursorSeller") UUID cursorSeller,
            @Param("cursorProduct") UUID cursorProduct, @Param("limit") int limit,
            @Param("minPriceWon") Long minPriceWon, @Param("maxPriceWon") Long maxPriceWon,
            @Param("asOf") Instant asOf, @Param("managementScope") boolean managementScope);

    /**
     * 공개 구매 가능 상품의 관련도 검색(ADR-0109, EXP-120). V14의 {@code catalog_search_terms}가 조사와 요청 동사를 떼고
     * {@code catalog_search_grams}가 한글 2-gram·영숫자 3-gram을 만든다. 검색어 n-gram n개 중 40% 이상({@code min_hits}
     * = ⌈2n/5⌉)이 상품명·설명에 있어야 후보가 되고, 상품명 겹침에 2배 가중을 둔 겹침 수({@code score})로 정렬한다. 동점은
     * 이름이 짧은(더 구체적인) 상품이 앞선다. 검색어 n-gram은 MATERIALIZED로 한 번만 계산한다.
     *
     * <p>찾는 순서(EXP-126). 단계 1은 검색어 n-gram을 모두 가진 상품({@code @>}, GIN 교집합)만 점수를 매긴다. 그 밖의 상품은
     * 겹침이 n - 1 이하이고 이름 겹침은 전체 겹침 이하라 점수가 3(n - 1) 이하이므로, 단계 1의 {@code limit}번째 점수가
     * 그보다 크면 단계 1의 상위 {@code limit}개가 곧 전체 순위다. 아니면 단계 2가 EXP-123의 비둘기집 probe로 찾는다:
     * {@code min_hits}개 이상 겹치는 상품은 {@code pg_stats} 빈도로 고른 가장 드문 {@code n - min_hits + 1}개 n-gram 중
     * 하나를 반드시 가진다(통계가 없으면 덜 줄일 뿐 결과는 같다).
     *
     * <p>단계 2를 건너뛰는 것은 바깥 {@code LIMIT}이 {@code level}을 바깥으로 한 LATERAL nested loop에서 단계 1의 행을
     * {@code limit}개 받으면 더 읽지 않는 데 기댄다. 단계 1이 끝나지 않으면 그 행은 모두 걸러지므로 결과는 언제나 한 단계의
     * 것이다. 재귀 CTE로 쓰면 계획 비용이 재귀 10회로 추정돼 JIT가 켜졌다(EXP-126). 판매 채널·가격 조건은 점수로 정렬한
     * 뒤 위에서부터 {@code limit}개가 찰 때까지만 본다. 이름이 검색어 n-gram을 모두 가지면 점수는 3n이라 세지 않는다.
     * 결과는 모든 n-gram으로 후보를 찾는 원래 식과 같아야 하고, {@code ProductSearchRelevanceIntegrationTest}가 대조한다.
     */
    @Query(value = """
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
                               WHERE s.schemaname = current_schema() AND s.tablename = 'product'
                                   AND s.attname = 'search_grams' AND NOT s.inherited
                           ) f ON f.elem = g
                           ORDER BY f.freq NULLS FIRST, g
                           LIMIT q.n - q.min_hits + 1) END AS probe
                FROM q CROSS JOIN LATERAL (VALUES (1, q.n), (2, q.min_hits)) AS h(step, hits_needed)
                WHERE q.n > 0 AND (h.step = 2 OR q.n > q.min_hits)
                ORDER BY h.step
            )
            SELECT page.product_id, page.seller_id, page.primary_category_id, page.name, page.description, page.status,
                   page.version
            FROM level l
            CROSS JOIN LATERAL (
                SELECT r.product_id, r.seller_id, r.primary_category_id, r.name, r.description, r.status, r.version,
                       count(*) OVER () AS found, min(y.score) OVER () AS last_score
                FROM (
                    SELECT x.product_id, x.name_size, x.score
                    FROM (
                        SELECT p.product_id, cardinality(p.search_name_grams) AS name_size,
                               CASE WHEN p.search_name_grams @> l.grams THEN 3 * cardinality(l.grams)
                                    ELSE 2 * m.name_hits + m.hits END AS score
                        FROM product p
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
                    WHERE (SELECT c.available FROM product_channel_availability c
                               WHERE c.product_id = x.product_id AND c.sales_channel = 'ONLINE_STORE')
                        AND (CAST(:minPriceWon AS bigint) IS NULL AND CAST(:maxPriceWon AS bigint) IS NULL
                            OR EXISTS (
                                SELECT 1 FROM seller_sku sku
                                WHERE sku.product_id = x.product_id
                                  AND (CASE WHEN sku.sale_price_won IS NOT NULL
                                                 AND sku.sale_starts_at <= CAST(:asOf AS timestamptz)
                                                 AND CAST(:asOf AS timestamptz) < sku.sale_ends_at
                                            THEN sku.sale_price_won ELSE sku.price_won END)
                                      BETWEEN COALESCE(CAST(:minPriceWon AS bigint), 0)
                                          AND COALESCE(CAST(:maxPriceWon AS bigint), 9223372036854775807)))
                    LIMIT :limit
                ) y
                JOIN product r ON r.product_id = y.product_id
                ORDER BY y.score DESC, y.name_size, y.product_id
            ) page
            WHERE l.final OR page.found = :limit AND page.last_score > 3 * (l.hits_needed - 1)
            LIMIT :limit
            """, nativeQuery = true)
    List<Product> searchPublic(@Param("query") String query, @Param("minPriceWon") Long minPriceWon,
            @Param("maxPriceWon") Long maxPriceWon, @Param("asOf") Instant asOf, @Param("limit") int limit);

    /**
     * {@link #searchPublic}과 결과가 같고, 단계 1 행의 겹침 수 계산만 줄인 변형(EXP-190, #1259, 기본 꺼짐:
     * {@code atlas.catalog.search.stage-one-hits-known}). 단계 1의 후보는 {@code search_grams @> required}(검색어 n-gram
     * 전부)를 만족하므로 겹침 수 {@code hits}는 언제나 검색어 n-gram 수 n이다. 그래서 단계 1에서는 상품마다
     * {@code search_grams} 배열을 열어 n-gram을 하나씩 찾는 대신 {@code l.step = 1}에서 곧바로 참으로 센다(단락 평가). 단계 2의
     * 식과 정렬, 종료 조건은 원래 식과 같다. 결과 동일성은 {@code ProductSearchRelevanceIntegrationTest}가 원래 식과 대조한다.
     * 채택하면 이 메서드를 지우고 {@link #searchPublic}의 한 줄만 바꾼다.
     */
    @Query(value = """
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
                               WHERE s.schemaname = current_schema() AND s.tablename = 'product'
                                   AND s.attname = 'search_grams' AND NOT s.inherited
                           ) f ON f.elem = g
                           ORDER BY f.freq NULLS FIRST, g
                           LIMIT q.n - q.min_hits + 1) END AS probe
                FROM q CROSS JOIN LATERAL (VALUES (1, q.n), (2, q.min_hits)) AS h(step, hits_needed)
                WHERE q.n > 0 AND (h.step = 2 OR q.n > q.min_hits)
                ORDER BY h.step
            )
            SELECT page.product_id, page.seller_id, page.primary_category_id, page.name, page.description, page.status,
                   page.version
            FROM level l
            CROSS JOIN LATERAL (
                SELECT r.product_id, r.seller_id, r.primary_category_id, r.name, r.description, r.status, r.version,
                       count(*) OVER () AS found, min(y.score) OVER () AS last_score
                FROM (
                    SELECT x.product_id, x.name_size, x.score
                    FROM (
                        SELECT p.product_id, cardinality(p.search_name_grams) AS name_size,
                               CASE WHEN p.search_name_grams @> l.grams THEN 3 * cardinality(l.grams)
                                    ELSE 2 * m.name_hits + m.hits END AS score
                        FROM product p
                        CROSS JOIN LATERAL (
                            SELECT count(*) FILTER (WHERE l.step = 1 OR g = ANY (p.search_grams)) AS hits,
                                   count(*) FILTER (WHERE g = ANY (p.search_name_grams)) AS name_hits
                            FROM unnest(l.grams) AS g
                            WHERE NOT p.search_name_grams @> l.grams
                        ) m
                        WHERE (p.search_grams @> l.required OR p.search_grams && l.probe)
                            AND p.status = 'ACTIVE'
                            AND (p.search_name_grams @> l.grams OR m.hits >= l.hits_needed)
                        ORDER BY score DESC, name_size, p.product_id
                    ) x
                    WHERE (SELECT c.available FROM product_channel_availability c
                               WHERE c.product_id = x.product_id AND c.sales_channel = 'ONLINE_STORE')
                        AND (CAST(:minPriceWon AS bigint) IS NULL AND CAST(:maxPriceWon AS bigint) IS NULL
                            OR EXISTS (
                                SELECT 1 FROM seller_sku sku
                                WHERE sku.product_id = x.product_id
                                  AND (CASE WHEN sku.sale_price_won IS NOT NULL
                                                 AND sku.sale_starts_at <= CAST(:asOf AS timestamptz)
                                                 AND CAST(:asOf AS timestamptz) < sku.sale_ends_at
                                            THEN sku.sale_price_won ELSE sku.price_won END)
                                      BETWEEN COALESCE(CAST(:minPriceWon AS bigint), 0)
                                          AND COALESCE(CAST(:maxPriceWon AS bigint), 9223372036854775807)))
                    LIMIT :limit
                ) y
                JOIN product r ON r.product_id = y.product_id
                ORDER BY y.score DESC, y.name_size, y.product_id
            ) page
            WHERE l.final OR page.found = :limit AND page.last_score > 3 * (l.hits_needed - 1)
            LIMIT :limit
            """, nativeQuery = true)
    List<Product> searchPublicKnownStageOneHits(@Param("query") String query, @Param("minPriceWon") Long minPriceWon,
            @Param("maxPriceWon") Long maxPriceWon, @Param("asOf") Instant asOf, @Param("limit") int limit);
}
