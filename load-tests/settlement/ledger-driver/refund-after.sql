-- 환불 분개 트랜잭션, after: 판매자 락 + 잔액을 마감 행 + 커서 이후 꼬리에서 읽고 + 분개 1 + 항목 3.
-- 잔액 문장은 SettlementJournalRepository.sellerBalance(V10)의 두 문장(마감 행·커서, 꼬리 합)을 한 문장으로
-- 합친 것이다(왕복 1회 차이). 커서는 바인드 변수가 아니라 리터럴로 넣는다(일반 계획이 커서 선택도를 모르고
-- 이력 전체를 읽지 않게 하는 V10 규칙).
-- pgbench에는 인용된 변수 치환(:'v')이 없다. run.sh가 @SELLER@·@CURSOR@를 uuid 리터럴로 바꿔 실행한다.
-- 항목 3개는 before와 같은 고정 분할이다(아래 before 주석 참고).
BEGIN;
SELECT pg_advisory_xact_lock(hashtextextended('settlement-payout:' || @SELLER@, 0));

WITH tail AS (
    SELECT COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
                             THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END
                             ELSE 0 END), 0) AS payable_won,
           COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
                             THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END
                             ELSE 0 END), 0) AS reserve_won,
           COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'
                             THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END
                             ELSE 0 END), 0) AS fee_won
      FROM settlement_entry
     WHERE seller_id = @SELLER@ AND entry_id >= @CURSOR@::uuid
)
SELECT COALESCE(b.payable_won, 0) + t.payable_won AS payable_won,
       COALESCE(b.reserve_won, 0) + t.reserve_won AS reserve_won,
       COALESCE(b.fee_won, 0) + t.fee_won AS fee_won
  FROM tail t
  LEFT JOIN settlement_balance_checkpoint_cursor c ON true
  LEFT JOIN settlement_seller_balance_checkpoint b ON b.seller_id = @SELLER@;

WITH j AS (
    INSERT INTO settlement_journal
        (source_order_id, source_attempt_id, source_refund_id, seller_id, checkout_id,
         source_payout_id, currency, gross_amount_won, recorded_at)
    VALUES (uuidv7(), NULL, uuidv7(), @SELLER@, NULL, NULL, 'KRW', 2500, clock_timestamp())
    RETURNING journal_id
)
INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
SELECT j.journal_id, @SELLER@, v.account_code, v.entry_side, v.amount_won, clock_timestamp()
  FROM j
  CROSS JOIN (VALUES ('PSP_CLEARING', 'CREDIT', 2500::bigint),
                     ('SELLER_RESERVE', 'DEBIT', 1000::bigint),
                     ('SELLER_PAYABLE', 'DEBIT', 1500::bigint)
             ) AS v(account_code, entry_side, amount_won);
COMMIT;
