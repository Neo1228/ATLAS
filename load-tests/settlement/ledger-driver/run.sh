#!/usr/bin/env bash
# EXP-144(EXP-115 재현): 판매자 항목 392,000건에서 판매자 락 안 환불 분개 트랜잭션을
# before(이력 전체 합산) / after(마감 행 + 커서 이후 꼬리)로 재고, W=1·W=4 동시성을 본다.
#
#   before-arm 문장 = SettlementJournalRepository.sellerBalance(V10 이전) 그대로
#   after-arm 문장  = SettlementJournalRepository.sellerBalance(V10) + 마감 표(ADR-0104)
#
# 원자료(pgbench 로그·EXPLAIN 출력)는 OUT(기본 TMPDIR 아래)에만 두고 저장소에 커밋하지 않는다.
#
# usage:
#   DOCKER_HOST=... ./run.sh up        # 컨테이너 + 스키마 + 시드 + 인덱스 + VACUUM ANALYZE
#   DOCKER_HOST=... ./run.sh cells     # 준비된 컨테이너에서 before/after x W=1/4
#   DOCKER_HOST=... ./run.sh all       # up + explain + cells
#   DOCKER_HOST=... ./run.sh down
#
# knobs: SCALE=392k|9.7m TAIL_ROWS JOURNALS=98000 BG_SELLERS=5000 BG_JOURNALS=200 BG_JOURNALS_TOTAL=1336220
#        BT=60 BW=30 AT=150 AW=80   (pgbench -t: before W1, before W4, after W1, after W4)
set -euo pipefail

MODE=${1:-all}
CONTAINER=${CONTAINER:-atlas-ledger-driver}
IMAGE=${IMAGE:-postgres:18.6}
REPO=${REPO:-$(git rev-parse --show-toplevel)}
SQL_DIR=${SQL_DIR:-$REPO/load-tests/settlement/ledger-driver}
OUT=${OUT:-${TMPDIR:-/tmp}/atlas-ledger-driver}
SCALE=${SCALE:-392k}                      # 392k | 9.7m
NINE=${NINE:-$([ "$SCALE" = 9.7m ] && echo 1 || echo 0)}
TAIL_ROWS=${TAIL_ROWS:-$([ "$SCALE" = 9.7m ] && echo 200 || echo 1200)}
TARGET=${TARGET:-$([ "$SCALE" = 9.7m ] && echo 00000000-0000-0000-0000-000001000000 || echo 00000000-0000-0000-0000-00000000aa00)}
JOURNALS=${JOURNALS:-98000}                # 392k: 대상 판매자 분개 수
BG_SELLERS=${BG_SELLERS:-5000}
BG_JOURNALS=${BG_JOURNALS:-200}            # 392k: 배경 판매자당 분개 수
BG_JOURNALS_TOTAL=${BG_JOURNALS_TOTAL:-1336220}  # 9.7m: 배경 분개 합계(Zipf)
ANCHOR=${ANCHOR:-2026-11-30T00:00:00Z}
BT=${BT:-60}    # before W=1 트랜잭션 수(클라이언트당)
BW=${BW:-30}    # before W=4
AT=${AT:-150}   # after W=1(꼬리 성장을 450행 이내로 묶는다)
AW=${AW:-80}    # after W=4(클라이언트당, 꼬리 성장 960행)

say() { echo "[$(date +%H:%M:%S)] $*"; }
load1() { uptime | sed 's/.*averages*: //' | awk '{print $1}'; }
db_size() {
  PSQLT "SELECT pg_size_pretty(pg_database_size('atlas')) || ' (' || pg_database_size('atlas') || ' bytes)'"
}
other_stack() {
  docker ps --filter "label=atlasexp" --format '{{.Names}}' 2>/dev/null | grep -v "^$CONTAINER$" | paste -sd, - || true
}

PSQL() { docker exec -i "$CONTAINER" env PGPASSWORD=x psql -X -q -v ON_ERROR_STOP=1 -U postgres -d atlas "$@"; }
PSQLT() { PSQL -tA -c "$1"; }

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

cursor() { PSQLT "SELECT cursor FROM driver_state WHERE seller_id = '$TARGET'"; }

percentiles() {  # $1 = pgbench 로그, 출력: n p50 p95 p99
  awk '{print $3}' "$1" | sort -n | awk '
    {v[NR]=$1}
    END {
      if (NR == 0) { print "0 - - -"; exit }
      printf "%d %.3f %.3f %.3f\n", NR, v[int((NR-1)*0.50)+1]/1000, v[int((NR-1)*0.95)+1]/1000, v[int((NR-1)*0.99)+1]/1000
    }'
}

