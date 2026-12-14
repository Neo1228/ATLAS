#!/usr/bin/env bash
# 이슈 #1259 시나리오 C 측정 창(EXP-191 "재이행 4차"). 잠금을 한 번 잡은 뒤 단계별로 부른다. 앱 이미지와 도착률은 재이행 3차(window-1257.sh)와 같다.
#
#   window-1259.sh up                  DB worker 경로, 출하 기본값(batch 20, poll 1 s)으로 스택 기동, seed 50000, 부하 워밍업
#   window-1259.sh dbdefault           출하 기본값 DB worker saturate 1 run(알림 3,000건 5초 주입). 같은 스택에서 부르면 run 이 늘어난다
#   window-1259.sh dbtuned             batch 500, poll 100 ms 로 앱 2대를 다시 띄우고 부하 워밍업 뒤 baseline 1 run(알림 130건/s + 감사 100건/s, 같은 창 비교용)
#   window-1259.sh kswitch 4           Kafka 경로로 전환(relay 켬, DB worker 끔, consumer 3대 x thread 4), lag 0 대기, 부하 워밍업
#   window-1259.sh ksat 4              Kafka 경로 saturate 1 run(알림 3,000건 5초 주입, 이 창의 μ)
#   window-1259.sh peak on|off         Kafka 경로 peak 1 run. on 은 알림 130건/s + 감사 100건/s, off 는 감사 0건/s(감사 처리 비용 분리)
#   window-1259.sh dbafter             (이슈 #1261) Kafka 셀 뒤 consumer 를 멈추고 DB worker 경로로 전환, 부하 워밍업, baseline 1 run
#   window-1259.sh down                스택 down
#
#   window-1259.sh kup 4              (KDB=1) Kafka 경로로 바로 기동(consumer 는 EV_CONSUMER_DB_HOST 의 DB), seed 50000, lag 0, 부하 워밍업
#   window-1259.sh kdbswitch          (KDB=1) consumer 를 postgres-c 로 다시 띄우고 계정 사본 복사, lag 0, 부하 워밍업. 이 호출 전에 EV_CONSUMER_DB_HOST=postgres-c EV_INBOX_SERVICE=postgres-c 를 export
#   window-1259.sh dup                알림 1,000건 처리 뒤 같은 record 를 2회 더 발행(중복 메일 0건 기대)
#   window-1259.sh relaykill          peak 부하 중 relay 를 가진 앱 JVM 하나를 kill -9
# 잠금 acquire, release 와 25분 heartbeat 는 README 공통 절차대로 호출하는 쪽이 한다(이 스크립트는 run 마다 heartbeat 를 한 번 보낸다).
# 결과 JSON 은 $OUT/results.jsonl, 폐기 run 은 $OUT/discarded.jsonl, 단계 시각은 $OUT/marks.tsv 에 쌓인다(모두 저장소 밖).
source "$(dirname "${BASH_SOURCE[0]}")/../../lib/atlas-local.sh"
set -uo pipefail
cd "$(dirname "$0")/../../.."
TAG=c1
C=load-tests/event-platform/c-notification-consumer
S="bash load-tests/evidence/stack.sh"
M=.omp/scripts/measure-lock.sh
COMMIT="$(git rev-parse f755af03d970)"
export ATLAS_APP_IMAGE="atlas-application:ev-f755af03d970"
OUT="${OUT:-$ATLAS_LOCAL/out/c1/1259}"; mkdir -p "$OUT"
export DOCKER_HOST="${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}"
export EV_COMPOSE_FILES="$PWD/load-tests/event-platform/compose.kafka.yaml:$PWD/$C/compose.c.yaml"
# K-DB 변형(창 2): KDB=1 이면 consumer 전용 PostgreSQL(postgres-c) 오버레이를 붙인다. 같은 DB 통제군은 EV_CONSUMER_DB_HOST=postgres(기본), K-DB 는 postgres-c 와 EV_INBOX_SERVICE=postgres-c 를 호출 쪽에서 export 한다.
[[ "${KDB:-0}" == 1 ]] && export EV_COMPOSE_FILES="$EV_COMPOSE_FILES:$PWD/$C/compose.kdb.yaml"
export ATLAS_SMTP_HOST=toxiproxy ATLAS_SMTP_PORT=11026 EV_LOCK_TAG=$TAG
# 같은 도착률: 직전 재이행 peak(2차)와 동일. ev_load 는 100 ms 마다 도착률 ÷ 10 의 정수 건을 넣는다.
export PEAK_NOTIF=130 PEAK_AUDIT=100 PEAK_SECS=60   # 감사 제외 run 은 peak off 가 PEAK_AUDIT=0 으로 덮어쓴다

