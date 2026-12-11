-- capture 분개 1건(분개 1 + 항목 4)을 SettlementJournalRepository 의 문장 순서와 같게 넣는다.
-- 판매자: 50% 는 상위 10명, 50% 는 나머지 990명. pgbench 는 :'var' 인용이 없어 \gset 값에 따옴표를 직접 붙인다.
\set r random(1, 100)
\if :r <= 50
\set s random(1, 10)
\else
\set s random(11, 1000)
\endif
\set gross random(10000, 200000)
\set fee (:gross * 3 / 100)
\set reserve (:gross * 5 / 100)
\set payable (:gross - :fee - :reserve)
BEGIN;
INSERT INTO settlement_journal (source_order_id, source_attempt_id, seller_id, gross_amount_won,
    fee_amount_won, reserve_amount_won, recorded_at)
VALUES (gen_random_uuid(), gen_random_uuid(), md5('seller-' || :s)::uuid, :gross, :fee, :reserve, now())
RETURNING '''' || journal_id::text || '''' AS jq \gset
INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
VALUES (:jq, md5('seller-' || :s)::uuid, 'PSP_CLEARING', 'DEBIT', :gross, now());
INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
VALUES (:jq, md5('seller-' || :s)::uuid, 'SELLER_PAYABLE', 'CREDIT', :payable, now());
INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
VALUES (:jq, md5('seller-' || :s)::uuid, 'PLATFORM_FEE', 'CREDIT', :fee, now());
INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
VALUES (:jq, md5('seller-' || :s)::uuid, 'SELLER_RESERVE', 'CREDIT', :reserve, now());
COMMIT;
