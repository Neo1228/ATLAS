#!/usr/bin/env bash
# EXP-189 실스택 하네스(원본 앱 + 원본 PG + Kafka 3 broker + 투영 JVM 2대 + 투영 PG). stack.sh 로 띄운 스택 위에서 쓴다.
#
#   TAG=eva COMMIT=<sha> ./e2e.sh up|warmup|gate|seed|enable|load|reads|verify|dup|reverse|
#                                               stop-consumers|start-consumers|stop-broker|start-broker|drain|mark|down
#
# 원자료와 시각 기록은 OUT(기본 $ATLAS_LOCAL/out/eva/e2e)에만 둔다. measure-lock.sh 잠금 구간에서만 쓴다.
# `warmup` 의 조회 rate 는 READ_RATE(기본 50)로 바꾼다(#1259 재이행 3차: 200건/s).
# 시작 게이트(#1255 교정, 정본은 ../run-gate.sh): `up` 은 스택 기동 전 호스트 load1 기준선(8 미만)과 guard 를 확인하고, 시드와 `enable` 뒤
# `warmup` 이 부하 하에서 15초 윈도(분개 100건/s + 조회 50건/s)를 반복해 첫 윈도를 폐기하고 이어진 3 윈도의 조회 p95 가 안정(range 0.15 이하,
# 기울기 0.05/윈도 이하)일 때 끝낸다(최대 WARMUP_MAX_WINDOWS=8). 안정 판정의 (최대-최소)/평균이 이 창의 A/A 노이즈 하한이다.
# run 마다 `gate <label>`(종료코드 0 CLEAN 만 steady run 으로 채택, 1 DIRTY 는 폐기 후 재실행)과 끝에 `endrun <label>`(CPU throttle 기록)을 부른다.
# 호스트 load1(`mark` 줄의 load1=)은 기록만 한다. 잠금 tag 가 스택 tag 와 다르면 LOCK_TAG 를 지정한다.
source "$(dirname "${BASH_SOURCE[0]}")/../../lib/atlas-local.sh"
set -euo pipefail
export DOCKER_HOST=${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}
REPO=${REPO:-$(git rev-parse --show-toplevel)}
HERE=$REPO/load-tests/event-platform/a-settlement-projection
TAG=${TAG:-eva}
OUT=${OUT:-$ATLAS_LOCAL/out/eva/e2e}
GATE=$REPO/load-tests/event-platform/run-gate.sh
LOCK_TAG=${LOCK_TAG:-$TAG}
TOPIC=atlas.settlement.ledger-entries
GROUP=atlas-settlement-projection
export EV_COMPOSE_FILES=${EV_COMPOSE_FILES:-$REPO/load-tests/event-platform/compose.kafka.yaml:$HERE/compose.a.yaml}
export EV_PROFILES=${EV_PROFILES:-loadtest}
export EV_KAFKA_UI_PORT=${EV_KAFKA_UI_PORT:-28080}
mkdir -p "$OUT"

stack() { bash "$REPO/load-tests/evidence/stack.sh" "$@"; }
c() { stack compose "$TAG" "$@"; }
src() { c exec -T postgres psql -XAt -v ON_ERROR_STOP=1 -U atlas -d atlas "$@"; }
prj() { c exec -T projection-postgres psql -XAt -v ON_ERROR_STOP=1 -U atlas_projection -d atlas_settlement_projection "$@"; }
now_ms() { python3 -c 'import time;print(int(time.time()*1000))'; }
load1() { uptime | sed 's/.*averages*: //' | awk '{print $1}' | tr -d ,; }
say() { echo "[$(date +%H:%M:%S)] $*"; }
mark() { echo "$(now_ms) $* load1=$(load1)" | tee -a "$OUT/events.log"; }

group_lag() {  # 소비자 group 의 전체 lag(레코드 수). 비어 있으면 -1
  c exec -T kafka-1 /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server kafka-1:9092 --describe --group "$GROUP" 2>/dev/null \
    | awk -v t="$TOPIC" '$2==t && $6 ~ /^[0-9]+$/ {s+=$6; n++} END {if (n==0) print -1; else print s}'
}
relay_lag() { src -c "SELECT count(*) FROM settlement_entry_event e, settlement_entry_event_cursor c WHERE c.consumer_group='kafka-relay' AND (e.tx_id,e.event_seq) > (c.last_tx_id,c.last_event_seq)"; }

