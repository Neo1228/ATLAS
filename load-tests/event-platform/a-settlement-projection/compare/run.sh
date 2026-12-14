#!/usr/bin/env bash
# EXP-189 질문 3: 같은 가정 부하(분개 100건/s = 항목 400건/s, 판매자 1,000명 상위 10명 50%, 조회 50건/s)에서
# A0h/A0/A1/A2/A3/A4 를 같은 window 안에서 교대로 재서 원본 capture 쓰기와 조회 지연을 비교한다.
#
#   run.sh up        컨테이너 + 앱 migration V1~V41 + 시드(템플릿 DB tmpl)
#   run.sh cells     암 x run 을 round 순서로 교대 실행(암마다 템플릿에서 새 DB)
#   run.sh summary   OUT 의 run 줄을 표로 집계
#   run.sh down
#
# 원자료는 OUT(저장소 밖)에만 둔다. 반드시 measure-lock.sh 잠금 구간에서 실행한다.
# 시작 게이트(#1255 교정, 정본은 ../../run-gate.sh): up 은 호스트 load1 기준선(8 미만)과 guard 를 확인하고, run 마다 guard 0 과 컨테이너
# 유휴 CPU 합 < VM CPU 25% 를 판정해 meta.txt 의 gate=CLEAN|DIRTY 로 남긴다(DIRTY 는 실행하되 summary 에서 clean=N, 재실행 대상).
# 호스트 load1 은 기록만 한다. 잠금 tag 가 다르면 LOCK_TAG 를 지정한다(기본 eva-cmp).
# knobs: JOURNALS(기본 500000 = 항목 200만), TAIL(마감 뒤 꼬리 항목 수, 기본 120000 = 5분 x 400건/s),
#        ROUNDS(3), RUN_SECONDS(40), WARMUP(10), WRITE_RATE(100), READ_RATE(50)
source "$(dirname "${BASH_SOURCE[0]}")/../../../lib/atlas-local.sh"
set -euo pipefail
export DOCKER_HOST=${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}
MODE=${1:-all}
REPO=${REPO:-$(git rev-parse --show-toplevel)}
HERE=$REPO/load-tests/event-platform/a-settlement-projection/compare
MIG=$REPO/atlas-application/src/main/resources/db/migration
CONTAINER=${CONTAINER:-atlas-eva-cmp}
OUT=${OUT:-$ATLAS_LOCAL/out/eva/cmp}
JOURNALS=${JOURNALS:-500000}
TAIL=${TAIL:-120000}
ROUNDS=${ROUNDS:-3}
RUN_SECONDS=${RUN_SECONDS:-40}
WARMUP=${WARMUP:-10}
WRITE_RATE=${WRITE_RATE:-100}
READ_RATE=${READ_RATE:-50}
CELLS=${CELLS:-"a0:W a3:W a0:WR a0h:WR a1:WR a2:WR a4:WR"}
GATE=$REPO/load-tests/event-platform/run-gate.sh
LOCK_TAG=${LOCK_TAG:-eva-cmp}

say() { echo "[$(date +%H:%M:%S)] $*"; }
load1() { uptime | sed 's/.*averages*: //' | awk '{print $1}' | tr -d ,; }
other_stack() { docker ps --filter label=atlasexp --format '{{.Names}}' | grep -v "^$CONTAINER$" | paste -sd, - || true; }
psql_db() { local db=$1; shift; docker exec -i "$CONTAINER" psql -X -q -v ON_ERROR_STOP=1 -U postgres -d "$db" "$@"; }
psqlt() { local db=$1; shift; psql_db "$db" -tA "$@"; }

up() {
  bash "$GATE" pre "$LOCK_TAG" || exit $?
  docker rm -f "$CONTAINER" >/dev/null 2>&1 || true
  docker run -d --name "$CONTAINER" --label atlasexp=eva-cmp --cpus 4 --memory 6g --shm-size 1g \
    -e POSTGRES_PASSWORD=x postgres:18.6 \
    -c shared_buffers=2GB -c max_wal_size=8GB -c checkpoint_timeout=30min -c track_io_timing=on \
    -c max_connections=100 >/dev/null
  for _ in $(seq 1 60); do docker exec "$CONTAINER" pg_isready -U postgres >/dev/null 2>&1 && break; sleep 1; done
  sleep 2
  docker exec "$CONTAINER" psql -X -q -U postgres -c "CREATE DATABASE tmpl" >/dev/null
  say "migration V1..V41"
  for f in $(ls "$MIG"/V*.sql | sort -V); do
    psql_db tmpl < "$f" >/dev/null 2>"$OUT.mig.err" || { echo "migration failed: $f"; cat "$OUT.mig.err"; exit 1; }
  done
  say "seed journals=$JOURNALS"
  psql_db tmpl -v journals="$JOURNALS" < "$HERE/seed.sql"
  psql_db tmpl -v tail="$TAIL" < "$HERE/after-seed.sql"
  psqlt tmpl -c "SELECT pg_size_pretty(pg_database_size('tmpl'))"
  psql_db postgres -c "CHECKPOINT" >/dev/null
}

