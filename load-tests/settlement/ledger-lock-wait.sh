#!/usr/bin/env bash
# 판매자 원장 잔액 집계가 같은 판매자의 쓰기 대기를 만드는지 V10(ADR-0104) 전후로 잰다.
#
# 한 판매자에게 K개 항목을 시드하고, 같은 판매자에 W개 writer를 돌리며 셀마다 리더를 붙인다.
# 쓰기 1회는 생산 recordRefund와 같은 순서다:
#   pg_advisory_xact_lock -> 분개 + PSP_CLEARING 항목 -> 잔액 읽기 -> RESERVE/PAYABLE 항목 -> COMMIT.
# arm은 잔액 문장만 바꾼다: before = 판매자 이력 전체 SUM(A0), after = 마감 행 + 꼬리(Ae, V10).
#
# 측정값(트랜잭션별, clock_timestamp): lock_wait_ms, prewrite_ms, balance_ms, write_ms,
# commit_ms, hold_ms, total_ms. 100 ms 샘플러가 pg_locks.waitstart + pg_stat_activity +
# pg_blocking_pids로 대기와 holder를 남긴다(advisory key classid/objid 포함).
#
# 원자료는 OUT(기본 TMPDIR 아래 atlas-ledger-lock-wait)에만 둔다. 저장소에 커밋하지 않는다.
#
# usage:
#   DOCKER_HOST=... ./load-tests/settlement/ledger-lock-wait.sh all
#   ./ledger-lock-wait.sh up            # 컨테이너 + V1~V10 + 시드 + 보정 (측정 잠금 필요)
#   ./ledger-lock-wait.sh before|after  # 이미 준비된 컨테이너에서 3셀
#   ./ledger-lock-wait.sh analyze
#   ./ledger-lock-wait.sh down
#
# knobs: K=392000 W=4 CELL=12 RAMP=2 READERS=2 CALIB=25 CELLSET=6 (4면 정산서 셀 제외)
set -euo pipefail

MODE=${1:-all}
CONTAINER=${CONTAINER:-atlas-ledger-lock-wait}
IMAGE=${IMAGE:-postgres:18.6}
OUT=${OUT:-${TMPDIR:-/tmp}/atlas-ledger-lock-wait}
REPO=${REPO:-$(git rev-parse --show-toplevel 2>/dev/null || true)}
K=${K:-392000}          # settlement_entry 행 수(4의 배수)
W=${W:-4}               # 같은 판매자 동시 writer
CELL=${CELL:-12}        # 셀 측정 초
RAMP=${RAMP:-2}         # 셀 앞 미측정 초
READERS=${READERS:-2}   # 잔액 리더 수
CALIB=${CALIB:-25}      # arm별 단일 세션 반복
CELLSET=${CELLSET:-6}   # 4 = {none,balance}, 6 = {none,balance,statement}
SELLER=${SELLER:-00000000-0000-0000-0000-0000000000aa}
SECONDS=0

[ -n "$REPO" ] || { echo "REPO를 지정한다"; exit 2; }
SQL_DIR="$REPO/load-tests/settlement"
[ -f "$SQL_DIR/ledger-lock-wait-driver.sql" ] || { echo "$SQL_DIR 가 없다"; exit 2; }
[ $((K % 4)) -eq 0 ] || { echo "K는 4의 배수여야 한다"; exit 2; }
JOURNALS=$((K / 4))
mkdir -p "$OUT"

PSQL() { docker exec -i "$CONTAINER" env PGPASSWORD=x psql -X -q -v ON_ERROR_STOP=1 -U postgres -d atlas "$@"; }
PSQLT() { PSQL -tA -c "$1"; }
say() { echo "[$(date +%H:%M:%S)] $*"; }
load1() { uptime | sed 's/.*averages*: //'; }

wait_ready() {
  # initdb 중 임시 서버에도 pg_isready가 성공하므로, 실제 DB에 3회 연속 질의가 되면 끝난 것으로 본다.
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
  for n in 1 2 3 4 5 6 7 8 9 10; do
    f=$(ls "$dir"/V${n}__*.sql | head -1)
    say "migration $(basename "$f")"
    PSQL < "$f"
  done
}

