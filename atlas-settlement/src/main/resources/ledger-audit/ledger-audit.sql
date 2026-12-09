-- 원장 불변식 점검 질의 세트(읽기 전용). 한 문장이 한 점검이고 (check_name, violations) 한 행을 돌려준다.
-- 정상이면 모든 violations 가 0이다. SettlementLedgerAuditRepository 가 이 파일을 읽어 실행하고,
-- 운영자는 같은 파일을 psql -f 로 바로 돌릴 수 있다(백업 복원 뒤, 적용 전 사전 점검).
-- 문장 구분은 세미콜론이므로 주석에는 세미콜론을 쓰지 않는다.

-- 분개마다 차변 합 = 대변 합. capture, 환불, 지급 모두 닫힌 구조다.
SELECT 'JOURNAL_UNBALANCED' AS check_name, count(*) AS violations
FROM (
    SELECT journal_id
    FROM settlement_entry
    GROUP BY journal_id
    HAVING sum(amount_won) FILTER (WHERE entry_side = 'DEBIT')
        IS DISTINCT FROM sum(amount_won) FILTER (WHERE entry_side = 'CREDIT')
) unbalanced;

-- checkout 분개는 판매자별로 항목을 쓰므로 (분개, 판매자) 단위로도 균형이어야 한다.
SELECT 'SELLER_UNBALANCED' AS check_name, count(*) AS violations
FROM (
    SELECT journal_id, seller_id
    FROM settlement_entry
    GROUP BY journal_id, seller_id
    HAVING sum(amount_won) FILTER (WHERE entry_side = 'DEBIT')
        IS DISTINCT FROM sum(amount_won) FILTER (WHERE entry_side = 'CREDIT')
) unbalanced;

-- 항목이 하나도 없는 분개(커밋된 상태에서는 없어야 한다)
SELECT 'JOURNAL_WITHOUT_ENTRIES' AS check_name, count(*) AS violations
FROM settlement_journal j
WHERE NOT EXISTS (SELECT 1 FROM settlement_entry e WHERE e.journal_id = j.journal_id);

-- 분개가 없는 항목(외래 키가 막지만 NOT VALID 이거나 복제 역할로 들어온 행을 찾는다)
SELECT 'ENTRY_WITHOUT_JOURNAL' AS check_name, count(*) AS violations
FROM settlement_entry e
WHERE NOT EXISTS (SELECT 1 FROM settlement_journal j WHERE j.journal_id = e.journal_id);

-- capture 분개: 분개 행에 스냅샷한 총액, 수수료, 보류가 항목 합과 같다.
SELECT 'CAPTURE_SPLIT_MISMATCH' AS check_name, count(*) AS violations
FROM settlement_journal j
CROSS JOIN LATERAL (
    SELECT coalesce(sum(e.amount_won) FILTER (WHERE e.account_code = 'PSP_CLEARING' AND e.entry_side = 'DEBIT'), 0) AS clearing,
           coalesce(sum(e.amount_won) FILTER (WHERE e.account_code = 'PLATFORM_FEE' AND e.entry_side = 'CREDIT'), 0) AS fee,
           coalesce(sum(e.amount_won) FILTER (WHERE e.account_code = 'SELLER_RESERVE' AND e.entry_side = 'CREDIT'), 0) AS reserve
    FROM settlement_entry e
    WHERE e.journal_id = j.journal_id
) s
WHERE j.source_attempt_id IS NOT NULL AND j.checkout_id IS NULL
  AND (s.clearing <> j.gross_amount_won OR s.fee <> j.fee_amount_won OR s.reserve <> j.reserve_amount_won);

-- 환불 분개: PSP_CLEARING 대변 = 환불액
SELECT 'REFUND_CLEARING_MISMATCH' AS check_name, count(*) AS violations
FROM settlement_journal j
WHERE j.source_refund_id IS NOT NULL
  AND coalesce((SELECT sum(e.amount_won) FROM settlement_entry e
                WHERE e.journal_id = j.journal_id AND e.account_code = 'PSP_CLEARING' AND e.entry_side = 'CREDIT'), 0)
      <> j.gross_amount_won;

