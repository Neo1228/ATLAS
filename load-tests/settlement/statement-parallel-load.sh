#!/usr/bin/env bash
# EXP-137: 정산서 조회 세 문장의 병렬 계획이 같은 판매자 쓰기와 경합하는지 잰다.
#
# arm A = 독자 기본 max_parallel_workers_per_gather, arm B = 독자 트랜잭션만 SET LOCAL ... = 0.
# 셀 = 2초 램프 + 12초 측정, 라운드마다 A/B 순서를 뒤집어 ROUNDS쌍. 판매자 규모 100k·1m(EXP-115 기준),
# 종류 mix(4독자·4쓰기)와 read(4독자) 네 가지.
#
# 원자료는 OUT(기본 TMPDIR 아래 atlas-statement-parallel-load)에만 둔다. 저장소에 커밋하지 않는다.
#
# usage:
#   DOCKER_HOST=... ./load-tests/settlement/statement-parallel-load.sh all
#   ./statement-parallel-load.sh up        # 컨테이너 + V1~V19 + 시드 + 검사 + 계획(측정 잠금 필요)
#   ./statement-parallel-load.sh cells     # 이미 준비된 컨테이너에서 셀만
#   ./statement-parallel-load.sh analyze   # 집계 표
#   ./statement-parallel-load.sh down
#
# knobs: JA=25000 JB=250000 W=4 R=4 CELL=12 RAMP=2 ROUNDS=4 WINDOW_DAYS=30 CELLSET=mix,read
set -euo pipefail

MODE=${1:-all}
CONTAINER=${CONTAINER:-atlas-statement-parallel-load}
IMAGE=${IMAGE:-postgres:18.6}
OUT=${OUT:-${TMPDIR:-/tmp}/atlas-statement-parallel-load}
REPO=${REPO:-$(git rev-parse --show-toplevel 2>/dev/null || true)}
JA=${JA:-100000}         # 판매자 A 분개 수(x4 = 항목 392k, EXP-115 현실 상한)
JB=${JB:-1000000}        # 판매자 B 분개 수(x4 = 항목 3.92m, EXP-115 스트레스)
BG_S=${BG_S:-4000}       # 배경 판매자 수(계획기 선택도 추정을 실제와 맞춘다)
BG_J=${BG_J:-250}        # 배경 판매자당 분개 수
W=${W:-4}                # 같은 판매자 동시 writer
R=${R:-4}                # 동시 정산서 독자
CELL=${CELL:-12}         # 셀 측정 초
RAMP=${RAMP:-2}          # 셀 앞 미측정 초
ROUNDS=${ROUNDS:-4}      # A/B 쌍 수
WINDOW_DAYS=${WINDOW_DAYS:-30}
CELLSET=${CELLSET:-mix,read}
DEADLINE=${DEADLINE:-0}  # epoch 초. 이 시각을 넘으면 새 셀을 시작하지 않는다(잠금 창 종료 보호)
SELLER_A=${SELLER_A:-00000000-0000-0000-0000-0000000000a1}
SELLER_B=${SELLER_B:-00000000-0000-0000-0000-0000000000a2}
SECONDS=0

[ -n "$REPO" ] || { echo "REPO를 지정한다"; exit 2; }
SQL_DIR="$REPO/load-tests/settlement"
for f in statement-parallel-load-driver.sql statement-parallel-load-seed.sql \
         statement-parallel-load-explain.sql statement-parallel-load-queries.sql \
         statement-parallel-load-verify.sql; do
  [ -f "$SQL_DIR/$f" ] || { echo "$SQL_DIR/$f 가 없다"; exit 2; }
done
mkdir -p "$OUT"

PSQL() { docker exec -i "$CONTAINER" env PGPASSWORD=x psql -X -q -v ON_ERROR_STOP=1 -U postgres -d atlas "$@"; }
PSQLT() { PSQL -tA -c "$1"; }
say() { echo "[$(date +%H:%M:%S)] $*"; }
load1() { uptime | sed 's/.*averages*: //'; }
other_stack() {
  docker ps --filter "label=atlasexp" --format '{{.Names}}' 2>/dev/null | grep -v "^$CONTAINER$" | paste -sd, - || true
}

wait_ready() {
  local i=0 ok=0
  until [ "$ok" -ge 3 ]; do
    i=$((i+1)); [ "$i" -lt 300 ] || { echo "postgres 기동 실패"; docker logs --tail 40 "$CONTAINER"; exit 1; }
    if docker exec "$CONTAINER" env PGPASSWORD=x psql -X -q -U postgres -d atlas -tAc 'select 1' >/dev/null 2>&1; then
      ok=$((ok+1)); sleep 1
    else
      ok=0; sleep 0.3
    fi
  done
}

