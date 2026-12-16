-- EXP-228. 전용 컨테이너의 새 DB에서만 실행한다. FK·추가 전용·균형·환불 상한 검사를 끄지 않는다.
CREATE TEMP TABLE audit_input (
    seed bigint, singles int, checkouts int, refunds int, payouts int, pairs int, skew boolean,
    first_index int, last_index int
);
-- setup
CREATE TEMP TABLE merchants AS
SELECT n, md5(seed || ':seller:' || n)::uuid AS seller_id, 'audit-' || n AS sku_id,
       md5(seed || ':category:' || n)::uuid AS category_id, md5(seed || ':product:' || n)::uuid AS product_id,
       md5(seed || ':location:' || n)::uuid AS location_id, md5(seed || ':campaign:' || n)::uuid AS campaign_id,
       timestamptz '2026-01-01 00:00:00Z' AS posted
FROM audit_input, generate_series(0, 99) n;
INSERT INTO seller (seller_id) SELECT seller_id FROM merchants;
INSERT INTO product_category (category_id, seller_id, code, name)
SELECT category_id, seller_id, sku_id, sku_id FROM merchants;
INSERT INTO product (product_id, seller_id, name, primary_category_id)
SELECT product_id, seller_id, sku_id, category_id FROM merchants;
INSERT INTO seller_sku (seller_id, sku_id, created_at, product_id, price_won)
SELECT seller_id, sku_id, posted, product_id, 1000 FROM merchants;
INSERT INTO inventory_location (location_id, seller_id, location_code, name)
SELECT location_id, seller_id, sku_id, sku_id FROM merchants;
INSERT INTO inventory_pool (seller_id, location_id, sku_id, initial_capacity, available, reserved, claimed)
SELECT seller_id, location_id, sku_id, 0, 0, 0, 0 FROM merchants;
INSERT INTO campaign (campaign_id, seller_id, sku_id, status, queue_ticket_ttl_seconds, created_at)
SELECT campaign_id, seller_id, sku_id, 'OPEN', 3600, posted FROM merchants;
INSERT INTO admission_counter (seller_id, sku_id, last_sequence)
SELECT seller_id, sku_id, singles + pairs FROM merchants, audit_input;
-- batch
-- 이미 결제 결과를 받은 단독 주문과 환불. 아직 확정하지 않은 건은 과거 자료와 ID를 공유하지 않는다.
CREATE TEMP TABLE single_orders ON COMMIT DROP AS
SELECT m.*, i, i > singles AS pending, i <= refunds AS refunded, i <= refunds + pairs AS has_refund,
       md5(seed || ':order:' || i)::uuid AS oid, md5(seed || ':attempt:' || i)::uuid AS aid,
       md5(seed || ':ticket:' || i)::uuid AS ticket, md5(seed || ':line:' || i)::uuid AS line,
       md5(seed || ':reserve:' || i)::uuid AS reservation, md5(seed || ':operation:' || i)::uuid AS op,
       md5(seed || ':refund:' || i)::uuid AS rid, md5(seed || ':request:' || i)::uuid AS request,
       md5(seed || ':single-journal:' || i)::uuid AS jid, md5(seed || ':refund-journal:' || i)::uuid AS rjid
FROM audit_input CROSS JOIN LATERAL generate_series(first_index, least(last_index, singles + pairs)) i
JOIN merchants m ON true
WHERE m.n = CASE WHEN skew AND i % 2 = 0 THEN 0 WHEN skew THEN 1 + (i / 2) % 99 ELSE i % 100 END;
INSERT INTO admission_ticket (ticket_id, campaign_id, seller_id, sku_id, buyer_ref, idempotency_key,
        sequence, status, checkout_slot_held, created_at)
SELECT ticket, campaign_id, seller_id, sku_id, oid::text, oid::text, i, 'CHECKOUT_SUBMITTED', false, posted
FROM single_orders;
INSERT INTO purchase_order (order_id, seller_id, campaign_id, ticket_id, buyer_ref, state, checkout_expires_at,
        payment_attempt_id, created_at, updated_at, fulfillment_location_id)
SELECT oid, seller_id, campaign_id, ticket, oid::text, CASE WHEN pending THEN 'PAYMENT_PENDING' ELSE 'PAID' END,
       timestamptz '2099-01-01 00:00:00Z', aid, posted, posted, location_id FROM single_orders;