do_up() {
  docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
  say "start $IMAGE 2cpu/6g shared_buffers=2GB  load $(load1)"
  docker run -d --name "$CONTAINER" --cpus 2 --memory 6g --shm-size 1g \
    -e POSTGRES_PASSWORD=x -e POSTGRES_DB=atlas "$IMAGE" \
    -c shared_buffers=2GB -c max_wal_size=8GB -c checkpoint_timeout=30min \
    -c track_io_timing=on -c log_lock_waits=on -c deadlock_timeout=100ms >/dev/null
  wait_ready
  apply_migrations
  PSQL < "$SQL_DIR/ledger-lock-wait-driver.sql"

  local rows
  rows=$(PSQLT "select count(*) from settlement_entry")
  if [ "$rows" -eq 0 ]; then
    say "seed seller=$SELLER K=$K ($JOURNALS journals)"
    PSQL -v seller="$SELLER" -v journals="$JOURNALS" < "$SQL_DIR/ledger-lock-wait-seed.sql"
    PSQLT "vacuum (analyze) settlement_journal" >/dev/null
    PSQLT "vacuum (analyze) settlement_entry" >/dev/null
  elif [ "$rows" -eq "$K" ]; then
    say "seed 있음($rows), 건너뛴다"
  else
    echo "부분 시드($rows / $K). './ledger-lock-wait.sh down' 뒤 다시 한다"; exit 1
  fi

  say "시드 검증"
  PSQLT "
    SELECT count(*) FROM (
      SELECT journal_id FROM settlement_entry
       GROUP BY journal_id
      HAVING sum(amount_won) FILTER (WHERE entry_side = 'DEBIT')
          <> sum(amount_won) FILTER (WHERE entry_side = 'CREDIT')) x" \
    | awk '{ if ($1 != 0) { print "차대 불균형 분개: " $1; exit 1 } }'
  PSQLT "select count(*) from settlement_entry" | awk -v k="$K" '{ if ($1 != k) { print "항목 " $1 " (기대 " k ")"; exit 1 } }'

  PSQLT "INSERT INTO probe_seed (max_entry_id) SELECT entry_id FROM settlement_entry ORDER BY entry_id DESC LIMIT 1" >/dev/null
  [ "$(PSQLT 'select count(*) from probe_seed')" -eq 1 ] || { echo "probe_seed 미설정"; exit 1; }

  say "마감 1회"
  PSQL -c "CALL fold_checkpoint('$SELLER')"
  echo "   cursor=$(PSQLT "select entry_id from settlement_balance_checkpoint_cursor")  max_entry=$(PSQLT "select entry_id from settlement_entry order by entry_id desc limit 1")"
  say "정합성: 원장 합 == 마감 + 꼬리"
  local chk
  chk=$(PSQL -tA -v seller="$SELLER" < "$SQL_DIR/ledger-lock-wait-check.sql")
  echo "   $chk   (payable_ok|reserve_ok|fee_ok|ledger_payable|checkpoint_plus_tail)"
  case "$chk" in
    t\|t\|t\|*) ;;
    *) echo "마감 + 꼬리가 원장과 다르다. 측정하지 않는다"; exit 1 ;;
  esac

  say "계획 증거 -> $OUT/explain.txt"
  PSQL -tA -v seller="$SELLER" < "$SQL_DIR/ledger-lock-wait-explain.sql" > "$OUT/explain.txt"
  cat "$OUT/explain.txt"

  say "보정 $CALIB회/arm (무경합)"
  PSQL -c "CALL calibrate('before','$SELLER',$CALIB)"
  PSQL -c "CALL calibrate('after','$SELLER',$CALIB)"
  PSQLT "SELECT arm || ' p50=' || round(percentile_cont(0.5) WITHIN GROUP (ORDER BY balance_ms)::numeric, 2) || ' ms'
           FROM probe_result WHERE role='calib' GROUP BY arm ORDER BY arm"
  PSQLT "SELECT 'gate calib_before/calib_after = ' || round((
              (SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY balance_ms) FROM probe_result WHERE role='calib' AND arm='before')
            / NULLIF((SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY balance_ms) FROM probe_result WHERE role='calib' AND arm='after'), 0))::numeric, 2)
          || '  (>= 2 이어야 한다)'"
}