apply_migrations() {
  local dir="$REPO/ATLAS-application/src/main/resources/db/migration" f n
  for n in $(seq 1 19); do
    f=$(ls "$dir"/V${n}__*.sql 2>/dev/null | head -1) || true
    [ -n "${f:-}" ] || continue
    say "migration $(basename "$f")"
    PSQL < "$f"
  done
}

verify_ledger() {
  local bad
  bad=$(PSQLT "
    SELECT count(*) FROM (
      SELECT journal_id FROM settlement_entry
       GROUP BY journal_id
      HAVING sum(CASE WHEN entry_side = 'DEBIT' THEN amount_won ELSE 0 END)
          <> sum(CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE 0 END)) x")
  [ "$bad" -eq 0 ] || { echo "차대 불균형 분개 $bad 건"; exit 1; }
  PSQLT "SELECT 'seller_a entries=' || count(*) FROM settlement_entry WHERE seller_id = '$SELLER_A'"
  PSQLT "SELECT 'seller_b entries=' || count(*) FROM settlement_entry WHERE seller_id = '$SELLER_B'"
}

verify_arms() {
  local seller scale from to a b windows w
  for seller in "$SELLER_A" "$SELLER_B"; do
    case "$seller" in
      "$SELLER_A") scale=100k ;;
      *) scale=1m ;;
    esac
    for w in "30:$(date -u -v-30d +%Y-%m-%dT%H:%M:%SZ)" \
             "all:1970-01-01T00:00:00Z"; do
      windows="${w%%:*}"
      from="${w#*:}"
      to=$(date -u +%Y-%m-%dT%H:%M:%SZ)
      PSQL -tA -v seller="$seller" -v from="$from" -v to="$to" -v parallel_off=false \
        < "$SQL_DIR/statement-parallel-load-verify.sql" > "$OUT/verify-${scale}-${windows}-a.txt"
      PSQL -tA -v seller="$seller" -v from="$from" -v to="$to" -v parallel_off=true \
        < "$SQL_DIR/statement-parallel-load-verify.sql" > "$OUT/verify-${scale}-${windows}-b.txt"
      if ! diff -q "$OUT/verify-${scale}-${windows}-a.txt" "$OUT/verify-${scale}-${windows}-b.txt" >/dev/null; then
        echo "arm 결과 불일치: $scale/$windows"; diff "$OUT/verify-${scale}-${windows}-a.txt" "$OUT/verify-${scale}-${windows}-b.txt"; exit 1
      fi
      echo "  verify $scale/$windows: $(paste -sd'; ' "$OUT/verify-${scale}-${windows}-a.txt")"
    done
  done
}

