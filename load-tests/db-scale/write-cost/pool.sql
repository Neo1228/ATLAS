-- pgbench pool: 200,000 CAPTURED campaign payments (attempt.order_id set) whose order has no refund yet.
-- Every pgbench transaction draws one row at random; bench rows are marked amount_won = 1 and removed between runs.
DROP TABLE IF EXISTS bench_pool;
CREATE TABLE bench_pool AS
SELECT row_number() OVER () AS k, a.attempt_id, o.order_id, o.seller_id, a.provider_capture_id AS capture_id
FROM (SELECT attempt_id, order_id, provider_capture_id FROM payment_attempt
      WHERE state = 'CAPTURED' AND order_id IS NOT NULL AND provider_capture_id IS NOT NULL AND random() < 0.2
      LIMIT 200000) a
JOIN purchase_order o ON o.order_id = a.order_id
WHERE NOT EXISTS (SELECT 1 FROM order_refund_request r WHERE r.order_id = o.order_id);
ALTER TABLE bench_pool ADD PRIMARY KEY (k);
ANALYZE bench_pool;
SELECT count(*) AS pool_rows, min(k), max(k) FROM bench_pool;
