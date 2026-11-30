-- EXP-137 집계: 셀별 쓰기·읽기 분포와 A/B 쌍 비. 시간 값은 셀 측정 창(ts >= start_at AND ts < until_at)만 센다.
\pset footer off
\echo '== 셀별 (writer)'
SELECT c.seller_scale AS scale, c.reader_kind AS kind, c.arm, c.round, g.clean,
       count(r.*) AS n,
       round((count(r.*) / NULLIF(c.wall_seconds, 0))::numeric, 1) AS tps,
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY r.total_ms)::numeric, 2) AS p50,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY r.total_ms)::numeric, 2) AS p95,
       round(percentile_cont(0.99) WITHIN GROUP (ORDER BY r.total_ms)::numeric, 2) AS p99,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY r.lock_wait_ms)::numeric, 2) AS lock_p95
  FROM probe_cell c
  LEFT JOIN probe_gate g USING (cell)
  LEFT JOIN probe_result r ON r.cell = c.cell AND r.role = 'writer'
       AND r.ts >= c.start_at AND r.ts < c.until_at
 WHERE c.reader_kind = 'mix'
 GROUP BY c.seller_scale, c.reader_kind, c.arm, c.round, c.wall_seconds, g.clean
 ORDER BY c.seller_scale, c.round, c.arm;

\echo '== 셀별 (reader:statement 요청 전체)'
SELECT c.seller_scale AS scale, c.reader_kind AS kind, c.arm, c.round, g.clean,
       count(r.*) AS n,
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY r.total_ms)::numeric, 2) AS total_p50,
       round(percentile_cont(0.95) WITHIN GROUP (ORDER BY r.total_ms)::numeric, 2) AS total_p95,
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY r.totals_ms)::numeric, 2) AS totals_p50,
       round(percentile_cont(0.5) WITHIN GROUP (ORDER BY r.rows_ms)::numeric, 2) AS rows_p50
  FROM probe_cell c
  LEFT JOIN probe_gate g USING (cell)
  LEFT JOIN probe_result r ON r.cell = c.cell AND r.role = 'reader:statement'
       AND r.ts >= c.start_at AND r.ts < c.until_at
 GROUP BY c.seller_scale, c.reader_kind, c.arm, c.round, g.clean
 ORDER BY c.seller_scale, c.reader_kind, c.round, c.arm;

\echo '== A/B 쌍 비 (깨끗한 쌍만)'
WITH w AS (
    SELECT c.seller_scale AS scale, c.reader_kind AS kind, c.round, c.arm,
           count(r.*) / NULLIF(c.wall_seconds, 0) AS tps,
           percentile_cont(0.95) WITHIN GROUP (ORDER BY r.total_ms) AS p95,
           percentile_cont(0.95) WITHIN GROUP (ORDER BY r.lock_wait_ms) AS lock95
      FROM probe_cell c
      JOIN probe_gate g ON g.cell = c.cell AND (g.clean OR g.pair_valid)
      LEFT JOIN probe_result r ON r.cell = c.cell AND r.role = 'writer'
           AND r.ts >= c.start_at AND r.ts < c.until_at
     GROUP BY c.seller_scale, c.reader_kind, c.round, c.arm, c.wall_seconds
), rd AS (
    SELECT c.seller_scale AS scale, c.reader_kind AS kind, c.round, c.arm,
           percentile_cont(0.95) WITHIN GROUP (ORDER BY r.total_ms) AS p95
      FROM probe_cell c
      JOIN probe_gate g ON g.cell = c.cell AND (g.clean OR g.pair_valid)
      LEFT JOIN probe_result r ON r.cell = c.cell AND r.role = 'reader:statement'
           AND r.ts >= c.start_at AND r.ts < c.until_at
     GROUP BY c.seller_scale, c.reader_kind, c.round, c.arm
)
SELECT a.scale, a.kind, a.round,
       (ga.clean AND gb.clean) AS clean_pair, (ga.pair_valid AND gb.pair_valid) AS pair_valid,
       round((a.p95 / NULLIF(b.p95, 0))::numeric, 3) AS writer_p95_A_over_B,
       round((b.tps / NULLIF(a.tps, 0))::numeric, 3) AS writer_tps_B_over_A,
       round((a.lock95 / NULLIF(b.lock95, 0))::numeric, 3) AS lock_p95_A_over_B,
       round((ra.p95 / NULLIF(rb.p95, 0))::numeric, 3) AS reader_p95_B_over_A
  FROM w a
  JOIN w b ON b.scale = a.scale AND b.kind = a.kind AND b.round = a.round
          AND a.arm = 'A' AND b.arm = 'B'
  LEFT JOIN rd ra ON ra.scale = a.scale AND ra.kind = a.kind AND ra.round = a.round AND ra.arm = 'A'
  LEFT JOIN rd rb ON rb.scale = a.scale AND rb.kind = a.kind AND rb.round = a.round AND rb.arm = 'B'
  JOIN probe_gate ga ON ga.cell = a.scale || '-' || a.kind || '-A-r' || a.round
  JOIN probe_gate gb ON gb.cell = b.scale || '-' || b.kind || '-B-r' || b.round
 ORDER BY a.scale, a.kind, a.round;

