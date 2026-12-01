-- 원본 이관(EXP-123·EXP-126), 이 PR에서 실행하지 않음.
WITH q AS MATERIALIZED (
    SELECT catalog_search_grams(catalog_search_terms(CAST(:query AS text))) AS grams
),
candidate AS (
    SELECT p.product_id, p.seller_id, p.primary_category_id, p.name, p.description, p.status,
           cardinality(p.search_name_grams) AS name_size,
           (SELECT count(*) FROM unnest(q.grams) g WHERE g = ANY (p.search_grams)) AS hits,
           (SELECT count(*) FROM unnest(q.grams) g WHERE g = ANY (p.search_name_grams)) AS name_hits,
           cardinality(q.grams) AS query_size
    FROM product p CROSS JOIN q
    WHERE p.search_grams && q.grams
        AND p.status = 'ACTIVE'
        AND EXISTS (SELECT 1 FROM product_channel_availability c
            WHERE c.product_id = p.product_id AND c.sales_channel = 'ONLINE_STORE' AND c.available = TRUE)
        AND (CAST(:minPriceWon AS bigint) IS NULL AND CAST(:maxPriceWon AS bigint) IS NULL
            OR EXISTS (
                SELECT 1 FROM seller_sku sku
                WHERE sku.product_id = p.product_id
                  AND (CASE WHEN sku.sale_price_won IS NOT NULL
                                 AND sku.sale_starts_at <= CAST(:asOf AS timestamptz)
                                 AND CAST(:asOf AS timestamptz) < sku.sale_ends_at
                            THEN sku.sale_price_won ELSE sku.price_won END)
                      BETWEEN COALESCE(CAST(:minPriceWon AS bigint), 0)
                          AND COALESCE(CAST(:maxPriceWon AS bigint), 9223372036854775807)))
    LIMIT 1000
)
SELECT product_id, seller_id, primary_category_id, name, description, status
FROM candidate
WHERE hits * 5 >= query_size * 2
ORDER BY 2 * name_hits + hits DESC, name_size, product_id
LIMIT :limit