-- 대상 판매자 392,000 항목(98,000 capture 분개 x 4계정) + 배경 원장. 결정적이다:
-- 같은 변수로 두 번 실행하면 행 수·id·cursor가 같다(recorded_at 기준 고정 앵커, md5로 만든 id,
-- 행 번호로 만든 entry_id). 배경 판매자는 대상 판매자가 표의 일부가 되게 해 계획기 선택도와
-- 힙 산개 모양을 EXP-114 데이터에 가깝게 만든다. 배경 분개는 모두 capture 모양이다(측정 대상이 아님).
--
-- psql 변수: target(판매자 uuid), journals(대상 분개 수), bg_sellers, bg_journals, anchor(timestamptz).
-- entry_id는 uuidv7 자리에 앵커 시각의 48비트 + 행 번호를 넣어 만든다. recorded_at 순서로 증가하므로
-- 마감 커서(entry_id 경계)와 recorded_at 순서가 같다. 환불 쓰기는 실제 기본값(settlement_entry_next_id)을
-- 쓰므로 새 항목 id는 지금 시각이라 모든 시드 id보다 크다(구동기가 끝에 검사한다).
\set ON_ERROR_STOP on
SET client_min_messages = warning;
SET synchronous_commit = off;
SET work_mem = '256MB';
-- 시드는 분개와 항목을 여러 문장으로 나눠 넣는다. V7의 지연 균형 트리거는 분개 INSERT 문장이 끝날 때
-- 항목이 아직 없어 실패하므로 적재 동안만 replica 역할로 끈다. 원장 무결성은 verify.sql의 차대 검사가 본다.
SET session_replication_role = replica;

CREATE TEMP TABLE gen_journal (
    seq integer PRIMARY KEY,
    journal_id uuid NOT NULL,
    seller_id uuid NOT NULL,
    gross bigint NOT NULL,
    fee bigint NOT NULL,
    reserve bigint NOT NULL,
    recorded_at timestamp with time zone NOT NULL
);

INSERT INTO gen_journal (seq, journal_id, seller_id, gross, fee, reserve, recorded_at)
SELECT q.seq, md5('ledger-driver-j-' || q.seq)::uuid, q.seller_id,
       q.gross, q.gross * 3 / 100, q.gross * 5 / 100, q.recorded_at
  FROM (
        SELECT i AS seq,
               :'target'::uuid AS seller_id,
               10000 + (i * 7919) % 190000 AS gross,
               :'anchor'::timestamptz - ((i - 1) % 730) * interval '1 day'
                                     - ((i * 37) % 1440) * interval '1 minute' AS recorded_at
          FROM generate_series(1, :journals) i
        UNION ALL
        SELECT :journals + (s - 1) * :bg_journals + j AS seq,
               ('00000000-0000-0000-0000-' || lpad(s::text, 12, '0'))::uuid,
               10000 + (s * 7919 + j * 104729) % 190000,
               :'anchor'::timestamptz - ((s * 13 + j * 37) % 730) * interval '1 day'
                                     - ((j * 11 + s) % 1440) * interval '1 minute'
          FROM generate_series(1, :bg_sellers) s, generate_series(1, :bg_journals) j
       ) q;

INSERT INTO settlement_journal
    (journal_id, source_order_id, source_attempt_id, source_refund_id, seller_id, checkout_id,
     source_payout_id, currency, gross_amount_won, fee_amount_won, reserve_amount_won,
     fee_rate_bps, reserve_rate_bps, recorded_at)
SELECT journal_id, md5('ledger-driver-o-' || seq)::uuid, md5('ledger-driver-a-' || seq)::uuid,
       NULL, seller_id, NULL, NULL, 'KRW', gross, fee, reserve, 300, 500, recorded_at
  FROM gen_journal
 ORDER BY recorded_at, journal_id;

INSERT INTO settlement_entry (entry_id, journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
SELECT ('01a229c0-5400-7000-8000-'
        || lpad(to_hex(row_number() OVER (ORDER BY g.recorded_at, g.journal_id, a.ord)), 12, '0'))::uuid,
       g.journal_id, g.seller_id, a.account_code, a.entry_side, a.amount_won, g.recorded_at
  FROM gen_journal g
  CROSS JOIN LATERAL (VALUES
        (1, 'PSP_CLEARING',   'DEBIT',  g.gross),
        (2, 'SELLER_PAYABLE', 'CREDIT', g.gross - g.fee - g.reserve),
        (3, 'PLATFORM_FEE',   'CREDIT', g.fee),
        (4, 'SELLER_RESERVE', 'CREDIT', g.reserve)
  ) AS a(ord, account_code, entry_side, amount_won);

-- 마감 커서: 표의 마지막 1,200개 항목을 꼬리로 남긴다. 나머지(전 이력)는 마감 행이 접는다.
INSERT INTO driver_state (seller_id, cursor, tail_rows, target_entries, total_entries)
SELECT :'target'::uuid, e.entry_id,
       (SELECT count(*) FROM settlement_entry WHERE entry_id >= e.entry_id),
       (SELECT count(*) FROM settlement_entry WHERE seller_id = :'target'::uuid),
       (SELECT count(*) FROM settlement_entry)
  FROM (SELECT entry_id FROM settlement_entry ORDER BY entry_id DESC OFFSET 1199 LIMIT 1) e;

-- 마감 행 = 커서 아래 대상 판매자 항목의 계정별 합. V10 worker가 하는 일과 같은 계산이다.
CREATE FUNCTION driver_fold_checkpoint(p_seller uuid) RETURNS void
    LANGUAGE plpgsql
    AS $$
DECLARE
    c uuid;
BEGIN
    SELECT cursor INTO c FROM driver_state WHERE seller_id = p_seller;
    INSERT INTO settlement_seller_balance_checkpoint AS b (seller_id, payable_won, reserve_won, fee_won)
    SELECT p_seller,
           COALESCE(SUM(CASE WHEN account_code = 'SELLER_PAYABLE'
                             THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END
                             ELSE 0 END), 0),
           COALESCE(SUM(CASE WHEN account_code = 'SELLER_RESERVE'
                             THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END
                             ELSE 0 END), 0),
           COALESCE(SUM(CASE WHEN account_code = 'PLATFORM_FEE'
                             THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END
                             ELSE 0 END), 0)
      FROM settlement_entry
     WHERE seller_id = p_seller AND entry_id < c
    ON CONFLICT (seller_id) DO UPDATE
       SET payable_won = excluded.payable_won,
           reserve_won = excluded.reserve_won,
           fee_won = excluded.fee_won;

    INSERT INTO settlement_balance_checkpoint_cursor AS c2 (singleton, entry_id, folded_at)
    VALUES (true, c, now())
    ON CONFLICT (singleton) DO UPDATE SET entry_id = excluded.entry_id, folded_at = excluded.folded_at;
END;
$$;

SELECT driver_fold_checkpoint(:'target'::uuid);
RESET session_replication_role;

