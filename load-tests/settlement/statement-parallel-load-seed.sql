-- EXP-137 원장 시드: 한 판매자에게 :journals개 분개 × 4항목을 EXP-114 비율
-- (capture 75 / checkout 18 / refund 6 / payout 1%)로 넣는다. checkout 분개는 seller_id가 NULL이고
-- 판매자 배분 행이 판매자를 가진다(V7 owner_xor, V10 배분 recorded_at).
-- 기록 시각은 최근 730일 균등(EXP-114·133과 같은 식)이라 30일 창은 이력의 약 4%를 읽는다.
SET session_replication_role = replica;   -- 적재 중 균형·추가 전용 트리거를 끈다(정합성은 따로 검사)

CREATE TEMP TABLE seeded_journal AS
SELECT md5(:'tag' || '-j-' || g)::uuid AS journal_id, g FROM generate_series(1, :journals) g;

INSERT INTO settlement_journal
    (journal_id, source_order_id, source_attempt_id, seller_id, checkout_id,
     source_refund_id, source_payout_id, gross_amount_won, fee_amount_won, reserve_amount_won, recorded_at)
SELECT s.journal_id,
       CASE WHEN s.g % 100 < 75 OR (s.g % 100 >= 93 AND s.g % 100 < 99)
            THEN md5(:'tag' || '-o-' || s.g)::uuid END,
       CASE WHEN s.g % 100 < 93 THEN md5(:'tag' || '-a-' || s.g)::uuid END,
       CASE WHEN s.g % 100 >= 75 AND s.g % 100 < 93 THEN NULL ELSE :'seller'::uuid END,
       CASE WHEN s.g % 100 >= 75 AND s.g % 100 < 93 THEN md5(:'tag' || '-c-' || s.g)::uuid END,
       CASE WHEN s.g % 100 >= 93 AND s.g % 100 < 99 THEN md5(:'tag' || '-r-' || s.g)::uuid END,
       CASE WHEN s.g % 100 >= 99 THEN md5(:'tag' || '-p-' || s.g)::uuid END,
       s.gross,
       s.gross * 3 / 100,
       s.gross * 5 / 100,
       now() - ((s.g::bigint * 7919) % 730) * interval '1 day' - ((s.g * 13) % 1440) * interval '1 minute'
  FROM (SELECT journal_id, g, 10000 + (g::bigint * 7919) % 190000 AS gross FROM seeded_journal) s;

INSERT INTO settlement_entry
    (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
SELECT j.journal_id, :'seller'::uuid, v.account_code, v.entry_side, v.amount_won, j.recorded_at
  FROM settlement_journal j
  JOIN seeded_journal s USING (journal_id)
  CROSS JOIN LATERAL (VALUES
        ('PSP_CLEARING',   'DEBIT',  j.gross_amount_won),
        ('SELLER_PAYABLE', 'CREDIT', j.gross_amount_won - j.fee_amount_won - j.reserve_amount_won),
        ('PLATFORM_FEE',   'CREDIT', j.fee_amount_won),
        ('SELLER_RESERVE', 'CREDIT', j.reserve_amount_won)
  ) AS v(account_code, entry_side, amount_won);

INSERT INTO settlement_seller_allocation
    (journal_id, order_id, seller_id, amount_won, allocation_ordinal, recorded_at)
SELECT j.journal_id, md5(:'tag' || '-ao-' || j.journal_id::text)::uuid, :'seller'::uuid,
       j.gross_amount_won, 0, j.recorded_at
  FROM settlement_journal j
  JOIN seeded_journal s USING (journal_id)
 WHERE j.checkout_id IS NOT NULL;

RESET session_replication_role;

-- 배경 판매자: 한 판매자가 원장 대부분을 차지하면 계획기가 판매자 조건 선택도를 실제와 다르게 잡는다.
-- snapshot 통계와 같은 모양(여러 판매자, 각자 작은 이력)을 넣어 대상 판매자 조건의 추정을 실제에 가깝게 만든다.
-- :bg_sellers가 0이면 건너뛴다.
CREATE TEMP TABLE seeded_bg AS
SELECT md5(:'tag' || '-bgs-' || s)::uuid AS seller, s, g
  FROM generate_series(1, :bg_sellers) s, generate_series(1, :bg_journals) g
 WHERE :bg_sellers > 0;

SET session_replication_role = replica;

INSERT INTO settlement_journal
    (journal_id, source_order_id, source_attempt_id, seller_id, checkout_id,
     source_refund_id, source_payout_id, gross_amount_won, fee_amount_won, reserve_amount_won, recorded_at)
SELECT md5(:'tag' || '-bgj-' || b.s || '-' || b.g)::uuid,
       CASE WHEN b.g % 100 < 75 OR (b.g % 100 >= 93 AND b.g % 100 < 99)
            THEN md5(:'tag' || '-bgo-' || b.s || '-' || b.g)::uuid END,
       CASE WHEN b.g % 100 < 93 THEN md5(:'tag' || '-bga-' || b.s || '-' || b.g)::uuid END,
       CASE WHEN b.g % 100 >= 75 AND b.g % 100 < 93 THEN NULL ELSE b.seller END,
       CASE WHEN b.g % 100 >= 75 AND b.g % 100 < 93 THEN md5(:'tag' || '-bgc-' || b.s || '-' || b.g)::uuid END,
       CASE WHEN b.g % 100 >= 93 AND b.g % 100 < 99 THEN md5(:'tag' || '-bgr-' || b.s || '-' || b.g)::uuid END,
       CASE WHEN b.g % 100 >= 99 THEN md5(:'tag' || '-bgp-' || b.s || '-' || b.g)::uuid END,
       b.gross, b.gross * 3 / 100, b.gross * 5 / 100,
       now() - ((b.g * 7919 + b.s * 104729) % 730) * interval '1 day' - ((b.g * 13) % 1440) * interval '1 minute'
  FROM (SELECT seller, s, g, 10000 + ((g * 7919 + s * 104729) % 190000) AS gross FROM seeded_bg) b;

INSERT INTO settlement_entry
    (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
SELECT j.journal_id, b.seller, v.account_code, v.entry_side, v.amount_won, j.recorded_at
  FROM settlement_journal j
  JOIN (SELECT md5(:'tag' || '-bgj-' || s || '-' || g)::uuid AS journal_id,
               md5(:'tag' || '-bgs-' || s)::uuid AS seller FROM seeded_bg) b USING (journal_id)
  CROSS JOIN LATERAL (VALUES
        ('PSP_CLEARING',   'DEBIT',  j.gross_amount_won),
        ('SELLER_PAYABLE', 'CREDIT', j.gross_amount_won - j.fee_amount_won - j.reserve_amount_won),
        ('PLATFORM_FEE',   'CREDIT', j.fee_amount_won),
        ('SELLER_RESERVE', 'CREDIT', j.reserve_amount_won)
  ) AS v(account_code, entry_side, amount_won);

INSERT INTO settlement_seller_allocation
    (journal_id, order_id, seller_id, amount_won, allocation_ordinal, recorded_at)
SELECT j.journal_id, md5(:'tag' || '-bgao-' || j.journal_id::text)::uuid, b.seller,
       j.gross_amount_won, 0, j.recorded_at
  FROM settlement_journal j
  JOIN (SELECT md5(:'tag' || '-bgj-' || s || '-' || g)::uuid AS journal_id,
               md5(:'tag' || '-bgs-' || s)::uuid AS seller FROM seeded_bg) b USING (journal_id)
 WHERE j.checkout_id IS NOT NULL;

RESET session_replication_role;