do_up() {
  docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
  say "start $IMAGE 2cpu/6g shared_buffers=2GB  load $(load1)"
  docker run -d --name "$CONTAINER" --label "atlasexp=sl" --cpus 2 --memory 6g --shm-size 1g \
    -e POSTGRES_PASSWORD=x -e POSTGRES_DB=atlas "$IMAGE" \
    -c shared_buffers=2GB -c max_wal_size=8GB -c checkpoint_timeout=30min \
    -c track_io_timing=on -c log_lock_waits=on -c deadlock_timeout=100ms >/dev/null
  wait_ready
  apply_migrations
  PSQL < "$SQL_DIR/statement-parallel-load-driver.sql"

  local rows
  rows=$(PSQLT "select count(*) from settlement_entry")
  if [ "$rows" -eq 0 ]; then
    say "seed A=$SELLER_A journals=$JA + 배경 $BG_S x $BG_J load $(load1)"
    PSQL -v seller="$SELLER_A" -v journals="$JA" -v tag="exp137a" \
         -v bg_sellers="$BG_S" -v bg_journals="$BG_J" < "$SQL_DIR/statement-parallel-load-seed.sql"
    say "seed B=$SELLER_B journals=$JB load $(load1)"
    PSQL -v seller="$SELLER_B" -v journals="$JB" -v tag="exp137b" \
         -v bg_sellers=0 -v bg_journals=0 < "$SQL_DIR/statement-parallel-load-seed.sql"
  else
    say "seed 있음($rows), 건너뛴다"
  fi
  PSQLT "VACUUM (ANALYZE) settlement_journal" >/dev/null
  PSQLT "VACUUM (ANALYZE) settlement_entry" >/dev/null
  PSQLT "VACUUM (ANALYZE) settlement_seller_allocation" >/dev/null

  say "시드 검증"
  verify_ledger
  PSQLT "INSERT INTO probe_seed (max_entry_id, seller_a, seller_b)
         SELECT entry_id, '$SELLER_A'::uuid, '$SELLER_B'::uuid
           FROM settlement_entry ORDER BY entry_id DESC LIMIT 1"

  say "마감(커서 아래 합 -> 판매자별 마감 행)"
  PSQL -c "CALL fold_seed()"
  PSQLT "SELECT 'checkpoint sellers=' || count(*) FROM settlement_seller_balance_checkpoint"

  say "정확성: 두 arm 결과 비교(시간 측정 밖)"
  verify_arms

  say "계획 증거 -> $OUT/explain.txt"
  local from to scale seller
  to=$(date -u +%Y-%m-%dT%H:%M:%SZ); from=$(date -u -v-${WINDOW_DAYS}d +%Y-%m-%dT%H:%M:%SZ)
  : > "$OUT/explain.txt"
  docker cp "$SQL_DIR/statement-parallel-load-queries.sql" \
    "$CONTAINER:/root/statement-parallel-load-queries.sql" >/dev/null
  docker cp "$SQL_DIR/statement-parallel-load-explain.sql" \
    "$CONTAINER:/root/statement-parallel-load-explain.sql" >/dev/null
  for scale in 100k 1m; do
    case "$scale" in 100k) seller="$SELLER_A" ;; *) seller="$SELLER_B" ;; esac
    {
      echo "### seller=$scale window=${WINDOW_DAYS}d"
      PSQL -tA -v seller="$seller" -v from="$from" -v to="$to" \
        -f /root/statement-parallel-load-explain.sql || echo "(explain 실패: 위 오류)"
    } >> "$OUT/explain.txt" 2>&1
  done
  { grep -cE 'Gather|Parallel' "$OUT/explain.txt" || true; } | sed 's/^/parallel node lines: /'
  head -30 "$OUT/explain.txt"
}