INSERT INTO inventory_reservation (order_id, campaign_id, seller_id, sku_id, quantity, status, reservation_id,
        location_id, restored_quantity)
SELECT oid, campaign_id, seller_id, sku_id, 10, CASE WHEN pending THEN 'RESERVED' ELSE 'CLAIMED' END,
       reservation, location_id, refunded::int FROM single_orders;
INSERT INTO order_item (order_item_id, order_id, product_id, seller_id, sku_id, product_name, quantity, unit_price_won)
SELECT line, oid, product_id, seller_id, sku_id, sku_id, 10, 1000 FROM single_orders;
INSERT INTO payment_attempt (order_id, attempt_id, state, payment_phase, authorization_active, total_won,
        provider_capture_id)
SELECT oid, aid, 'CAPTURED', 'CAPTURE', false, 10000, aid::text FROM single_orders;
INSERT INTO settlement_journal (journal_id, source_order_id, source_attempt_id, seller_id, gross_amount_won,
        fee_amount_won, reserve_amount_won, fee_rate_bps, reserve_rate_bps, recorded_at)
SELECT jid, oid, aid, seller_id, 10000, 1000, 1000, 1000, 1000, posted FROM single_orders WHERE NOT pending;
INSERT INTO payment_refund_operation (refund_operation_id, attempt_id, capture_id, idempotency_key, amount_won,
        currency, provider_request_id, provider_refund_id, provider_status, refund_state, created_at, updated_at)
SELECT op, aid, aid::text, op::text, 1000, 'KRW', request, rid::text, 'COMPLETED', 'COMPLETED', posted, posted
FROM single_orders WHERE has_refund;
INSERT INTO order_refund_request (refund_id, order_id, seller_id, idempotency_key, amount_won, refund_status,
        created_at, payment_refund_operation_id, payment_refund_status, payment_idempotency_key)
SELECT rid, oid, seller_id, rid::text, 1000, 'PARTIALLY_RECORDED', posted, op,
       CASE WHEN refunded THEN 'COMPLETED' ELSE 'PENDING' END, op::text FROM single_orders WHERE has_refund;
INSERT INTO order_refund_request_item (refund_id, order_item_id, quantity)
SELECT rid, line, 1 FROM single_orders WHERE has_refund;
INSERT INTO order_refund_summary (order_id, seller_id, recorded_amount_won, refund_status, updated_at)
SELECT oid, seller_id, 1000, 'PARTIALLY_RECORDED', posted FROM single_orders WHERE refunded;
INSERT INTO settlement_refund_reservation (refund_id, order_id, seller_id, amount_won, status, created_at, updated_at)
SELECT rid, oid, seller_id, 1000, CASE WHEN refunded THEN 'POSTED' ELSE 'RESERVED' END, posted, posted
FROM single_orders WHERE has_refund;
INSERT INTO settlement_journal (journal_id, source_order_id, source_refund_id, seller_id, gross_amount_won, recorded_at)
SELECT rjid, oid, rid, seller_id, 1000, posted FROM single_orders WHERE refunded;

-- 두 판매자의 주문 한 건씩을 묶어 결제한다.
CREATE TEMP TABLE bundles ON COMMIT DROP AS
SELECT i, md5(seed || ':checkout:' || i)::uuid AS cid, md5(seed || ':cart-attempt:' || i)::uuid AS aid,
       md5(seed || ':cart-journal:' || i)::uuid AS jid, seed, timestamptz '2026-01-01 00:00:00Z' AS posted
FROM audit_input, generate_series(first_index, least(last_index, checkouts)) i;
CREATE TEMP TABLE cart_orders ON COMMIT DROP AS
SELECT b.cid, b.jid, b.aid, m.*, part, md5(b.seed || ':cart:' || i || ':' || part)::uuid AS oid,
       md5(b.seed || ':cart-line:' || i || ':' || part)::uuid AS line
FROM bundles b CROSS JOIN generate_series(0, 1) part JOIN merchants m ON m.n = (i + part) % 100;
INSERT INTO buyer_checkout (checkout_id, buyer_ref, idempotency_key, state, total_won, created_at, updated_at)
SELECT cid, cid::text, cid::text, 'PAID', 20000, posted, posted FROM bundles;
INSERT INTO purchase_order (order_id, seller_id, buyer_ref, state, checkout_expires_at, payment_attempt_id,
        created_at, updated_at, order_source, checkout_id, fulfillment_location_id)
