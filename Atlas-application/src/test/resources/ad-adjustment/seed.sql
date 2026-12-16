-- EXP-224 전용 PostgreSQL 컨테이너. 모든 제약·불변 트리거와 원래 인덱스를 유지한다.
-- 동일한 전환 시각에서 UUID만으로 순위가 정해진다. 앞·중간·끝에 변경 대상을 나눠 둔다.
CREATE TABLE exp_1339_input AS
WITH ranked AS (
    SELECT p.*, n,
        CASE
            WHEN n <= targets / 3 THEN n
            WHEN n > targets / 3 + history / 2 AND n <= 2 * targets / 3 + history / 2 THEN n - history / 2
            WHEN n > history + 2 * targets / 3 THEN n - history
        END AS seq,
        CASE WHEN n <= targets / 3 + history / 2 THEN n - targets / 3 ELSE n - 2 * targets / 3 END AS h
    FROM exp_1339_parameters p CROSS JOIN LATERAL generate_series(1, p.history + p.targets) g(n)
)
SELECT n, seq, seller_id, product_id, campaign_id, creative_id, paid_at,
       ('00000000-0000-4000-8000-' || lpad(n::text, 12, '0'))::uuid AS bid_id,
       md5('1339:checkout:' || n)::uuid AS checkout_id,
       md5('1339:order:' || n)::uuid AS order_id,
       md5('1339:refund:' || n)::uuid AS refund_id,
       md5('1339:token:' || n) AS token,
       CASE WHEN seq IS NULL THEN 1 ELSE items END AS width,
       CASE WHEN seq IS NOT NULL THEN 0 WHEN h % 10 = 0 THEN 2 WHEN h % 10 IN (8,9) THEN 1 ELSE 0 END AS prior,
       seq IS NOT NULL AND seq % items = 0 AS offered,
       n = history + targets AND defer_last AS deferred
FROM ranked;
ALTER TABLE exp_1339_input ADD PRIMARY KEY (n);
CREATE UNIQUE INDEX exp_1339_refund ON exp_1339_input(refund_id);

INSERT INTO ad_campaign(campaign_id, seller_id, name, status, daily_budget_won, bid_cpm_micros,
                        starts_at, ends_at, created_at)
SELECT campaign_id, seller_id, 'EXP-224', 'ACTIVE', 1000000, 1000000000,
       paid_at - interval '1 day', paid_at + interval '90 days', paid_at - interval '1 day'
FROM exp_1339_parameters;
INSERT INTO ad_creative(creative_id, campaign_id, headline, image_url, landing_sku_id, product_id, width, height, status)
SELECT creative_id, campaign_id, 'EXP-224', 'https://img.example/ad.png', 'exp-a-' || product_id, product_id,
       300, 250, 'ACTIVE' FROM exp_1339_parameters;
INSERT INTO ad_budget_bucket(campaign_id, budget_date, limit_won, spent_micros, shard_no)
SELECT campaign_id, (paid_at AT TIME ZONE 'UTC')::date, 125000,
       ((history + targets) / 8 + CASE WHEN shard < (history + targets) % 8 THEN 1 ELSE 0 END)::bigint * 1000000, shard
FROM exp_1339_parameters CROSS JOIN generate_series(0,7) g(shard);
INSERT INTO ad_bid_reservation(bid_id, request_id, imp_id, campaign_id, creative_id, budget_date, shard_no,
                               amount_micros, status, expires_at, created_at, attribution_token)
SELECT bid_id, 'req-' || n, 'imp-' || n, campaign_id, creative_id, (paid_at AT TIME ZONE 'UTC')::date, (n-1) % 8,
       1000000, 'CHARGED', paid_at + interval '1 min', paid_at - interval '10 sec', token
FROM exp_1339_input;
INSERT INTO buyer_checkout(checkout_id, buyer_ref, idempotency_key, state, total_won, created_at, updated_at)
SELECT checkout_id, 'exp-' || n, 'co-' || n, 'PAID', width * 20000, paid_at - interval '1 sec', paid_at
FROM exp_1339_input;
INSERT INTO purchase_order(order_id, seller_id, buyer_ref, state, checkout_expires_at, created_at, updated_at,
                           order_source, checkout_id, checkout_key)
SELECT order_id, seller_id, 'exp-' || n, 'PAID', paid_at + interval '10 min', paid_at - interval '1 sec',
       paid_at, 'CART', checkout_id, 'co-' || n FROM exp_1339_input;