drain() {  # relay lag 0 과 group lag 0 이 연속 3회(2초 간격) 나올 때까지 기다리고 걸린 초를 출력한다
  local t0 ok=0 deadline=${1:-600}; t0=$(date +%s)
  while :; do
    local r g; r=$(relay_lag || echo -1); g=$(group_lag)
    if [ "$r" = 0 ] && [ "$g" = 0 ]; then ok=$((ok+1)); else ok=0; fi
    [ "$ok" -ge 3 ] && break
    [ $(( $(date +%s) - t0 )) -gt "$deadline" ] && { echo "drain timeout relay_lag=$r group_lag=$g"; return 1; }
    sleep 2
  done
  echo "drained_after_seconds=$(( $(date +%s) - t0 )) relay_lag=0 group_lag=0"
}

case "${1:-}" in
  up)
    bash "$GATE" pre "$LOCK_TAG" || exit $?
    stack up "$TAG" "${COMMIT:?COMMIT=<sha>}"
    ;;
  warmup)  # seed 와 enable 뒤: 부하 하에서 15초 윈도를 반복해 조회 p95 가 안정될 때까지(첫 윈도는 폐기)
    bash "$GATE" warmup "e2e-$TAG" "${WARMUP_MAX_WINDOWS:-8}" -- "$0" _window
    ;;
  _window)  # 윈도 하나: 쓰기 100건/s 와 조회 50건/s 를 15초 동시에 넣고 조회 p95(ms)를 마지막 줄에 출력
    lab="settle-${WINDOW_N:-0}"
    { "$0" reads 15 "${READ_RATE:-50}" "$lab" >/dev/null 2>&1 & "$0" load 100 15 "$lab" >/dev/null 2>&1; wait; }
    python3 - "$OUT/$lab.k6.out" <<'PY'
import re, sys
text = open(sys.argv[1]).read()
for line in text.splitlines():
    if line.lstrip().startswith('http_req_duration') and '{' not in line.split(':')[0]:
        m = re.search(r'p\(95\)=([\d.]+)(µs|ms|s)', line)
        if m:
            v = float(m.group(1)) * {'µs': 0.001, 'ms': 1.0, 's': 1000.0}[m.group(2)]
            print(f'{v:.2f}'); sys.exit(0)
print('NaN')
PY
    ;;
  endrun)  # endrun <label>: run 끝에 컨테이너 cpu.stat 의 throttle 증가량을 기록
    bash "$GATE" end "$TAG" "${2:?label}" | tee -a "$OUT/gate.log"
    ;;
  gate)  # gate <label>: run 시작 직전 판정(guard 0 + 스택 유휴 CPU 합 < VM CPU 25%). 결과 줄은 $OUT/gate.log 에도 남는다
    bash "$GATE" start "$TAG" "${2:?label}" "$LOCK_TAG" "${GATE_WAIT_S:-180}" | tee -a "$OUT/gate.log"
    exit "${PIPESTATUS[0]}"
    ;;
  seed)  # 원본에 항목 JOURNALS건 x 4 적재 + 투영에 같은 항목을 backfill(COPY)해 두 DB 를 같은 출발점에 둔다
    JOURNALS=${JOURNALS:-500000}; TAIL=${TAIL:-120000}
    [ -n "${SEED_RESUME:-}" ] || src -v journals="$JOURNALS" < "$HERE/compare/seed.sql" >/dev/null   # SEED_RESUME=1: 항목 적재 뒤 실패한 seed 의 나머지 단계만 재실행
    src -v tail="$TAIL" < "$HERE/compare/after-seed.sql"
    src -c "COPY (SELECT entry_id, seller_id, account_code, entry_side, amount_won, recorded_at, 0, 0 FROM settlement_entry WHERE seller_id IS NOT NULL) TO STDOUT" \
      | prj -c "COPY settlement_projection_entry (ledger_entry_id, seller_id, account_code, entry_side, amount_won, recorded_at, tx_id, event_seq) FROM STDIN"
    prj <<'SQL'
INSERT INTO settlement_projection_daily
SELECT seller_id, (recorded_at AT TIME ZONE 'UTC')::date, account_code, entry_side, sum(amount_won), count(*), 0
  FROM settlement_projection_entry GROUP BY 1, 2, 3, 4;