arm_ddl() {  # $1=arm $2=db
  case "$1" in
    a0|a0h) ;;
    a1) psql_db "$2" -c "DROP INDEX settlement_entry_seller_account_side_idx;
          CREATE INDEX settlement_entry_cover_idx ON settlement_entry (seller_id, account_code, entry_side) INCLUDE (amount_won);" ;;
    a2) psql_db "$2" <<'SQL'
CREATE TABLE arm_daily (seller_id uuid, day date, account_code text, entry_side text, amount_won bigint,
    PRIMARY KEY (seller_id, day, account_code, entry_side));
INSERT INTO arm_daily SELECT seller_id, (recorded_at AT TIME ZONE 'UTC')::date, account_code, entry_side, sum(amount_won)
  FROM settlement_entry WHERE seller_id IS NOT NULL GROUP BY 1, 2, 3, 4;
CREATE FUNCTION arm_daily_upsert() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  INSERT INTO arm_daily AS d VALUES (NEW.seller_id, (NEW.recorded_at AT TIME ZONE 'UTC')::date, NEW.account_code,
      NEW.entry_side, NEW.amount_won)
  ON CONFLICT (seller_id, day, account_code, entry_side) DO UPDATE SET amount_won = d.amount_won + EXCLUDED.amount_won;
  RETURN NULL;
END $$;
CREATE TRIGGER arm_daily_trg AFTER INSERT ON settlement_entry FOR EACH ROW WHEN (NEW.seller_id IS NOT NULL)
  EXECUTE FUNCTION arm_daily_upsert();
ANALYZE arm_daily;
SQL
    ;;
    a3) psql_db "$2" -c "ALTER TABLE settlement_entry ENABLE TRIGGER settlement_entry_event_capture" ;;
    a4) psql_db "$2" <<'SQL'
CREATE MATERIALIZED VIEW arm_mv AS SELECT seller_id, (recorded_at AT TIME ZONE 'UTC')::date AS day, account_code,
    entry_side, sum(amount_won)::bigint AS amount_won
  FROM settlement_entry WHERE seller_id IS NOT NULL GROUP BY 1, 2, 3, 4;
CREATE UNIQUE INDEX arm_mv_pk ON arm_mv (seller_id, day, account_code, entry_side);
ANALYZE arm_mv;
SQL
    ;;
  esac
}