db_env() { export EV_PROFILES="fault" EV_RELAY_ENABLED=false EV_DB_WORKER=true EV_DB_WORKER_BATCH="${1:-500}" EV_DB_WORKER_POLL="${2:-PT0.1S}"; }
kafka_env() { export EV_PROFILES="consumer fault" EV_RELAY_ENABLED=true EV_DB_WORKER=false EV_CONSUMER_CONCURRENCY="$1"; }
app_ready() {   # application 의 health 가 UP 이 되고 application-2 도 같은 시간 안에 기동하도록 8초 더 기다린다
  for _ in $(seq 1 90); do curl -fsS -o /dev/null --max-time 2 "http://127.0.0.1:${EV_MGMT_PORT:-28181}/actuator/health" && { sleep 8; return 0; }; sleep 2; done
  return 1
}
warm() { bash load-tests/event-platform/run-gate.sh warmup $TAG 8 -- bash $C/warm-window.sh $TAG; }

summary() {
  python3 - "$1" <<'PY'
import json, sys
d = json.loads(sys.argv[1].strip().splitlines()[-1])
if d.get("discarded"):
    print("DISCARD", d.get("run"), d.get("gate_rc"), d.get("gate"))
    raise SystemExit
dl = d.get("delay_s") or {}
cpu = d.get("cpu_load_window") or {}
drain = d.get("drain") or {}
print(json.dumps({"run": d["run"], "config": d.get("config"), "load1": d.get("load1_start"), "gate": (d.get("gate") or "")[:40], "throttle": (d.get("throttle") or "")[:60],
                  "mails": f'{d.get("mails_total")}/{d.get("expected_notifications")}', "dup": d.get("duplicate_mails"), "missing": d.get("missing_mails"),
                  "p50": dl.get("p50"), "p99": dl.get("p99"), "max": dl.get("max"), "drain_s": drain.get("seconds"), "drained": drain.get("drained"),
                  "jvm_cores": cpu.get("jvm_cores_sum"), "stack_cores": cpu.get("stack_cores_sum"), "app_cpu": d.get("app_cpu")}, ensure_ascii=False))
PY
}

# cell <name> <note>: 게이트 폐기(종료코드 3)는 최대 3회까지 같은 셀을 다시 한다.
cell() {
  local name="$1" note="$2" line rc try
  for try in 1 2 3; do
    bash $M heartbeat $TAG >/dev/null 2>&1
    line="$(RUN_NOTE="$note" bash $C/scenario.sh $TAG "$name")"; rc=$?
    if [[ $rc == 0 ]]; then printf '%s\n' "$line" | tail -1 >> "$OUT/results.jsonl"; summary "$line"; return 0; fi
    if [[ $rc == 3 ]]; then printf '%s\n' "$line" | tail -1 >> "$OUT/discarded.jsonl"; echo "DISCARD try=$try"; summary "$line"; continue; fi
    echo "FAIL rc=$rc $line" | tail -3; return $rc
  done
  return 3
}

mark() { printf '%s\t%s\t%s\n' "$(date +%s)" "$1" "${2:-}" >> "$OUT/marks.tsv"; }

