-- 시드 뒤에 만드는 기본 키·인덱스. 정의는 V1__baseline.sql과 같다(적재 중 유지 비용을 피하려고 나중에 만든다).
\set ON_ERROR_STOP on
SET maintenance_work_mem = '512MB';
ALTER TABLE settlement_journal ADD CONSTRAINT settlement_journal_pkey PRIMARY KEY (journal_id);
ALTER TABLE settlement_entry ADD CONSTRAINT settlement_entry_pkey PRIMARY KEY (entry_id);
CREATE UNIQUE INDEX settlement_entry_account_seller_once
    ON settlement_entry USING btree (journal_id, account_code, COALESCE(seller_id, '00000000-0000-0000-0000-000000000000'::uuid));
CREATE INDEX settlement_entry_seller_account_side_idx
    ON settlement_entry USING btree (seller_id, account_code, entry_side);
ANALYZE settlement_journal;
ANALYZE settlement_entry;