INSERT INTO settlement_projection_seller
SELECT seller_id,
  COALESCE(sum(CASE WHEN account_code = 'SELLER_PAYABLE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
  COALESCE(sum(CASE WHEN account_code = 'SELLER_RESERVE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
  COALESCE(sum(CASE WHEN account_code = 'PLATFORM_FEE' THEN CASE WHEN entry_side = 'CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), 0),
  0, max(recorded_at)
  FROM settlement_projection_entry GROUP BY seller_id;
VACUUM (ANALYZE);
SELECT 'projection_entries', count(*) FROM settlement_projection_entry;
SQL
    ;;
  enable)
    src -c "ALTER TABLE settlement_entry ENABLE TRIGGER settlement_entry_event_capture"
    mark "trigger_enabled"
    ;;
  load)  # load <tps> <seconds> <label> [clients]
    tps=$2; secs=$3; label=$4; clients=${5:-8}
    c cp "$HERE/compare/write.sql" postgres:/tmp/write.sql
    c exec -T postgres sh -c "rm -f /tmp/$label.*"
    mark "load_start label=$label tps=$tps seconds=$secs"
    c exec -T postgres pgbench -n -U atlas -d atlas -f /tmp/write.sql -c "$clients" -j 2 -R "$tps" -T "$secs" -l --log-prefix="/tmp/$label" | tee "$OUT/$label.pgbench.out"
    c exec -T postgres sh -c "cat /tmp/$label.[0-9]*" > "$OUT/$label.log"
    mark "load_end label=$label"
    ;;
  reads)  # reads <seconds> <rate> <label>
    secs=$2; rate=$3; label=$4
    mark "reads_start label=$label rate=$rate seconds=$secs"
    stack k6 "$TAG" "load-tests/event-platform/a-settlement-projection/projection-read.js" \
      -e READ_RATE="$rate" -e READ_DURATION="${secs}s" --summary-export "/results/eva-$label.json" | tee "$OUT/$label.k6.out"
    mark "reads_end label=$label"
    ;;
  verify)  # 원본 합계와 투영 합계를 판매자별로 직접 비교(대사 작업과 별개 경로)
    label=${2:-verify}
    drain "${DRAIN_TIMEOUT:-600}" | tee "$OUT/$label.drain"
    src -c "SELECT seller_id, SUM(CASE WHEN account_code='SELLER_PAYABLE' THEN CASE WHEN entry_side='CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END),
                   SUM(CASE WHEN account_code='SELLER_RESERVE' THEN CASE WHEN entry_side='CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END),
                   SUM(CASE WHEN account_code='PLATFORM_FEE' THEN CASE WHEN entry_side='CREDIT' THEN amount_won ELSE -amount_won END ELSE 0 END), count(*)
            FROM settlement_entry WHERE seller_id IS NOT NULL GROUP BY seller_id ORDER BY seller_id" > "$OUT/$label.src.txt"
    prj -c "SELECT s.seller_id, s.payable_won, s.reserve_won, s.fee_won, e.cnt FROM settlement_projection_seller s
            JOIN (SELECT seller_id, count(*) cnt FROM settlement_projection_entry GROUP BY seller_id) e USING (seller_id)
            ORDER BY s.seller_id" > "$OUT/$label.prj.txt"
    mism=$(diff "$OUT/$label.src.txt" "$OUT/$label.prj.txt" | grep -c '^[<>]' || true)
    echo "sellers_source=$(wc -l < "$OUT/$label.src.txt" | tr -d ' ') sellers_projection=$(wc -l < "$OUT/$label.prj.txt" | tr -d ' ') differing_lines=$mism"
    echo "source_entries=$(src -c "SELECT count(*) FROM settlement_entry WHERE seller_id IS NOT NULL") projection_entries=$(prj -c "SELECT count(*) FROM settlement_projection_entry")"
    echo "events=$(src -c "SELECT count(*) FROM settlement_entry_event") unevented_entries_after_trigger=$(src -c "SELECT count(*) FROM settlement_entry n WHERE n.seller_id IS NOT NULL AND n.entry_id >= uuidv7(interval '-1 day') AND NOT EXISTS (SELECT 1 FROM settlement_entry_event e WHERE e.ledger_entry_id=n.entry_id)")"
    echo "drift_rows=$(prj -c "SELECT count(*) FROM settlement_projection_drift")"
    ;;
  windows)  # 대사 구간이 한 번이라도 도는지(발행 후 일치 건수)
    prj -c "SELECT 'drift_rows', count(*) FROM settlement_projection_drift"
    ;;
  dup)  # dup <n>: relay cursor 를 n건 뒤로 되돌려 같은 이벤트를 다시 발행시킨다(재전달)
    n=${2:-2000}
    mark "dup_start n=$n"
    src -c "WITH c AS (SELECT last_tx_id, last_event_seq FROM settlement_entry_event_cursor WHERE consumer_group='kafka-relay'),
                 back AS (SELECT e.tx_id, e.event_seq FROM settlement_entry_event e, c WHERE (e.tx_id, e.event_seq) <= (c.last_tx_id, c.last_event_seq)
                          ORDER BY e.tx_id DESC, e.event_seq DESC OFFSET $n LIMIT 1)
            UPDATE settlement_entry_event_cursor u SET last_tx_id = back.tx_id, last_event_seq = back.event_seq FROM back WHERE u.consumer_group='kafka-relay' RETURNING 'cursor moved back $n'"
    ;;
  reverse)  # reverse <load_seconds>: relay lease 를 잡아 멈춘 채 신규 항목을 쌓고, eventSeq 내림차순으로 topic 에 직접 발행한 뒤 cursor 를 끝으로 옮긴다
    secs=${2:-20}
    src -c "UPDATE settlement_entry_event_cursor SET lease_token = gen_random_uuid(), lease_until = clock_timestamp() + interval '20 minutes' WHERE consumer_group='kafka-relay' RETURNING 'relay paused'"
    mark "reverse_load_start"
    "$0" load 100 "$secs" reverse
    sleep 3
    src -c "SELECT e.seller_id::text || '|' || jsonb_build_object('schemaVersion',1,'kind','ENTRY','ledgerEntryId',e.ledger_entry_id,
              'sellerId',e.seller_id,'journalId',n.journal_id,'accountCode',n.account_code,'entrySide',n.entry_side,'amountWon',n.amount_won,
              'recordedAt',to_char(n.recorded_at AT TIME ZONE 'UTC','YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"'),
              'txId',e.tx_id::text::bigint,'eventSeq',e.event_seq,
              'occurredAt',to_char(e.occurred_at AT TIME ZONE 'UTC','YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"'))::text
            FROM settlement_entry_event e JOIN settlement_entry n ON n.entry_id = e.ledger_entry_id, settlement_entry_event_cursor c
            WHERE c.consumer_group='kafka-relay' AND (e.tx_id, e.event_seq) > (c.last_tx_id, c.last_event_seq)
            ORDER BY e.tx_id DESC, e.event_seq DESC" > "$OUT/reverse.events.txt"
    echo "reversed_events=$(wc -l < "$OUT/reverse.events.txt" | tr -d ' ')"
    c exec -T kafka-1 /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka-1:9092 --topic "$TOPIC" \
      --producer-property acks=all --property parse.key=true --property 'key.separator=|' < "$OUT/reverse.events.txt"
    src -c "UPDATE settlement_entry_event_cursor c SET (last_tx_id, last_event_seq) = (SELECT tx_id, event_seq FROM settlement_entry_event ORDER BY tx_id DESC, event_seq DESC LIMIT 1),
              lease_token = NULL, lease_until = NULL WHERE c.consumer_group='kafka-relay' RETURNING 'cursor moved to end, relay resumed'"
    mark "reverse_end"
    ;;
  stop-consumers) mark "consumers_stop"; c stop projection-1 projection-2 ;;
  start-consumers) c start projection-1 projection-2; mark "consumers_start" ;;
  stop-broker) mark "broker_stop n=${2:-2}"; c stop "kafka-${2:-2}" ;;
  start-broker) c start "kafka-${2:-2}"; mark "broker_start n=${2:-2}" ;;
  drain) drain "${2:-600}" ;;
  mark) shift; mark "$*" ;;
  down) stack down "$TAG" ;;
  *) sed -n 1,8p "$0"; exit 2 ;;
esac