-- 환불 예약과 환불 분개: POSTED 예약은 같은 금액의 분개가 있고, 분개가 있으면 예약이 POSTED 이다.
SELECT 'REFUND_RESERVATION_MISMATCH' AS check_name, count(*) AS violations
FROM (
    SELECT r.refund_id
    FROM settlement_refund_reservation r
    LEFT JOIN settlement_journal j ON j.source_refund_id = r.refund_id
    WHERE (r.status = 'POSTED' AND (j.journal_id IS NULL OR j.gross_amount_won <> r.amount_won))
       OR (r.status <> 'POSTED' AND j.journal_id IS NOT NULL)
    UNION ALL
    SELECT j.source_refund_id
    FROM settlement_journal j
    WHERE j.source_refund_id IS NOT NULL
      AND NOT EXISTS (SELECT 1 FROM settlement_refund_reservation r WHERE r.refund_id = j.source_refund_id)
) violation;

-- checkout 분개: 판매자 할당 합 = 분개 총액 = PSP_CLEARING 차변
SELECT 'CHECKOUT_ALLOCATION_MISMATCH' AS check_name, count(*) AS violations
FROM settlement_journal j
WHERE j.checkout_id IS NOT NULL
  AND (coalesce((SELECT sum(a.amount_won) FROM settlement_seller_allocation a WHERE a.journal_id = j.journal_id), 0)
           <> j.gross_amount_won
       OR coalesce((SELECT sum(e.amount_won) FROM settlement_entry e
                    WHERE e.journal_id = j.journal_id AND e.account_code = 'PSP_CLEARING' AND e.entry_side = 'DEBIT'), 0)
           <> j.gross_amount_won);

-- 지급: 분개는 CONFIRMED 지급 행과 1:1 이고 금액이 맞다. 대변 PSP_CLEARING = 지급액 + 환율 반올림 + 제공자 수수료
SELECT 'PAYOUT_JOURNAL_MISMATCH' AS check_name, count(*) AS violations
FROM (
    SELECT p.payout_id
    FROM settlement_payout p
    LEFT JOIN settlement_journal j ON j.source_payout_id = p.payout_id
    WHERE (p.state = 'CONFIRMED' AND j.journal_id IS NULL)
       OR (p.state <> 'CONFIRMED' AND j.journal_id IS NOT NULL)
       OR (j.journal_id IS NOT NULL
           AND (j.seller_id <> p.seller_id
                OR j.gross_amount_won <> p.amount_won
                OR coalesce((SELECT sum(e.amount_won) FROM settlement_entry e
                             WHERE e.journal_id = j.journal_id AND e.account_code = 'SELLER_PAYABLE' AND e.entry_side = 'DEBIT'), 0)
                    <> p.amount_won
                OR coalesce((SELECT sum(e.amount_won) FROM settlement_entry e
                             WHERE e.journal_id = j.journal_id AND e.account_code = 'PSP_CLEARING' AND e.entry_side = 'CREDIT'), 0)
                    <> p.amount_won + p.payout_fx_rounding_expense_won + p.provider_fee_won))
) violation;

-- 판매자 항목은 그 판매자의 분개에만 있다(capture·환불·지급은 journal.seller_id, checkout 은 그 판매자 배분).
-- 정산서 기간 합계가 이 규칙으로 기간 안의 판매자 분개에서 항목을 찾으므로(EXP-115) 어긋나면 합계에서 빠진다.
SELECT 'ENTRY_SELLER_OUTSIDE_JOURNAL' AS check_name, count(*) AS violations
FROM settlement_entry e
JOIN settlement_journal j USING (journal_id)
WHERE e.seller_id IS NOT NULL
  AND j.seller_id IS DISTINCT FROM e.seller_id
  AND NOT EXISTS (SELECT 1 FROM settlement_seller_allocation a
                  WHERE a.journal_id = e.journal_id AND a.seller_id = e.seller_id);

