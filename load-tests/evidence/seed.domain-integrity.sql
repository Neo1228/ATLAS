BEGIN;
-- 시나리오 1: 판매자 지급 가능 잔액이 -500원인 상태
INSERT INTO settlement_journal(journal_id, source_order_id, source_attempt_id, seller_id, currency, gross_amount_won, recorded_at)
VALUES ('33333333-3333-7333-8333-333333333331', '22222222-2222-7222-8222-222222222222',
        '44444444-4444-7444-8444-444444444441', '11111111-1111-7111-8111-111111111111',
        'KRW', 1000, now() - interval '5 minutes');
INSERT INTO settlement_entry(journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
VALUES ('33333333-3333-7333-8333-333333333331', '11111111-1111-7111-8111-111111111111', 'PSP_CLEARING', 'DEBIT', 1000, now() - interval '5 minutes'),
       ('33333333-3333-7333-8333-333333333331', '11111111-1111-7111-8111-111111111111', 'SELLER_PAYABLE', 'CREDIT', 1000, now() - interval '5 minutes');
INSERT INTO settlement_journal(journal_id, source_order_id, source_refund_id, seller_id, currency, gross_amount_won, recorded_at)
VALUES ('33333333-3333-7333-8333-333333333332', '22222222-2222-7222-8222-222222222222',
        '55555555-5555-7555-8555-555555555551', '11111111-1111-7111-8111-111111111111',
        'KRW', 1500, now() - interval '4 minutes');
INSERT INTO settlement_entry(journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
VALUES ('33333333-3333-7333-8333-333333333332', '11111111-1111-7111-8111-111111111111', 'PSP_CLEARING', 'CREDIT', 1500, now() - interval '4 minutes'),
       ('33333333-3333-7333-8333-333333333332', '11111111-1111-7111-8111-111111111111', 'SELLER_PAYABLE', 'DEBIT', 1500, now() - interval '4 minutes');
INSERT INTO settlement_refund_reservation(refund_id, order_id, seller_id, amount_won, status, created_at, updated_at)
VALUES ('55555555-5555-7555-8555-555555555551', '22222222-2222-7222-8222-222222222222',
        '11111111-1111-7111-8111-111111111111', 1500, 'POSTED', now() - interval '4 minutes', now() - interval '4 minutes');
-- 시나리오 2: 대차는 맞지만 clearing이 capture 금액과 다른 분개(의미 불변식 위반)
INSERT INTO settlement_journal(journal_id, source_order_id, source_attempt_id, currency, gross_amount_won, fee_amount_won, reserve_amount_won, recorded_at)
VALUES ('33333333-3333-7333-8333-333333333333', '22222222-2222-7222-8222-222222222223',
        '44444444-4444-7444-8444-444444444443', 'KRW', 2, 0, 0, now() - interval '3 minutes');
INSERT INTO settlement_entry(journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
VALUES ('33333333-3333-7333-8333-333333333333', NULL, 'PSP_CLEARING', 'DEBIT', 1, now() - interval '3 minutes'),
       ('33333333-3333-7333-8333-333333333333', NULL, 'PLATFORM_FEE', 'CREDIT', 1, now() - interval '3 minutes');
COMMIT;
