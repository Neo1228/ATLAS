-- Local disposable fixture only; seed-catalog-read.sql must have populated the database.
-- start_ms is UTC epoch ms. shift= -/+ is used by the uncached, outside-window oracle.
\set ON_ERROR_STOP on
BEGIN;
DO $$
BEGIN
  IF (SELECT count(*) FROM product) <> 100000 OR (SELECT count(*) FROM seller_sku) <> 200000
     OR (SELECT count(*) FROM product WHERE name LIKE 'atlas needle %') <> 10 THEN
    RAISE EXCEPTION 'Unexpected catalog seed; refuse to change it';
  END IF;
END $$;
-- Target the first ACTUAL hit for both the needle and broad queries.
-- Matching products all have the maximum name score; tie-breaker = name_size, id.
WITH needle AS (
  SELECT product_id, row_number() OVER (ORDER BY cardinality(search_name_grams), product_id) AS n
  FROM product WHERE name LIKE 'atlas needle %'
), broad AS (
  SELECT product_id, 1 AS n FROM product WHERE name LIKE 'atlas broad catalog item %'
  ORDER BY cardinality(search_name_grams), product_id LIMIT 5
), target AS (
  SELECT * FROM needle UNION ALL SELECT * FROM broad
)
UPDATE seller_sku sku SET
  price_won = CASE WHEN t.n <> 1 THEN 9500 WHEN right(sku.sku_id, 2) = '-1' THEN 12000 ELSE 15000 END,
  sale_price_won = CASE WHEN t.n = 1 AND right(sku.sku_id, 2) = '-1' THEN 9000 END,
  sale_starts_at = CASE WHEN t.n = 1 AND right(sku.sku_id, 2) = '-1' THEN to_timestamp(:start_ms / 1000.0) END,
  sale_ends_at = CASE WHEN t.n = 1 AND right(sku.sku_id, 2) = '-1' THEN to_timestamp(:end_ms / 1000.0) END
FROM target t WHERE t.product_id = sku.product_id;
COMMIT;
SELECT md5(string_agg(product_id::text || ':' || sku_id || ':' || price_won::text || ':'
                      || coalesce(sale_price_won::text, '-'), ',' ORDER BY product_id, sku_id))
FROM seller_sku;