do_up() {
  mkdir -p "$OUT"
  docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
  say "start $IMAGE 4cpu/6g shared_buffers=2GB  load1=$(load1)  other=$(other_stack)"
  docker run -d --name "$CONTAINER" --label "atlasexp=ledger-driver" --cpus 4 --memory 6g --shm-size 1g \
    -e POSTGRES_PASSWORD=x -e POSTGRES_DB=atlas "$IMAGE" \
    -c shared_buffers=2GB -c max_wal_size=8GB -c checkpoint_timeout=30min \
    -c track_io_timing=on -c log_lock_waits=on -c deadlock_timeout=100ms >/dev/null
  wait_ready
  say "schema"
  PSQL < "$SQL_DIR/schema.sql"
  say "seed scale=$SCALE target=$TARGET tail=$TAIL_ROWS bg=${BG_SELLERS}x${BG_JOURNALS}($BG_JOURNALS_TOTAL)  load1=$(load1)"
  PSQL -v nine="$NINE" -v scale="$SCALE" -v target="$TARGET" -v journals="$JOURNALS" -v bg_sellers="$BG_SELLERS" \
       -v bg_journals="$BG_JOURNALS" -v bg_journals_total="$BG_JOURNALS_TOTAL" \
       -v tail_rows="$TAIL_ROWS" -v anchor="$ANCHOR" < "$SQL_DIR/seed.sql" | tee "$OUT/seed.txt"
  say "indexes + VACUUM ANALYZE"
  PSQL < "$SQL_DIR/indexes.sql"
  PSQLT "VACUUM (ANALYZE) settlement_entry" >/dev/null
  PSQLT "VACUUM (ANALYZE) settlement_journal" >/dev/null
  PSQLT "ANALYZE settlement_seller_balance_checkpoint" >/dev/null
  {
    echo "load1_start=$(load1)"
    PSQL -v target="$TARGET" < "$SQL_DIR/verify.sql"
    echo "load1_end=$(load1) db_size=$(db_size)"
  } | tee "$OUT/size.txt"
}

do_explain() {
  mkdir -p "$OUT"
  local cur f; cur=$(cursor)
  for f in explain-before explain-after explain-tail; do
    docker cp "$SQL_DIR/$f.sql" "$CONTAINER:/root/$f.sql" >/dev/null
  done
  : > "$OUT/explain.txt"
  for f in explain-before explain-after explain-tail; do
    {
      echo "### $f (load1=$(load1))"
      PSQL -tA -v target="$TARGET" -v cursor="$cur" -f "/root/$f.sql" 2>&1
    } >> "$OUT/explain.txt"
  done
  grep -E 'Execution Time|Buffers: shared hit|Buffers: shared read|Seq Scan|Index (Only )?Scan|Bitmap Heap Scan|rows=' "$OUT/explain.txt" | sed 's/^ *//' | head -40
}

reset_cell() {
  PSQL -v target="$TARGET" < "$SQL_DIR/reset.sql" | tail -2
}

do_cells() {
  mkdir -p "$OUT"
  local cur; cur=$(cursor)
  local arm w t log rep
  reset_render() {
    docker cp "$SQL_DIR/reset.sql" "$CONTAINER:/root/reset.sql" >/dev/null
    for f in refund-before refund-after; do
      sed -e "s/@SELLER@/'$TARGET'/g" -e "s/@CURSOR@/'$cur'/g" "$SQL_DIR/$f.sql" > "$OUT/$f.rendered.sql"
      docker cp "$OUT/$f.rendered.sql" "$CONTAINER:/root/$f.sql" >/dev/null
    done
  }
  reset_render
  for f in explain-before explain-after explain-tail; do docker cp "$SQL_DIR/$f.sql" "$CONTAINER:/root/$f.sql" >/dev/null; done

  printf '%-8s %2s %6s %9s %8s %8s %12s %12s %s\n' \
    arm W n tps p50_ms p95_ms load1_before load1_after other_stack | tee "$OUT/cells.txt"
  for arm in before after; do
    for w in 1 4; do
      case "$arm:$w" in
        before:1) t=$BT ;; before:4) t=$BW ;;
        after:1)  t=$AT ;; after:4)  t=$AW ;;
      esac
      reset_cell | sed 's/^/  reset: /'
      rep="$OUT/report-$arm-w$w.txt"
      log="$OUT/pgbench-$arm-w$w.log"
      local l1b l1a ost
      l1b=$(load1); ost=$(other_stack)
      say "cell $arm W=$w t=$t"
      docker exec "$CONTAINER" sh -c "rm -f /root/pgbench-$arm-w$w.*"
      docker exec -w /root "$CONTAINER" env PGPASSWORD=x pgbench -n -U postgres -d atlas \
        -M simple -c "$w" -j "$w" -t "$t" -l --log-prefix="/root/pgbench-$arm-w$w" \
        -f "/root/refund-$arm.sql" > "$rep" 2>&1
      l1a=$(load1)
      docker exec "$CONTAINER" sh -c "cat /root/pgbench-$arm-w$w.*" > "$log"
      read -r n p50 p95 p99 <<< "$(percentiles "$log")"
      tps=$(sed -n 's/^tps = \([0-9.]*\).*/\1/p' "$rep" | head -1)
      printf '%-8s %2s %6s %9s %8s %8s %12s %12s %s\n' \
        "$arm" "$w" "$n" "${tps:--}" "$p50" "$p95" "$l1b" "$l1a" "${ost:-none}" | tee -a "$OUT/cells.txt"
      echo "  p99=$p99 ms  report=$rep log=$log"
      PSQLT "SELECT 'tail_rows_after_cell=' || count(*) FROM settlement_entry WHERE entry_id >= (SELECT cursor FROM driver_state WHERE seller_id = '$TARGET')"
      PSQLT "SELECT 'refund_entries_below_cursor=' || count(*) FROM settlement_entry
              WHERE entry_id < (SELECT cursor FROM driver_state WHERE seller_id = '$TARGET')
                AND journal_id IN (SELECT journal_id FROM settlement_journal WHERE source_refund_id IS NOT NULL)"
    done
  done
}

case "$MODE" in
  up) do_up ;;
  explain) do_explain ;;
  cells) do_cells ;;
  all) do_up; do_explain; do_cells ;;
  down) docker rm -f "$CONTAINER" >/dev/null 2>&1 || true; echo "removed $CONTAINER" ;;
  *) echo "usage: run.sh up|explain|cells|all|down"; exit 2 ;;
esac