SELECT oid, seller_id, cid::text, 'PAID', posted, aid, posted, posted, 'CART', cid, location_id FROM cart_orders;
INSERT INTO order_item (order_item_id, order_id, product_id, seller_id, sku_id, product_name, quantity, unit_price_won)
SELECT line, oid, product_id, seller_id, sku_id, sku_id, 10, 1000 FROM cart_orders;
INSERT INTO inventory_reservation (order_id, seller_id, sku_id, quantity, status, reservation_id, location_id)
SELECT oid, seller_id, sku_id, 10, 'CLAIMED', oid, location_id FROM cart_orders;
INSERT INTO payment_attempt (checkout_id, attempt_id, state, payment_phase, authorization_active, total_won)
SELECT cid, aid, 'CAPTURED', 'CAPTURE', false, 20000 FROM bundles;
INSERT INTO settlement_journal (journal_id, checkout_id, source_attempt_id, gross_amount_won, recorded_at)
SELECT jid, cid, aid, 20000, posted FROM bundles;
INSERT INTO settlement_seller_allocation (journal_id, order_id, seller_id, amount_won, allocation_ordinal, recorded_at)
SELECT jid, oid, seller_id, 10000, part, posted FROM cart_orders;

CREATE TEMP TABLE payouts ON COMMIT DROP AS
SELECT md5(seed || ':payout:' || i)::uuid AS pid, md5(seed || ':payout-journal:' || i)::uuid AS jid,
       seller_id, posted + i * interval '1 minute' AS settled
FROM audit_input CROSS JOIN LATERAL generate_series(first_index, least(last_index, payouts)) i
JOIN merchants m ON m.n = i % 100;
INSERT INTO settlement_payout (payout_id, seller_id, period_start, period_end, amount_won, state,
        idempotency_key, requested_at, sent_at, confirmed_at, updated_at, settled_amount_won)
SELECT pid, seller_id, settled - interval '1 minute', settled, 1000, 'CONFIRMED', pid::text, settled,
       settled, settled, settled, 1000 FROM payouts;
INSERT INTO settlement_journal (journal_id, source_payout_id, seller_id, gross_amount_won, recorded_at)
SELECT jid, pid, seller_id, 1000, settled FROM payouts;

-- V10의 커서 아래로 들어갈 과거 항목이다. 새 DB에서 마감 전 한 번만 적재한다.
INSERT INTO settlement_entry (entry_id, journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
SELECT uuidv7(interval '-1 day'), jid, seller_id, account, side, amount, posted
FROM (
    SELECT jid, seller_id, posted FROM single_orders WHERE NOT pending
    UNION ALL SELECT jid, seller_id, posted FROM cart_orders
) captures CROSS JOIN (VALUES ('PSP_CLEARING', 'DEBIT', 10000), ('SELLER_PAYABLE', 'CREDIT', 8000),
    ('SELLER_RESERVE', 'CREDIT', 1000), ('PLATFORM_FEE', 'CREDIT', 1000)) entry(account, side, amount);
INSERT INTO settlement_entry (entry_id, journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
SELECT uuidv7(interval '-1 day'), jid, seller_id, CASE WHEN debit THEN account ELSE 'PSP_CLEARING' END,
       CASE WHEN debit THEN 'DEBIT' ELSE 'CREDIT' END, 1000, posted
FROM (
    SELECT rjid AS jid, seller_id, 'SELLER_RESERVE' AS account, posted FROM single_orders WHERE refunded
    UNION ALL SELECT jid, seller_id, 'SELLER_PAYABLE', settled FROM payouts
) adjustments CROSS JOIN (VALUES (true), (false)) e(debit);
-- complete
UPDATE inventory_pool p SET initial_capacity = stats.total, available = stats.restored,
    reserved = stats.held, claimed = stats.total - stats.restored - stats.held
FROM (
    SELECT seller_id, sum(quantity) AS total, sum(restored_quantity) AS restored,
        coalesce(sum(quantity) FILTER (WHERE status='RESERVED'), 0) AS held
    FROM inventory_reservation GROUP BY seller_id
) stats WHERE p.seller_id = stats.seller_id;
ANALYZE;