do_cells() {
  local which=$1 kind cell cell_arm start until_ pid pids from to kinds
  [ "$(PSQLT 'select count(*) from settlement_seller_balance_checkpoint')" -ge 1 ] \
    || { echo "마감 행이 없다: up을 먼저 한다"; exit 1; }
  [ "$(PSQLT 'select count(*) from probe_seed')" -ge 1 ] \
    || { echo "probe_seed가 없다: up을 먼저 한다"; exit 1; }
  if [ "$CELLSET" -ge 6 ]; then kinds="none balance statement"; else kinds="none balance"; fi
  for kind in $kinds; do
    for cell_arm in before after; do
      case "$which" in all|"$cell_arm") ;; *) continue ;; esac
      cell="${cell_arm}-${kind}"
      start=$(PSQLT "select clock_timestamp() + interval '${RAMP} seconds'")
      until_=$(PSQLT "select '$start'::timestamptz + interval '${CELL} seconds'")
      from=$(PSQLT "select (now() - interval '30 days')::text")
      to=$(PSQLT "select now()::text")
      PSQLT "INSERT INTO probe_cell(cell,arm,reader_kind,start_at,until_at,ramp_seconds)
             VALUES ('$cell','$cell_arm','$kind','$start','$until_',$RAMP)" >/dev/null

      say "cell $cell W=$W 창=${CELL}s 램프=${RAMP}s load $(load1)"
      pids=""
      PSQL -c "CALL sample_waits('$cell','$until_')" </dev/null & pids="$pids $!"
      for pid in $(seq 1 "$W"); do
        PSQL -c "CALL probe_write('$cell_arm','$cell',$pid,'$until_','$SELLER')" </dev/null & pids="$pids $!"
      done
      case "$kind" in
        balance) for pid in $(seq 1 "$READERS"); do
                   PSQL -c "CALL probe_read('$cell_arm','$cell',$pid,'balance','$until_','$SELLER','$from','$to')" </dev/null & pids="$pids $!"
                 done ;;
        statement) PSQL -c "CALL probe_read('$cell_arm','$cell',1,'statement','$until_','$SELLER','$from','$to')" </dev/null & pids="$pids $!" ;;
      esac
      # shellcheck disable=SC2086
      wait $pids
      PSQLT "UPDATE probe_cell c SET wall_seconds = (
                 SELECT extract(epoch FROM (max(r.ts) - min(r.ts)))
                   FROM probe_result r WHERE r.cell = c.cell AND r.role = 'writer')
             WHERE c.cell = '$cell'" >/dev/null
      say "cell $cell 끝 load $(load1)"
      # 셀이 쓴 행을 지워 모든 셀이 같은 원장 크기 K에서 시작하게 한다(EXP-114와 같은 방법).
      PSQL -c "SET session_replication_role = replica;
               DELETE FROM settlement_entry WHERE entry_id > (SELECT max_entry_id FROM probe_seed);
               DELETE FROM settlement_journal j WHERE NOT EXISTS
                   (SELECT 1 FROM settlement_entry e WHERE e.journal_id = j.journal_id);"
      PSQL -c "VACUUM settlement_entry" >/dev/null
      PSQL -c "VACUUM settlement_journal" >/dev/null
      PSQL -c "CALL fold_checkpoint('$SELLER')" >/dev/null
      [ "$(PSQLT 'select count(*) from settlement_entry')" -eq "$K" ] \
        || { echo "원장 원복 실패(기대 $K)"; exit 1; }
    done
  done
}

do_analyze() {
  PSQL -v seller="$SELLER" < "$SQL_DIR/ledger-lock-wait-analyze.sql"
  PSQL -c "\\copy (SELECT * FROM probe_result ORDER BY ts) TO STDOUT WITH CSV HEADER" > "$OUT/writes.csv" 2>/dev/null || true
  PSQL -c "\\copy (SELECT * FROM wait_samples ORDER BY ts) TO STDOUT WITH CSV HEADER" > "$OUT/wait_samples.csv" 2>/dev/null || true
  say "원자료: $OUT/writes.csv $OUT/wait_samples.csv (저장소 밖)"
}

case "$MODE" in
  all)      do_up; do_cells all; do_analyze; say "wall ${SECONDS}s" ;;
  up)       do_up; say "setup wall ${SECONDS}s" ;;
  before|after) do_cells "$MODE"; do_analyze; say "wall ${SECONDS}s" ;;
  cells)    do_cells "${2:-all}" ;;
  analyze)  do_analyze ;;
  down)     docker rm -f "$CONTAINER" >/dev/null 2>&1 || true; echo "removed $CONTAINER" ;;
  *) echo "usage: $0 {all|up|before|after|cells|analyze|down}"; exit 2 ;;
esac