INSERT INTO order_item(order_item_id, order_id, product_id, seller_id, sku_id, product_name,
                       quantity, unit_price_won, attribution_token)
SELECT md5('1339:item:' || n || ':' || i)::uuid, order_id, product_id, seller_id,
       (CASE WHEN i = 1 THEN 'exp-a-' ELSE 'exp-b-' END) || product_id, 'EXP-224', 2, 10000, token
FROM exp_1339_input CROSS JOIN LATERAL generate_series(1,width) g(i);
INSERT INTO ad_event(event_id, event_type, bid_id, occurred_at, received_at, payload_hash)
SELECT 'imp-' || n, 'IMPRESSION', bid_id, paid_at - interval '8 sec', paid_at - interval '8 sec',
       repeat(md5('imp:' || n),2) FROM exp_1339_input
UNION ALL
SELECT 'click-' || n, 'CLICK', bid_id, paid_at - interval '5 sec', paid_at - interval '5 sec',
       repeat(md5('click:' || n),2) FROM exp_1339_input;
INSERT INTO ad_billing_ledger(entry_id, bid_id, event_id, entry_type, amount_micros, created_at)
SELECT md5('1339:ledger:' || n)::uuid, bid_id, 'imp-' || n, 'CHARGE', 1000000, paid_at - interval '8 sec'
FROM exp_1339_input;
INSERT INTO ad_event(event_id, event_type, bid_id, occurred_at, received_at, payload_hash, order_id, value_micros)
SELECT 'order-paid:' || bid_id, 'CONVERSION', bid_id, paid_at, paid_at, repeat(md5('paid:' || n),2),
       order_id, width * 20000000000 FROM exp_1339_input WHERE NOT deferred;
INSERT INTO ad_conversion_item(conversion_event_id, order_item_id, value_micros)
SELECT 'order-paid:' || x.bid_id, i.order_item_id, 20000000000
FROM exp_1339_input x JOIN order_item i USING(order_id) WHERE NOT deferred;
INSERT INTO order_refund_request(refund_id, order_id, seller_id, idempotency_key, amount_won,
                                 refund_status, created_at, payment_refund_status)
SELECT refund_id, order_id, seller_id, 'refund-' || n, width * greatest(prior,1) * 10000,
       CASE WHEN prior = 2 THEN 'FULLY_RECORDED' ELSE 'PARTIALLY_RECORDED' END,
       paid_at + interval '1 day', CASE WHEN prior = 0 THEN 'PENDING' ELSE 'COMPLETED' END
FROM exp_1339_input WHERE offered OR prior > 0;
INSERT INTO order_refund_request_item(refund_id, order_item_id, quantity)
SELECT x.refund_id, i.order_item_id, greatest(x.prior,1)
FROM exp_1339_input x JOIN order_item i USING(order_id) WHERE offered OR prior > 0;
INSERT INTO ad_conversion_adjustment(conversion_event_id, bid_id, adjustment_type, reason, delta_value_micros,
                                     adjustment_key, source_type, source_id, occurred_at, recorded_at)
SELECT 'order-paid:' || x.bid_id, x.bid_id, 'RETRACT', 'REFUND', -10000000000 * x.prior,
       'ad-refund:' || x.bid_id || ':' || x.refund_id || ':' || i.order_item_id,
       'ORDER_REFUND', x.refund_id || ':' || i.order_item_id, paid_at + interval '1 day', paid_at + interval '1 day'
FROM exp_1339_input x JOIN order_item i USING(order_id) WHERE prior > 0;

-- 기대값은 사전 입력과 주문 원천에서만 계산한다. 광고 후보·항목·보정 SQL 재사용 금지.
CREATE VIEW exp_1339_expected AS
SELECT 'order-paid:' || x.bid_id AS event_id, x.bid_id, 'ORDER_REFUND' AS source_type,
       r.refund_id || ':' || i.order_item_id AS source_id,
       -i.unit_price_won * ri.quantity * 1000000 AS delta
FROM exp_1339_input x
JOIN order_refund_request r ON r.order_id = x.order_id
JOIN order_refund_request_item ri ON ri.refund_id = r.refund_id
JOIN order_item i ON i.order_id = x.order_id AND i.order_item_id = ri.order_item_id
WHERE r.payment_refund_status IN ('COMPLETED', 'NOT_APPLICABLE');
