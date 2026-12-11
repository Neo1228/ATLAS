-- EXP-189 비교 하네스 시드: 판매자 1,000명(상위 10명이 항목 50%), 분개 :journals건 x 항목 4건(capture 형).
-- 판매자 id 는 md5('seller-' || n)::uuid. 분개 g 의 판매자: 짝수 g 는 상위 10명, 홀수 g 는 나머지 990명(균등).
-- V7 균형·추가 전용 트리거와 V41 outbox 트리거는 적재 중 끈다(session_replication_role = replica).
\set ON_ERROR_STOP on
SET session_replication_role = replica;

INSERT INTO settlement_journal
    (journal_id, source_order_id, source_attempt_id, seller_id, gross_amount_won, fee_amount_won,
     reserve_amount_won, recorded_at)
SELECT md5('seed-j-' || g)::uuid, md5('seed-o-' || g)::uuid, md5('seed-a-' || g)::uuid,
       md5('seller-' || CASE WHEN g % 2 = 0 THEN 1 + (g / 2) % 10 ELSE 11 + (g / 2) % 990 END)::uuid,
       gross, gross * 3 / 100, gross * 5 / 100,
       now() - ((g::bigint * 7919) % 730) * interval '1 day' - ((g * 13) % 1440) * interval '1 minute'
  FROM (SELECT g, 10000 + (g::bigint * 7919) % 190000 AS gross FROM generate_series(1, :journals) g) s;

-- entry_id 는 30일 전 시각의 UUIDv7 이다(시드가 실시간 coverage audit·마감 커서 구간 밖에 있게 한다).
INSERT INTO settlement_entry (entry_id, journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
SELECT uuidv7(interval '-30 days'), j.journal_id, j.seller_id, v.account_code, v.entry_side, v.amount_won, j.recorded_at
  FROM settlement_journal j
  CROSS JOIN LATERAL (VALUES
        ('PSP_CLEARING',   'DEBIT',  j.gross_amount_won),
        ('SELLER_PAYABLE', 'CREDIT', j.gross_amount_won - j.fee_amount_won - j.reserve_amount_won),
        ('PLATFORM_FEE',   'CREDIT', j.fee_amount_won),
        ('SELLER_RESERVE', 'CREDIT', j.reserve_amount_won)
  ) AS v(account_code, entry_side, amount_won)
 ORDER BY j.recorded_at;

RESET session_replication_role;
