-- Fill the V45 listing projection for the synthetic catalog of seed-catalog-read.sql.
--
-- The capacity seed inserts product rows directly and therefore skips the
-- application write path that maintains product_listing_projection. Without this
-- the listing route still returns rows but every page pays the fallback of an
-- empty projection; this makes the read path match the production shape.
--
-- Run once after seed-catalog-read.sql, before VACUUM ANALYZE.
INSERT INTO product_listing_projection (
    product_id, seller_id, status, primary_category_id, channels, categories, updated_at)
SELECT p.product_id, p.seller_id, p.status, p.primary_category_id,
       ARRAY['ONLINE_STORE']::text[], ARRAY[]::uuid[], now()
FROM product p
ON CONFLICT (product_id) DO NOTHING;
