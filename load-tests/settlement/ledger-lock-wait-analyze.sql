\echo '== 0. calibration: single-session cost of the balance statement (ms)'
SELECT arm, count(*) AS n,
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY balance_ms)::numeric, 2) AS p50,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY balance_ms)::numeric, 2) AS p95
  FROM probe_result WHERE role = 'calib' GROUP BY arm ORDER BY arm;

\echo '== 1. writers per cell (ms; ts >= cell start + ramp)'
SELECT c.arm, c.reader_kind, count(*) AS n,
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY r.lock_wait_ms)::numeric, 2) AS lock_p50,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY r.lock_wait_ms)::numeric, 2) AS lock_p95,
       round(percentile_cont(0.99) WITHIN GROUP (ORDER BY r.lock_wait_ms)::numeric, 2) AS lock_p99,
       round(max(r.lock_wait_ms)::numeric, 2) AS lock_max,
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY r.balance_ms)::numeric, 2) AS bal_p50,
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY r.hold_ms)::numeric, 2) AS hold_p50,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY r.total_ms)::numeric, 2) AS total_p95,
       round(percentile_cont(0.99) WITHIN GROUP (ORDER BY r.total_ms)::numeric, 2) AS total_p99,
       round((count(*) / NULLIF(max(c.wall_seconds), 0))::numeric, 1) AS tps,
       round(max(c.wall_seconds)::numeric, 2) AS wall_s
  FROM probe_result r JOIN probe_cell c ON c.cell = r.cell
 WHERE r.role = 'writer' AND r.ts >= c.start_at + make_interval(secs => c.ramp_seconds)
 GROUP BY 1, 2 ORDER BY 1, 2;

\echo '== 1b. within-cell balance_ms trend (thirds; tail growth inside a cell)'
SELECT c.arm, c.reader_kind, g.third,
       count(*) AS n,
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY r.balance_ms)::numeric, 2) AS bal_p50
  FROM probe_result r JOIN probe_cell c ON c.cell = r.cell
  CROSS JOIN LATERAL (
       SELECT least(width_bucket(extract(epoch FROM (r.ts - c.start_at))::double precision,
                           0, c.wall_seconds, 3), 3) AS third) g
 WHERE r.role = 'writer' AND r.ts >= c.start_at + make_interval(secs => c.ramp_seconds)
 GROUP BY 1, 2, 3 ORDER BY 1, 2, 3;

\echo '== 1c. calibration ratio (G2; want >= 5)'
SELECT round((max(balance_ms) FILTER (WHERE arm = 'before')
            / NULLIF(max(balance_ms) FILTER (WHERE arm = 'after'), 0))::numeric, 2) AS calib_ratio
  FROM (SELECT arm, percentile_cont(0.5) WITHIN GROUP (ORDER BY balance_ms) AS balance_ms
          FROM probe_result WHERE role = 'calib' GROUP BY arm) x;

\echo '== 1d. write-path drift across arms (G0; expect ~1.00)'
WITH s AS (
    SELECT c.arm,
           percentile_cont(0.5) WITHIN GROUP (ORDER BY r.prewrite_ms) AS pw,
           percentile_cont(0.5) WITHIN GROUP (ORDER BY r.write_ms) AS w,
           percentile_cont(0.5) WITHIN GROUP (ORDER BY r.commit_ms) AS cm
      FROM probe_result r JOIN probe_cell c ON c.cell = r.cell
     WHERE r.role = 'writer' AND r.ts >= c.start_at + make_interval(secs => c.ramp_seconds)
     GROUP BY 1
)
SELECT round((max(pw) FILTER (WHERE arm = 'after') / NULLIF(max(pw) FILTER (WHERE arm = 'before'), 0))::numeric, 3) AS prewrite_ratio,
       round((max(w)  FILTER (WHERE arm = 'after') / NULLIF(max(w)  FILTER (WHERE arm = 'before'), 0))::numeric, 3) AS write_ratio,
       round((max(cm) FILTER (WHERE arm = 'after') / NULLIF(max(cm) FILTER (WHERE arm = 'before'), 0))::numeric, 3) AS commit_ratio
  FROM s;

