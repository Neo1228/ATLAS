-- 원장 시드. scale=392k는 EXP-144 첫 측정(판매자 항목 392,000건 + 배경 4,000,000건),
-- scale=9.7m은 EXP-114 데이터 규모(목표 판매자 4명 + Zipf 배경, 항목 약 970만 건)를 만든다.
-- 결정적이다: 난수를 쓰지 않고, 기록 시각은 고정 앵커에서 흩어지며, 분개 id는 md5(seq),
-- 항목 id는 앵커 시각 48비트 + 행 번호다. 같은 변수로 두 번 시드하면 행 수·id·커서가 같다.
--
-- 대상 판매자(9.7m): EXP-114와 같은 분개 수(980/9,800/98,000/980,000)를 4계정 capture로 넣어
-- 항목 3,920/39,200/392,000/3,920,000이 된다. 배경은 Zipf s=1.1(EXP-114 생성기와 같은 식)이고
-- 모두 capture 모양이다. 그래서 분개 수(2.4M)는 EXP-114(2.1M)보다 많지만 항목 수는 970만으로 맞춘다
-- (EXP-114는 checkout·refund·payout 분개가 4개가 아닌 항목을 만들어 평균 4.6개다. README 참고).
--
-- psql 변수: scale(392k|9.7m), anchor, tail_rows, target·journals(392k), bg_sellers,
--             bg_journals(392k), bg_journals_total(9.7m).
\set ON_ERROR_STOP on
SET client_min_messages = warning;
SET synchronous_commit = off;
SET work_mem = '256MB';
-- 시드는 분개와 항목을 여러 문장으로 나눠 넣는다. V7 지연 균형 트리거는 분개 INSERT 문장이 끝날 때
-- 항목이 아직 없어 실패하므로 적재 동안만 replica 역할로 끈다. 원장 무결성은 verify.sql의 차대 검사가 본다.
SET session_replication_role = replica;

\if :{?nine}
\else
  \set nine 0
\endif

CREATE TEMP TABLE gen_raw (
    seller_id uuid NOT NULL,
    k integer NOT NULL,
    recorded_at timestamp with time zone NOT NULL,
    gross bigint NOT NULL
);

\if :nine
-- 대상 판매자 4명: 980 / 9,800 / 98,000 / 980,000 분개(항목 3,920 / 39,200 / 392,000 / 3,920,000).
INSERT INTO gen_raw (seller_id, k, recorded_at, gross)
SELECT t.seller, i,
       :'anchor'::timestamptz - ((t.off + i - 1) % 730) * interval '1 day'
                             - (((t.off + i) * 37) % 1440) * interval '1 minute',
       10000 + ((t.off + i)::bigint * 7919) % 190000
  FROM (VALUES
        ('00000000-0000-0000-0000-000000001000'::uuid, 980, 0),
        ('00000000-0000-0000-0000-000000010000'::uuid, 9800, 980),
        ('00000000-0000-0000-0000-000000100000'::uuid, 98000, 10780),
        ('00000000-0000-0000-0000-000001000000'::uuid, 980000, 108780)
       ) AS t(seller, n, off)
 CROSS JOIN LATERAL generate_series(1, t.n) i;
-- 배경 판매자: Zipf s=1.1, 합계 분개 수를 :bg_journals_total에 맞춘다(반올림 오차 몇 건).
CREATE TEMP TABLE gen_bg AS
WITH z AS (SELECT g, 1.0 / power(g, 1.1) AS w FROM generate_series(1, :bg_sellers) g),
     s AS (SELECT sum(w) AS tw FROM z)
SELECT ('10000000-0000-0000-0000-' || lpad(g::text, 12, '0'))::uuid AS seller_id,
       greatest(1, round(:bg_journals_total * w / tw))::int AS n, g
  FROM z, s;
INSERT INTO gen_raw (seller_id, k, recorded_at, gross)
SELECT b.seller_id, j,
       :'anchor'::timestamptz - ((b.g * 13 + j * 37) % 730) * interval '1 day'
                             - ((j * 11 + b.g) % 1440) * interval '1 minute',
       10000 + (b.g::bigint * 7919 + j::bigint * 104729) % 190000
  FROM gen_bg b CROSS JOIN LATERAL generate_series(1, b.n) j;
\else
-- 392k: 대상 판매자 한 명(:journals 분개) + 배경 5,000명 × :bg_journals(균등).
INSERT INTO gen_raw (seller_id, k, recorded_at, gross)
SELECT :'target'::uuid, i,
       :'anchor'::timestamptz - ((i - 1) % 730) * interval '1 day'
                             - ((i * 37) % 1440) * interval '1 minute',
       10000 + (i::bigint * 7919) % 190000
  FROM generate_series(1, :journals) i;
INSERT INTO gen_raw (seller_id, k, recorded_at, gross)
SELECT ('10000000-0000-0000-0000-' || lpad(s::text, 12, '0'))::uuid, j,
       :'anchor'::timestamptz - ((s * 13 + j * 37) % 730) * interval '1 day'
                             - ((j * 11 + s) % 1440) * interval '1 minute',
       10000 + (s::bigint * 7919 + j::bigint * 104729) % 190000
  FROM generate_series(1, :bg_sellers) s, generate_series(1, :bg_journals) j;
\endif

CREATE TEMP TABLE gen_journal (
    seq bigint PRIMARY KEY,
    journal_id uuid NOT NULL,
    seller_id uuid NOT NULL,
    gross bigint NOT NULL,
    fee bigint NOT NULL,
    reserve bigint NOT NULL,
    recorded_at timestamp with time zone NOT NULL
);

INSERT INTO gen_journal (seq, journal_id, seller_id, gross, fee, reserve, recorded_at)
SELECT row_number() OVER (ORDER BY g.recorded_at, g.seller_id, g.k),
       md5('ledger-driver-j-' || g.seller_id || '-' || g.k)::uuid,
       g.seller_id, g.gross, g.gross * 3 / 100, g.gross * 5 / 100, g.recorded_at
  FROM gen_raw g;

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

-- 마감 커서: 표의 마지막 :tail_rows개 항목을 꼬리로 남긴다. 나머지(전 이력)는 판매자별 마감 행이 접는다.
INSERT INTO driver_state (seller_id, cursor, tail_rows, target_entries, total_entries)
SELECT s.seller_id, c.entry_id, :tail_rows,
       (SELECT count(*) FROM settlement_entry e WHERE e.seller_id = s.seller_id),
       (SELECT count(*) FROM settlement_entry)
  FROM (SELECT DISTINCT seller_id FROM gen_raw
         WHERE seller_id IN ('00000000-0000-0000-0000-000000001000',
                             '00000000-0000-0000-0000-000000010000',
                             '00000000-0000-0000-0000-000000100000',
                             '00000000-0000-0000-0000-000001000000',
                             :'target'::uuid)) AS s
 CROSS JOIN (SELECT entry_id FROM settlement_entry
              ORDER BY entry_id DESC OFFSET (:tail_rows - 1) LIMIT 1) AS c;

-- 마감 행 = 커서 아래 판매자 항목의 계정별 합. V10 worker가 하는 일과 같은 계산이다.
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

SELECT driver_fold_checkpoint(seller_id) FROM driver_state;
RESET session_replication_role;