-- 배분의 recorded_at 은 그 분개의 recorded_at 이다(V10 트리거가 채움). 정산서 checkout 갈래가 이 값으로 기간을 자른다.
SELECT 'ALLOCATION_RECORDED_AT_MISMATCH' AS check_name, count(*) AS violations
FROM settlement_seller_allocation a
JOIN settlement_journal j USING (journal_id)
WHERE a.recorded_at IS DISTINCT FROM j.recorded_at;

-- 판매자 잔액 마감 행 = 마감 커서 아래 항목의 판매자·계정별 합(V10). 다르면 잔액 읽기(환불 분개의 보류 잔액, 지급
-- 예약, 정산서 잔액)가 틀린다. 다시 만드는 절차는 운영 가이드 "판매자 잔액 마감" 절.
SELECT 'BALANCE_CHECKPOINT_DRIFT' AS check_name, count(*) AS violations
FROM (
    SELECT e.seller_id,
           sum(CASE WHEN e.account_code = 'SELLER_PAYABLE'
               THEN CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END ELSE 0 END) AS payable,
           sum(CASE WHEN e.account_code = 'SELLER_RESERVE'
               THEN CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END ELSE 0 END) AS reserve,
           sum(CASE WHEN e.account_code = 'PLATFORM_FEE'
               THEN CASE WHEN e.entry_side = 'CREDIT' THEN e.amount_won ELSE -e.amount_won END ELSE 0 END) AS fee
    FROM settlement_entry e
    CROSS JOIN settlement_balance_checkpoint_cursor c
    WHERE e.seller_id IS NOT NULL AND e.entry_id < c.entry_id
      AND e.account_code IN ('SELLER_PAYABLE', 'SELLER_RESERVE', 'PLATFORM_FEE')
    GROUP BY e.seller_id
) ledger
FULL JOIN settlement_seller_balance_checkpoint b USING (seller_id)
WHERE coalesce(ledger.payable, 0) <> coalesce(b.payable_won, 0)
   OR coalesce(ledger.reserve, 0) <> coalesce(b.reserve_won, 0)
   OR coalesce(ledger.fee, 0) <> coalesce(b.fee_won, 0);

-- 주문 환불의 결제 환불 완료와 정산 분개 일치. payment_refund_operation.refund_operation_id 가 아니라
-- order_refund_request.refund_id 가 settlement_journal.source_refund_id 다(ADR-0134).
SELECT 'ORDER_REFUND_PAYMENT_JOURNAL_MISMATCH' AS check_name, count(*) AS violations
FROM order_refund_request r
JOIN payment_refund_operation p ON p.refund_operation_id = r.payment_refund_operation_id
LEFT JOIN settlement_journal j ON j.source_refund_id = r.refund_id
WHERE r.payment_refund_status = 'COMPLETED'
  AND (j.journal_id IS NULL
       OR j.gross_amount_won <> r.amount_won
       OR j.seller_id <> r.seller_id);

-- 한 capture 의 환불 합계(우리 환불 작업 FAILED 제외 + provider 발 환불·역전·분쟁 차감 - 재입금)는 capture 원화와 PayPal 센트를
-- 넘지 못한다. 합계 정의는 PaymentRefundRepository.refundedTotalsForAttempt 와 V40 의 payment_attempt_refunded 와 같다.
SELECT 'PAYMENT_REFUND_EXCEEDS_CAPTURE' AS check_name, count(*) AS violations
FROM payment_attempt a
JOIN (
    SELECT attempt_id, sum(amount_won) AS refunded_won, sum(provider_amount_minor) AS refunded_minor
    FROM (
        SELECT o.attempt_id, o.amount_won, o.provider_amount_minor
        FROM payment_refund_operation o
        WHERE o.refund_state <> 'FAILED'
        UNION ALL
        SELECT d.attempt_id,
               CASE WHEN d.kind = 'CREDIT_BACK' THEN -d.amount_won ELSE d.amount_won END,
               CASE WHEN d.kind = 'CREDIT_BACK' THEN -d.provider_amount_minor ELSE d.provider_amount_minor END
        FROM payment_provider_adjustment d
        WHERE d.attempt_id IS NOT NULL AND d.kind IN ('REFUND', 'REVERSAL', 'DISPUTE', 'CREDIT_BACK')
          AND d.status IN ('POSTING', 'POSTED')
    ) parts
    GROUP BY attempt_id
) r ON r.attempt_id = a.attempt_id
WHERE a.total_won IS NOT NULL
  AND (r.refunded_won > a.total_won
       OR (a.provider_amount_minor IS NOT NULL AND r.refunded_minor > a.provider_amount_minor));