\echo '== 2. derived ratios (null = missing cell)'
WITH s AS (
    SELECT c.arm, c.reader_kind, count(*) AS n,
           percentile_cont(0.5) WITHIN GROUP (ORDER BY r.lock_wait_ms) AS lw50,
           percentile_cont(0.95) WITHIN GROUP (ORDER BY r.total_ms) AS t95,
           percentile_cont(0.5) WITHIN GROUP (ORDER BY r.balance_ms) AS b50,
           percentile_cont(0.5) WITHIN GROUP (ORDER BY r.hold_ms) AS h50
      FROM probe_result r JOIN probe_cell c ON c.cell = r.cell
     WHERE r.role = 'writer' AND r.ts >= c.start_at + make_interval(secs => c.ramp_seconds)
     GROUP BY 1, 2
)
SELECT round((max(b50) FILTER (WHERE arm = 'before' AND reader_kind = 'none')
            / NULLIF(max(h50) FILTER (WHERE arm = 'before' AND reader_kind = 'none'), 0))::numeric, 3)
           AS before_agg_share_of_hold,
       round((max(lw50) FILTER (WHERE arm = 'after' AND reader_kind = 'none')
            / NULLIF(max(lw50) FILTER (WHERE arm = 'before' AND reader_kind = 'none'), 0))::numeric, 3)
           AS wait_ratio_after_over_before,
       round((max(t95) FILTER (WHERE arm = 'before' AND reader_kind = 'balance')
            / NULLIF(max(t95) FILTER (WHERE arm = 'before' AND reader_kind = 'none'), 0))::numeric, 3)
           AS before_read_delay_balance,
       round((max(t95) FILTER (WHERE arm = 'after' AND reader_kind = 'balance')
            / NULLIF(max(t95) FILTER (WHERE arm = 'after' AND reader_kind = 'none'), 0))::numeric, 3)
           AS after_read_delay_balance,
       round((max(t95) FILTER (WHERE arm = 'before' AND reader_kind = 'statement')
            / NULLIF(max(t95) FILTER (WHERE arm = 'before' AND reader_kind = 'none'), 0))::numeric, 3)
           AS before_read_delay_statement,
       round((max(t95) FILTER (WHERE arm = 'after' AND reader_kind = 'statement')
            / NULLIF(max(t95) FILTER (WHERE arm = 'after' AND reader_kind = 'none'), 0))::numeric, 3)
           AS after_read_delay_statement
  FROM s;

\echo '== 3. readers (latency ms, per arm/kind)'
SELECT c.arm, c.reader_kind, count(*) AS n,
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY r.balance_ms)::numeric, 2) AS p50,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY r.balance_ms)::numeric, 2) AS p95,
       round(max(r.balance_ms)::numeric, 2) AS max_ms
  FROM probe_result r JOIN probe_cell c ON c.cell = r.cell
 WHERE r.role LIKE 'reader:%'
   AND r.ts >= c.start_at + make_interval(secs => c.ramp_seconds)
 GROUP BY 1, 2 ORDER BY 1, 2;

\echo '== 4. ungranted-lock samples (pg_locks.waitstart + pg_stat_activity) and who held them'
SELECT cell, locktype, wait_event, count(*) AS samples, count(DISTINCT waiter_pid) AS waiters,
       round(max(wait_ms)::numeric, 2) AS max_wait_ms,
       count(*) FILTER (WHERE blocker_roles LIKE '%reader%') AS blocked_by_reader,
       count(*) FILTER (WHERE blocker_roles LIKE '%writer%') AS blocked_by_writer,
       count(*) FILTER (WHERE blocker_roles IS NULL) AS blocker_unknown
  FROM wait_samples GROUP BY 1, 2, 3 ORDER BY 1, 2, 3;

\echo '== 4b. advisory key actually waited on vs the seller key (last row, samples=-1)'
SELECT classid, objid, count(*) AS samples FROM wait_samples
 WHERE locktype = 'advisory' GROUP BY 1, 2
UNION ALL
SELECT (h >> 32) & 4294967295, h & 4294967295, -1
  FROM (SELECT hashtextextended('settlement-payout:' || :'seller', 0) AS h) x;

\echo '== 5. total wall time per cell (s)'
SELECT cell, arm, reader_kind, round(wall_seconds::numeric, 2) AS wall_s FROM probe_cell ORDER BY start_at;

\echo '== 6. ledger / checkpoint state'
SELECT (SELECT count(*) FROM settlement_entry WHERE seller_id = :'seller'::uuid) AS seller_entries,
       (SELECT count(*) FROM settlement_entry) AS all_entries,
       (SELECT entry_id FROM settlement_balance_checkpoint_cursor) AS cursor,
       (SELECT entry_id FROM settlement_entry ORDER BY entry_id DESC LIMIT 1) AS max_entry_id;