case "${1:-}" in
  up)
    mark up-start
    db_env 20 PT1S
    bash load-tests/event-platform/run-gate.sh pre $TAG || exit $?
    $S up $TAG "$COMMIT" || exit $?
    python3 $C/harness.py $TAG seed 50000 || exit $?
    mark warm-start db-default
    WARM_PATH=db warm
    mark warm-end db-default
    ;;
  dbdefault)
    db_env 20 PT1S
    mark dbdefault-start
    SAT_NOTIF=600 SAT_SECS=5 cell dbsaturate "DB worker 출하 기본값 batch 20 poll 1s worker thread 2 (JVM 2 x 1) 알림 3,000건 5초 주입"
    mark dbdefault-end
    ;;
  dbtuned)
    db_env 500 PT0.1S
    mark dbtuned-start
    $S compose $TAG up -d --no-build --force-recreate application application-2 >/dev/null 2>&1; app_ready
    WARM_PATH=db warm
    cell baseline "DB worker batch 500 poll 100ms worker thread 2 (JVM 2 x 1) 알림 130건/s + 감사 100건/s(감사 소비 0건)"
    mark dbtuned-end
    ;;
  dbbase)
    db_env 500 PT0.1S
    mark dbbase-start; cell baseline "DB worker batch 500 poll 100ms worker thread 2 (JVM 2 x 1) 알림 130건/s + 감사 100건/s(감사 소비 0건), 같은 스택 둘째 run"; mark dbbase-end
    ;;
  kswitch)
    kafka_env "${2:?thread per JVM}"
    mark kswitch-start
    $S compose $TAG up -d --no-build --force-recreate application application-2 consumer-1 consumer-2 consumer-3 >/dev/null 2>&1; app_ready
    python3 $C/harness.py $TAG lag0 240
    warm
    python3 $C/harness.py $TAG lag0 120
    mark kswitch-end
    ;;
  ksat)
    kafka_env "${2:?thread per JVM}"
    mark ksat-start
    cell saturate "Kafka consumer 3 JVM x thread $2 = $((3 * $2)) thread, 알림 3,000건 5초 주입"
    mark ksat-end
    ;;
  peak)
    kafka_env 4
    case "${2:?on|off}" in
      on) mark peak-on-start; PEAK_AUDIT=100 cell peak "Kafka consumer 3 JVM x thread 4 = 12 thread, 알림 130건/s + 감사 100건/s(감사 포함)"; mark peak-on-end ;;
      off) mark peak-off-start; PEAK_AUDIT=0 cell peak "Kafka consumer 3 JVM x thread 4 = 12 thread, 알림 130건/s + 감사 0건/s(감사 제외)"; mark peak-off-end ;;
      *) exit 2 ;;
    esac
    ;;
  kup)
    kafka_env "${2:?thread per JVM}"
    mark kup-start
    bash load-tests/event-platform/run-gate.sh pre $TAG || exit $?
    $S up $TAG "$COMMIT" || exit $?
    python3 $C/harness.py $TAG seed 50000 || exit $?
    app_ready
    python3 $C/harness.py $TAG lag0 240
    warm
    python3 $C/harness.py $TAG lag0 120
    mark kup-end
    ;;
  kdbswitch)
    kafka_env 4
    mark kdbswitch-start
    $S compose $TAG up -d --no-build --force-recreate consumer-1 consumer-2 consumer-3 >/dev/null 2>&1
    for _ in $(seq 1 90); do
      [[ "$($S compose $TAG exec -T postgres-c psql -XAt -U atlas -d atlas -c "SELECT to_regclass('public.event_inbox') IS NOT NULL AND to_regclass('public.user_account') IS NOT NULL" 2>/dev/null)" == t ]] && break; sleep 2
    done
    $S compose $TAG exec -T postgres pg_dump -a -t user_account -U atlas atlas | $S compose $TAG exec -T postgres-c psql -XAt -q -U atlas -d atlas >/dev/null
    $S compose $TAG exec -T postgres-c psql -XAt -U atlas -d atlas -c "SELECT 'consumer_db_user_account=' || count(*) FROM user_account"
    sleep 20
    python3 $C/harness.py $TAG lag0 120
    warm
    python3 $C/harness.py $TAG lag0 120
    mark kdbswitch-end
    ;;
  dup)
    kafka_env 4
    mark dup-start; cell dup "Kafka consumer 3 JVM x thread 4, 알림 1,000건 처리 뒤 같은 record 2회 재발행, consumer DB=${EV_CONSUMER_DB_HOST:-postgres}"; mark dup-end
    ;;
  relaykill)
    kafka_env 4
    mark relaykill-start; PEAK_AUDIT=100 cell relaykill "Kafka consumer 3 JVM x thread 4, 알림 130건/s + 감사 100건/s 중 20초에 application(relay) kill -9, consumer DB=${EV_CONSUMER_DB_HOST:-postgres}"; $S compose $TAG up -d --no-build application >/dev/null 2>&1; app_ready; mark relaykill-end
    ;;
  dbafter)
    # 이슈 #1261: Kafka 셀을 끝낸 같은 스택에서 DB worker(batch 500, poll 100 ms) 경로로 전환해 baseline 1 run. 유휴 consumer JVM 이 JVM CPU 합에 섞이지 않게 먼저 멈춘다.
    mark dbafter-start
    kafka_env 4
    $S compose $TAG stop consumer-1 consumer-2 consumer-3 >/dev/null 2>&1
    db_env 500 PT0.1S
    $S compose $TAG up -d --no-build --force-recreate application application-2 >/dev/null 2>&1; app_ready
    WARM_PATH=db warm
    cell baseline "DB worker batch 500 poll 100ms worker thread 2 (JVM 2 x 1) 알림 130건/s + 감사 100건/s(감사 소비 0건), Kafka 셀 뒤 같은 스택(consumer JVM 정지)"
    mark dbafter-end
    ;;
  down)
    mark down
    $S down $TAG
    ;;
  *) sed -n 2,14p "$0"; exit 2 ;;
esac