do_cells() {
  local kind seller scale seq_size round cell_arm start until_ from to cell pids pid parallel arm_order
  for kind in ${CELLSET//,/ }; do
    for seller in "$SELLER_A" "$SELLER_B"; do
      case "$seller" in "$SELLER_A") scale=100k ;; *) scale=1m ;; esac
      for round in $(seq 1 "$ROUNDS"); do
        if [ $((round % 2)) -eq 1 ]; then arm_order="A B"; else arm_order="B A"; fi
        for cell_arm in $arm_order; do
          if [ "$DEADLINE" -gt 0 ] && [ "$(date +%s)" -ge "$DEADLINE" ]; then
            say "deadline 도달: 남은 셀을 시작하지 않는다"; break 4
          fi
          cell="${scale}-${kind}-${cell_arm}-r${round}"
          start=$(PSQLT "select clock_timestamp() + interval '${RAMP} seconds'")
          until_=$(PSQLT "select '$start'::timestamptz + interval '${CELL} seconds'")
          from=$(PSQLT "select (now() - interval '${WINDOW_DAYS} days')::text")
          to=$(PSQLT "select now()::text")
          if [ "$cell_arm" = B ]; then parallel=off; else parallel=default; fi
          PSQLT "INSERT INTO probe_cell(cell,arm,reader_kind,parallel_setting,seller_scale,round,start_at,until_at,
                    ramp_seconds,writers,readers,window_days)
                 VALUES ('$cell','$cell_arm','$kind','$parallel','$scale',$round,'$start','$until_',
                    $RAMP,$W,$R,$WINDOW_DAYS)" >/dev/null
          local l1_start other_start
          l1_start=$(load1); other_start=$(other_stack)
          PSQLT "INSERT INTO probe_gate(cell, load1_start, load1_end, load_start, other_stack, clean, pair_valid)
                 VALUES ('$cell','$l1_start','', $(echo "$l1_start" | awk '{print $1}'), '$other_start', false, false)
                 ON CONFLICT (cell) DO NOTHING" >/dev/null

          say "cell $cell (W=$W R=$R ${CELL}s ramp=${RAMP}s, parallel=$parallel) load $(load1)"
          local wal0 wal1
          wal0=$(PSQLT "select pg_current_wal_lsn()")
          pids=""
          if [ "$kind" = mix ]; then
            for pid in $(seq 1 "$W"); do
              PSQL -c "CALL probe_write('$cell_arm','$cell',$pid,'$until_','$seller')" </dev/null & pids="$pids $!"
            done
          fi
          for pid in $(seq 1 "$R"); do
            PSQL -c "CALL probe_statement('$cell_arm','$cell',$pid,'$until_','$seller','$from','$to','$parallel')" \
              </dev/null & pids="$pids $!"
          done
          # shellcheck disable=SC2086
          wait $pids || true
          local l1_end other_end clean
          l1_end=$(load1); other_end=$(other_stack)
          clean=true
          awk -v l="$l1_end" 'BEGIN{split(l,a," "); for(i=1;i<=3;i++) if (a[i]+0 > 8) exit 1}' || clean=false
          [ -z "$other_end" ] || clean=false
          wal1=$(PSQLT "select pg_current_wal_lsn()")
          PSQLT "UPDATE probe_gate SET load1_end = '$l1_end',
                        load_end = $(echo "$l1_end" | awk '{print $1}'),
                        other_stack = '$other_end', clean = $clean,
                        wal_bytes = pg_wal_lsn_diff('$wal1', '$wal0')::bigint WHERE cell = '$cell'" >/dev/null
          PSQLT "UPDATE probe_cell c SET wall_seconds = (
                     SELECT extract(epoch FROM (max(r.ts) - min(r.ts)))
                       FROM probe_result r WHERE r.cell = c.cell AND r.role = 'writer')
                 WHERE c.cell = '$cell'" >/dev/null
          say "cell $cell 끝 load $l1_end other=[$other_end] clean=$clean"

          PSQL -c "SET session_replication_role = replica;
                   DELETE FROM settlement_entry WHERE entry_id > (SELECT max_entry_id FROM probe_seed);
                   DELETE FROM settlement_seller_allocation a WHERE NOT EXISTS
                       (SELECT 1 FROM settlement_journal j WHERE j.journal_id = a.journal_id);
                   DELETE FROM settlement_journal j WHERE NOT EXISTS
                       (SELECT 1 FROM settlement_entry e WHERE e.journal_id = j.journal_id);"
          PSQLT "VACUUM (ANALYZE) settlement_entry" >/dev/null
          PSQLT "VACUUM (ANALYZE) settlement_journal" >/dev/null
          PSQL -c "CALL fold_seed()" >/dev/null
          local expect_j=$((JA + JB + BG_S * BG_J))
          # 라운드 두 arm이 모두 끝난 뒤 두 행을 함께 다시 계산한다(A가 B보다 먼저 끝나도 정확하게).
          PSQLT "UPDATE probe_gate g SET pair_valid = (
                     SELECT count(*) = 2 AND bool_and(other_stack = '')
                            AND max(greatest(load_start, load_end)) <= 1.2 * min(greatest(load_start, load_end))
                       FROM probe_gate
                      WHERE cell IN ('${scale}-${kind}-A-r${round}', '${scale}-${kind}-B-r${round}'))
                 WHERE g.cell IN ('${scale}-${kind}-A-r${round}', '${scale}-${kind}-B-r${round}')" >/dev/null
          [ "$(PSQLT 'select count(*) from settlement_journal')" -eq "$expect_j" ] \
            || { echo "원장 원복 실패(분개 $(PSQLT 'select count(*) from settlement_journal') / $expect_j)"; exit 1; }
        done
      done
    done
  done
}

do_analyze() {
  PSQL -v seller_a="$SELLER_A" -v seller_b="$SELLER_B" < "$SQL_DIR/statement-parallel-load-analyze.sql" | tee "$OUT/summary.txt"
  PSQL -c "\\copy (SELECT * FROM probe_result ORDER BY ts) TO STDOUT WITH CSV HEADER" > "$OUT/result.csv" 2>/dev/null || true
  PSQL -c "\\copy (SELECT * FROM probe_gate ORDER BY cell) TO STDOUT WITH CSV HEADER" > "$OUT/gate.csv" 2>/dev/null || true
  say "원자료: $OUT/result.csv $OUT/gate.csv $OUT/explain.txt (저장소 밖)"
}

case "$MODE" in
  all)   do_up; do_cells; do_analyze; say "wall ${SECONDS}s" ;;
  up)    do_up; say "setup wall ${SECONDS}s" ;;
  cells) do_cells; do_analyze; say "wall ${SECONDS}s" ;;
  verify) verify_arms ;;
  analyze) do_analyze ;;
  down)  docker rm -f "$CONTAINER" >/dev/null 2>&1 || true; echo "removed $CONTAINER" ;;
  *) echo "usage: $0 {all|up|cells|verify|analyze|down}"; exit 2 ;;
esac