-- 주문 항목별 환불 수량(FAILED 제외)은 주문 수량을 넘지 못한다. 환불·반품 경쟁이 같은 수량을 두 번 가져가면 여기서 보인다.
SELECT 'ORDER_ITEM_REFUND_QUANTITY_EXCEEDS' AS check_name, count(*) AS violations
FROM (
    SELECT i.order_item_id
    FROM order_item i
    JOIN order_refund_request_item ri ON ri.order_item_id = i.order_item_id
    JOIN order_refund_request r ON r.refund_id = ri.refund_id AND r.payment_refund_status <> 'FAILED'
    GROUP BY i.order_item_id, i.quantity
    HAVING sum(ri.quantity) > i.quantity
) exceeded;

-- 주문 환불 금액 합은 줄 합계(수량 x 단가 - 쿠폰 할인)를 넘지 못하고, 모든 수량이 환불된 주문은 정확히 같아야 한다.
-- 쿠폰 할인을 단위로 안분하는 반올림 잔차(OrderItem.refundAmountWon)가 남으면 여기서 보인다.
SELECT 'ORDER_REFUND_AMOUNT_RESIDUE' AS check_name, count(*) AS violations
FROM (
    SELECT i.order_id,
           sum(i.quantity * i.unit_price_won - i.coupon_discount_won) AS line_total_won,
           sum(i.quantity - coalesce(q.refunded_quantity, 0)) AS remaining_quantity
    FROM order_item i
    LEFT JOIN (
        SELECT ri.order_item_id, sum(ri.quantity) AS refunded_quantity
        FROM order_refund_request_item ri
        JOIN order_refund_request r ON r.refund_id = ri.refund_id AND r.payment_refund_status <> 'FAILED'
        GROUP BY ri.order_item_id
    ) q ON q.order_item_id = i.order_item_id
    GROUP BY i.order_id
) lines
JOIN (
    SELECT order_id, sum(amount_won) AS refunded_won
    FROM order_refund_request
    WHERE payment_refund_status <> 'FAILED'
    GROUP BY order_id
) refunded ON refunded.order_id = lines.order_id
WHERE refunded.refunded_won > lines.line_total_won
   OR (lines.remaining_quantity = 0 AND refunded.refunded_won <> lines.line_total_won);

-- 주문 환불과 연결된 결제 환불 작업의 금액은 같다. 주문 계층과 결제 계층이 다른 금액을 보면 환불 합이 어긋난다.
SELECT 'ORDER_REFUND_PAYMENT_AMOUNT_MISMATCH' AS check_name, count(*) AS violations
FROM order_refund_request r
JOIN payment_refund_operation p ON p.refund_operation_id = r.payment_refund_operation_id
WHERE r.payment_refund_status <> 'FAILED' AND p.amount_won <> r.amount_won;

-- capture 분개의 총액은 결제 시도의 확정 금액과 같다(주문 단위 분개와 checkout 분개 모두 source_attempt_id 를 가진다).
SELECT 'CAPTURE_JOURNAL_ATTEMPT_AMOUNT_MISMATCH' AS check_name, count(*) AS violations
FROM settlement_journal j
JOIN payment_attempt a ON a.attempt_id = j.source_attempt_id
WHERE j.gross_amount_won <> a.total_won;
