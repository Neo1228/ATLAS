-- 환불 분개 트랜잭션, before: 판매자 락 + 보류 잔액을 이력 전체에서 합산 + 분개 1 + 항목 3.
-- 잔액 문장은 SettlementJournalRepository.sellerBalance(V10 이전)를 그대로 옮겼다(지급 가능·보류·수수료 3계정).
-- 나머지는 lockSellerPayouts·insertRefundEntries와 같은 순서다.
-- pgbench에는 인용된 변수 치환(:'v')이 없다. run.sh가 @SELLER@를 판매자 uuid 리터럴로 바꿔 실행한다.
-- 항목 3개는 고정 분할(보류 1,000 + 지급 가능 1,500)이다. 실제 코드는 읽은 보류 잔액만큼 보류에서 먼저
-- 차감하므로 이 데이터(보류 잔액 5억 원대, 환불 2,500원)에서는 항목이 2개가 된다. before/after가 같은
-- 항목 문장을 쓰므로 잔액 읽기 비교에는 영향이 없고, README에 차이로 적었다.
BEGIN;
SELECT pg_advisory_xact_lock(hashtextextended('settlement-payout:' || @SELLER@, 0));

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
 WHERE seller_id = @SELLER@;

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