\echo '== 쌍 비 중앙값'
WITH w AS (
    SELECT c.seller_scale AS scale, c.reader_kind AS kind, c.round, c.arm,
           count(r.*) / NULLIF(c.wall_seconds, 0) AS tps,
           percentile_cont(0.95) WITHIN GROUP (ORDER BY r.total_ms) AS p95,
           percentile_cont(0.95) WITHIN GROUP (ORDER BY r.lock_wait_ms) AS lock95
      FROM probe_cell c
      JOIN probe_gate g ON g.cell = c.cell AND (g.clean OR g.pair_valid)
      LEFT JOIN probe_result r ON r.cell = c.cell AND r.role = 'writer'
           AND r.ts >= c.start_at AND r.ts < c.until_at
     GROUP BY c.seller_scale, c.reader_kind, c.round, c.arm, c.wall_seconds
), rd AS (
    SELECT c.seller_scale AS scale, c.reader_kind AS kind, c.round, c.arm,
           percentile_cont(0.95) WITHIN GROUP (ORDER BY r.total_ms) AS p95
      FROM probe_cell c
      JOIN probe_gate g ON g.cell = c.cell AND (g.clean OR g.pair_valid)
      LEFT JOIN probe_result r ON r.cell = c.cell AND r.role = 'reader:statement'
           AND r.ts >= c.start_at AND r.ts < c.until_at
     GROUP BY c.seller_scale, c.reader_kind, c.round, c.arm
), pairs AS (
    SELECT a.scale, a.kind, a.round,
           (ga.clean AND gb.clean) AS clean_pair,
           (ga.pair_valid AND gb.pair_valid) AS pair_valid,
           a.p95 / NULLIF(b.p95, 0) AS writer_p95_ratio,
           b.tps / NULLIF(a.tps, 0) AS tps_ratio,
           a.lock95 / NULLIF(b.lock95, 0) AS lock_ratio,
           ra.p95 / NULLIF(rb.p95, 0) AS reader_ratio
      FROM w a
      JOIN w b ON b.scale = a.scale AND b.kind = a.kind AND b.round = a.round
              AND a.arm = 'A' AND b.arm = 'B'
      LEFT JOIN rd ra ON ra.scale = a.scale AND ra.kind = a.kind AND ra.round = a.round AND ra.arm = 'A'
      LEFT JOIN rd rb ON rb.scale = a.scale AND rb.kind = a.kind AND rb.round = a.round AND rb.arm = 'B'
      JOIN probe_gate ga ON ga.cell = a.scale || '-' || a.kind || '-A-r' || a.round
      JOIN probe_gate gb ON gb.cell = b.scale || '-' || b.kind || '-B-r' || b.round
)
SELECT scale, kind,
       count(*) FILTER (WHERE clean_pair) AS clean_pairs,
       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY writer_p95_ratio) FILTER (WHERE clean_pair))::numeric, 3) AS clean_w_p95,
       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY tps_ratio) FILTER (WHERE clean_pair))::numeric, 3) AS clean_tps,
       count(*) FILTER (WHERE pair_valid) AS pair_valid_pairs,
       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY writer_p95_ratio) FILTER (WHERE pair_valid))::numeric, 3) AS pv_w_p95,
       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY tps_ratio) FILTER (WHERE pair_valid))::numeric, 3) AS pv_tps,
       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY lock_ratio) FILTER (WHERE pair_valid))::numeric, 3) AS pv_lock,
       round((percentile_cont(0.5) WITHIN GROUP (ORDER BY reader_ratio) FILTER (WHERE pair_valid))::numeric, 3) AS pv_reader
  FROM pairs
 GROUP BY scale, kind
 ORDER BY scale, kind;

\echo '== 게이트'
SELECT cell, clean, load1_start, load1_end, other_stack FROM probe_gate ORDER BY cell;

\echo '== 무효 후보(창 안 반복이 0인 셀)'
SELECT c.cell, c.arm, c.reader_kind,
       count(r.*) FILTER (WHERE r.role = 'writer') AS writer_rows,
       count(r.*) FILTER (WHERE r.role = 'reader:statement') AS reader_rows
  FROM probe_cell c
  LEFT JOIN probe_result r ON r.cell = c.cell AND r.ts >= c.start_at AND r.ts < c.until_at
 GROUP BY c.cell, c.arm, c.reader_kind
HAVING count(r.*) FILTER (WHERE r.role = 'reader:statement') = 0
    OR (c.reader_kind = 'mix' AND count(r.*) FILTER (WHERE r.role = 'writer') = 0);