cells() {
  mkdir -p "$OUT"
  for round in $(seq 1 "$ROUNDS"); do
    for cell in $CELLS; do
      arm=${cell%%:*}; kind=${cell##*:}
      db="run_${arm}_$(echo "$kind" | tr A-Z a-z)_r${round}"
      say "round=$round arm=$arm kind=$kind"
      docker exec "$CONTAINER" psql -X -q -U postgres -c "CREATE DATABASE $db TEMPLATE tmpl STRATEGY file_copy" >/dev/null
      arm_ddl "$arm" "$db"
      psql_db "$db" -c "VACUUM (ANALYZE)" >/dev/null 2>&1 || true
      one_run "$arm" "$kind" "$round" "$db"
      docker exec "$CONTAINER" psql -X -q -U postgres -c "DROP DATABASE $db WITH (FORCE)" >/dev/null
    done
  done
}

one_run() {  # arm kind round db
  local arm=$1 kind=$2 round=$3 db=$4 tag="${1}_${2}_r${3}" start_load start_other refresh_pid=""
  local dir="$OUT/$tag"; rm -rf "$dir"; mkdir -p "$dir"
  docker exec "$CONTAINER" sh -c "rm -rf /tmp/pgb && mkdir -p /tmp/pgb"
  docker cp "$HERE/write.sql" "$CONTAINER:/tmp/pgb/write.sql"
  for s in balance period; do docker cp "$HERE/$s-$arm.sql" "$CONTAINER:/tmp/pgb/$s.sql" 2>/dev/null || true; done
  start_load=$(load1); start_other=$(other_stack)
  # 시작 게이트: 컨테이너 라벨은 atlasexp=eva-cmp. 잠금이 없으면(종료코드 7) 중단하고, 그 밖의 실패(DIRTY)는 실행하되 gate 에 남긴다.
  gate_line=$(bash "$GATE" start eva-cmp "$tag" "$LOCK_TAG" "${GATE_WAIT_S:-120}") && gate=CLEAN || { rc=$?; gate=$([ "$rc" = 7 ] && echo NOLOCK || echo DIRTY); }
  say "$gate_line"
  [ "$gate" = NOLOCK ] && { echo "잠금 없음: measure-lock.sh acquire $LOCK_TAG 먼저"; exit 7; }
  if [ "$arm" = a4 ]; then
    ( while true; do
        t0=$(python3 -c 'import time;print(time.time())')
        psqlt "$db" -c "REFRESH MATERIALIZED VIEW CONCURRENTLY arm_mv" >/dev/null 2>&1 || true
        python3 -c "import time;print(round(time.time()-$t0,3))" >> "$dir/refresh_seconds.txt"
        sleep 30
      done ) &
    refresh_pid=$!
  fi
  local total=$((RUN_SECONDS))
  docker exec -d "$CONTAINER" sh -c "cd /tmp/pgb && pgbench -n -U postgres -d $db -f write.sql -c 8 -j 2 -R $WRITE_RATE -T $total -l --log-prefix=w > w.out 2>&1"
  if [ "$kind" = WR ]; then
    # 조회 50건/s: 잔액과 30일 합계를 번갈아(스크립트 가중치 1:1)
    docker exec -d "$CONTAINER" sh -c "cd /tmp/pgb && pgbench -n -U postgres -d $db -f balance.sql@1 -f period.sql@1 -c 2 -j 1 -R $READ_RATE -T $total -l --log-prefix=r > r.out 2>&1"
  fi
  sleep $((total + 6))
  throttle_line=$(bash "$GATE" end eva-cmp "$tag" | head -1)
  [ -n "$refresh_pid" ] && kill "$refresh_pid" 2>/dev/null || true
  docker exec "$CONTAINER" sh -c "cd /tmp/pgb && cat w.out; [ -f r.out ] && cat r.out || true" > "$dir/pgbench.out" 2>&1 || true
  docker exec "$CONTAINER" sh -c "cd /tmp/pgb && cat w.[0-9]* 2>/dev/null" > "$dir/w.log" || true
  docker exec "$CONTAINER" sh -c "cd /tmp/pgb && cat r.[0-9]* 2>/dev/null" > "$dir/r.log" || true
  printf '%s\n' "load1_start=$start_load" "load1_end=$(load1)" "other_stack=$start_other" "gate=$gate" "gate_line=$gate_line" "throttle=$throttle_line" "arm=$arm" "kind=$kind" "round=$round" > "$dir/meta.txt"
  psqlt "$db" -c "SELECT 'events', count(*) FROM settlement_entry_event" >> "$dir/meta.txt" 2>/dev/null || true
}

# H4 보강(EXP-189 "보강 측정"): a0:W 와 a3:W 를 같은 컨테이너에서 쌍으로 PAIRS번, 쌍 안 순서는 AB/BA 균형(절반씩)으로 섞는다.
# 순서는 PAIR_SEED 로 고정한 난수라 같은 값이면 재현된다. cell 이름의 round 가 쌍 번호, order 는 meta 에 남긴다.
pairs() {
  mkdir -p "$OUT"
  local n=${PAIRS:-6} start=${PAIR_START:-1} i first second seq=()
  RANDOM=${PAIR_SEED:-189}
  for i in $(seq 1 "$n"); do seq+=("$([ $((i % 2)) -eq 1 ] && echo ab || echo ba)"); done
  # Fisher-Yates 로 AB/BA 순서열을 섞는다(개수는 그대로 유지되어 균형).
  for ((i = ${#seq[@]} - 1; i > 0; i--)); do local j=$((RANDOM % (i + 1))) t=${seq[i]}; seq[i]=${seq[j]}; seq[j]=$t; done
  for i in $(seq "$start" $((start + n - 1))); do
    k=$((i - start))
    if [ "${seq[$k]}" = ab ]; then first=a0; second=a3; else first=a3; second=a0; fi
    for cell in "$first" "$second"; do
      local db="run_${cell}_w_r${i}"
      say "pair=$i order=${seq[$k]} arm=$cell"
      docker exec "$CONTAINER" psql -X -q -U postgres -c "CREATE DATABASE $db TEMPLATE tmpl STRATEGY file_copy" >/dev/null
      arm_ddl "$cell" "$db"
      psql_db "$db" -c "VACUUM (ANALYZE)" >/dev/null 2>&1 || true
      one_run "$cell" W "$i" "$db"
      echo "order=${seq[$k]}" >> "$OUT/${cell}_W_r${i}/meta.txt"
      docker exec "$CONTAINER" psql -X -q -U postgres -c "DROP DATABASE $db WITH (FORCE)" >/dev/null
    done
  done
}

case "$MODE" in
  pairs) pairs ;;
  up) mkdir -p "$OUT"; up ;;
  cells) cells ;;
  summary) python3 "$HERE/summarize.py" "$OUT" "$WARMUP" ;;
  down) docker rm -f "$CONTAINER" >/dev/null 2>&1 || true ;;
  all) mkdir -p "$OUT"; up; cells; python3 "$HERE/summarize.py" "$OUT" "$WARMUP" ;;
  *) echo "usage: run.sh up|cells|summary|down|all"; exit 2 ;;
esac
