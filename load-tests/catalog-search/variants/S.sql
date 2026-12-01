-- S: 현재 ProductRepository.searchPublic 질의 (EXP-126). extract-S.py로 생성한다.
-- 매개변수: :query, :minPriceWon, :maxPriceWon, :asOf, :limit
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
SELECT page.product_id, page.seller_id, page.primary_category_id, page.name, page.description, page.status
FROM level l
CROSS JOIN LATERAL (
    SELECT r.product_id, r.seller_id, r.primary_category_id, r.name, r.description, r.status,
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
