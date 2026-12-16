-- 변경이 끝난 뒤 원천별로 대조한다. 거래 지연 측정 구간에는 실행하지 않는다.
WITH inputs AS (
    SELECT ?::bigint AS seed, ?::int AS singles, ?::int AS refunds, ?::int AS pairs
), jobs AS (
    SELECT i * 2 + kind AS seq, kind,
           md5(seed || ':order:' || idx)::uuid AS oid,
           md5(seed || ':attempt:' || idx)::uuid AS aid,
           md5(seed || ':refund:' || idx)::uuid AS rid,
           md5(seed || ':operation:' || idx)::uuid AS op
    FROM inputs, generate_series(0, pairs - 1) i, generate_series(0, 1) kind,
         LATERAL (SELECT 1 + i + CASE WHEN kind = 0 THEN singles ELSE refunds END AS idx) job
), matched AS (
    SELECT seq, kind, s.oid, o.seller_id, o.state, a.state AS payment, v.status, v.restored_quantity,
           r.payment_refund_status, p.refund_state, rr.status AS reservation, summary.recorded_amount_won,
           CASE WHEN kind = 0 THEN cap.journal_id ELSE ref.journal_id END AS jid,
           CASE WHEN kind = 0 THEN cap.gross_amount_won ELSE ref.gross_amount_won END AS gross
    FROM jobs s
    LEFT JOIN purchase_order o ON o.order_id = s.oid AND o.payment_attempt_id = s.aid
    LEFT JOIN payment_attempt a ON a.attempt_id = s.aid AND a.order_id = s.oid AND a.total_won = 10000
    LEFT JOIN inventory_reservation v ON v.order_id = s.oid AND v.seller_id = o.seller_id AND v.quantity = 10
    LEFT JOIN order_refund_request r ON r.refund_id = s.rid AND r.order_id = s.oid AND r.amount_won = 1000
    LEFT JOIN payment_refund_operation p ON p.refund_operation_id = s.op
        AND r.payment_refund_operation_id = s.op AND p.attempt_id = s.aid AND p.amount_won = 1000
    LEFT JOIN settlement_refund_reservation rr ON rr.refund_id = s.rid AND rr.amount_won = 1000
    LEFT JOIN order_refund_summary summary ON summary.order_id = s.oid
    LEFT JOIN settlement_journal cap ON cap.source_attempt_id = s.aid AND cap.source_order_id = s.oid
        AND cap.seller_id = o.seller_id
    LEFT JOIN settlement_journal ref ON ref.source_refund_id = s.rid AND ref.source_order_id = s.oid
        AND ref.seller_id = o.seller_id
)
SELECT seq, coalesce(
       state = 'PAID' AND payment = 'CAPTURED' AND status = 'CLAIMED' AND restored_quantity = kind
       AND gross = CASE WHEN kind = 0 THEN 10000 ELSE 1000 END
       AND (kind = 0 OR (payment_refund_status = 'COMPLETED' AND refund_state = 'COMPLETED'
              AND reservation = 'POSTED' AND recorded_amount_won = 1000))
       AND detail.debit = gross AND detail.credit = gross
       AND detail.entries = CASE WHEN kind = 0 THEN 4 ELSE 2 END
       AND detail.clearing = gross AND detail.reserve = 1000
       AND (kind = 1 OR (detail.payable = 8000 AND detail.fee = 1000)), false) AS ok
FROM matched m
CROSS JOIN LATERAL (
    SELECT sum(amount_won) FILTER (WHERE entry_side = 'DEBIT') AS debit,
           sum(amount_won) FILTER (WHERE entry_side = 'CREDIT') AS credit,
           sum(amount_won) FILTER (WHERE account_code = 'PSP_CLEARING') AS clearing,
           sum(amount_won) FILTER (WHERE account_code = 'SELLER_RESERVE') AS reserve,
           sum(amount_won) FILTER (WHERE account_code = 'SELLER_PAYABLE') AS payable,
           sum(amount_won) FILTER (WHERE account_code = 'PLATFORM_FEE') AS fee, count(*) AS entries
    FROM settlement_entry e WHERE e.journal_id = m.jid AND e.seller_id = m.seller_id
) detail ORDER BY seq
