#!/usr/bin/env bash
# 시나리오 C(EXP-191) 한 run: 초기화, 부하, 장애 주입, drain 대기, 계수까지 하고 결과 JSON 한 줄을 stdout 으로 낸다.
#
#   scenario.sh <tag> <name> [인자]
#   name: peak | burst | kill9 <consumer> | relaykill | rebalance | broker | provider | dup | poison | saturate | baseline | dbsaturate
#   dbsaturate: DB worker 경로(relay 끔, EV_DB_WORKER=true)의 처리율 μ. 알림 SAT_NOTIF(기본 600)건/s 를 SAT_SECS(기본 5)초 넣고 outbox 가 빌 때까지의 시간을 잰다(#1257).
#   relaykill: peak 와 같은 부하 중 20초에 앱 JVM(relay 를 가진 application)을 kill -9. relay 의 at-least-once 재전송이 inbox 에서 걸러지는지 중복 메일로 센다(#1259).
#   RUN_NOTE: 결과 JSON 의 config 필드에 그대로 적는다(예: consumer thread 수, worker batch 와 poll 간격).
#
# 스택은 stack.sh 로 미리 띄운다(README 주석: compose.c.yaml). EV_COMPOSE_FILES, EV_PROFILES 는 띄운 때와 같게 둔다.
# 원자료(lag csv, load json, report json)는 저장소 밖 $ATLAS_EVIDENCE_CACHE/out/<tag>/results 에 둔다.
# 스택은 `bash load-tests/event-platform/run-gate.sh pre <tag>` 통과 뒤에 띄우고, 시드 후 `bash c-notification-consumer/warm-window.sh` 를 윈도로 하는 `run-gate.sh warmup c1 8 -- ...` 로 부하 워밍업을 한다(#1255 교정).
source "$(dirname "${BASH_SOURCE[0]}")/../../lib/atlas-local.sh"
set -uo pipefail
cd "$(dirname "$0")/../../.."
tag="${1:?tag}"; name="${2:?name}"; shift 2
H="python3 load-tests/event-platform/c-notification-consumer/harness.py $tag"
cache="${ATLAS_EVIDENCE_CACHE:-$ATLAS_LOCAL/cache/evidence}/out/$tag/results"
mkdir -p "$cache"
run="$name-$(date +%H%M%S)"
dc() { bash load-tests/evidence/stack.sh compose "$tag" "$@"; }
kexec() { dc exec -T kafka-1 "$@"; }
now_ms() { python3 -c 'import time; print(int(time.time()*1000))'; }
load1() { uptime | sed 's/.*load averages*: *//' | cut -d' ' -f1 | tr -d ','; }
container() { dc ps --format '{{.Name}}' "$1" | head -1; }
# cgroup cpu.stat 의 usage_usec 를 이 스택 컨테이너마다 읽는다(#1257: 앱 JVM CPU 만 비교하면 소비 작업이 옮겨 간 consumer JVM 의 CPU 가 빠진다).
cpu_usage_snapshot() {
  local id name raw
  for id in $(docker ps -q --filter "label=atlasexp=$tag"); do
    name="$(docker inspect -f '{{.Name}}' "$id" | tr -d /)"
    raw="$(docker exec "$id" cat /sys/fs/cgroup/cpu.stat 2>/dev/null | awk '$1=="usage_usec"{print $2}')"
    printf '%s %s\n' "$name" "${raw:-0}"
  done
}

NOTIF=200 AUDIT=300 SECS=60
case "$name" in
  baseline) NOTIF=${PEAK_NOTIF:-200}; AUDIT=${PEAK_AUDIT:-300}; SECS=${PEAK_SECS:-60} ;;   # peak 와 같은 도착률(H9 는 같은 부하 대조)
  # peak: 도착률을 PEAK_NOTIF, PEAK_AUDIT, PEAK_SECS 로 바꾼다(#1255). saturate 로 잰 처리율 μ 의 0.5배(ρ >= 1 이면 0.7배로 낮춰 재실행)로 두어 ρ < 1 인 구간에서 재야 p99 가 run 길이(60초)의 인공물이 되지 않는다.
  peak|rebalance|relaykill) NOTIF=${PEAK_NOTIF:-200}; AUDIT=${PEAK_AUDIT:-300}; SECS=${PEAK_SECS:-60} ;;
  broker) NOTIF=${BROKER_NOTIF:-200}; AUDIT=${BROKER_AUDIT:-300}; SECS=${BROKER_SECS:-120} ;;
  provider) NOTIF=100 AUDIT=0 SECS=90 ;;
  poison) NOTIF=100 AUDIT=100 SECS=30 ;;
  dup) NOTIF=${DUP_NOTIF:-100} AUDIT=0 SECS=${DUP_SECS:-10} ;;
  saturate) NOTIF=600 AUDIT=0 SECS=5 ;;
  dbsaturate) NOTIF=${SAT_NOTIF:-600}; AUDIT=0; SECS=${SAT_SECS:-5} ;;
  burst) ;;
esac

# 시작 게이트(#1255 교정, 정본은 load-tests/event-platform/run-gate.sh): 호스트와 VM load1 은 기록만 하고, guard 종료코드 0 과 이 스택 컨테이너의 유휴 CPU 합이
# VM CPU 의 25% 미만일 때 시작한다. EV_GATE_WAIT_S(기본 180)초 안에 못 넘기면 이 run 은 폐기(종료코드 3). 잠금 tag 는 EV_LOCK_TAG(기본 스택 tag).
vmload() { colima ssh -- cat /proc/loadavg 2>/dev/null | cut -d' ' -f1; }
gate_line="$(bash load-tests/event-platform/run-gate.sh start "$tag" "$run" "${EV_LOCK_TAG:-$tag}" "${EV_GATE_WAIT_S:-180}")"; gate_rc=$?
if [[ $gate_rc != 0 ]]; then
  python3 -c 'import json,sys; print(json.dumps({"run": sys.argv[1], "discarded": True, "gate_rc": int(sys.argv[2]), "gate": sys.argv[3], "load1_start": sys.argv[4]}, ensure_ascii=False))' "$run" "$gate_rc" "$gate_line" "$(load1)"
  exit 3
fi
export EV_GATE_LINE="$gate_line"
$H reset >/dev/null
start_load1="$(load1)"
start_vm_load1="$(vmload)"
accounts="$(bash load-tests/evidence/stack.sh psql "$tag" -c 'SELECT count(*) FROM ev_account')"
t0="$(now_ms)"
$H watch 1800 "$cache/$run.lag.csv" &
watch_pid=$!
trap 'kill $watch_pid 2>/dev/null' EXIT
dlq_before="$($H offsets atlas.notification.events.dlq | python3 -c 'import json,sys; print(sum(json.load(sys.stdin).values()))')"
$H offsets atlas.notification.events > "$cache/$run.before.json"
$H offsets atlas.notification.events.dlq > "$cache/$run.dlqbefore.json"

probe_pid=""
if [[ "$name" == "peak" || "$name" == "baseline" ]]; then
  $H probe "$SECS" 20 > "$cache/$run.probe.json" &
  probe_pid=$!
fi

if [[ "$name" == "burst" && "${accounts:-0}" -lt 48000 ]]; then
  echo "{\"run\":\"$run\",\"invalid\":\"ev_account $accounts < 48000(burst 알림 요청 건수)\"}"; exit 4
fi
expected_notif=$((NOTIF * SECS)); expected_audit=$((AUDIT * SECS))
event_ms=""
cpu_t_begin="$(python3 -c 'import time; print(time.time())')"
cpu_begin="$(cpu_usage_snapshot)"
case "$name" in
  burst)
    # peak 30초, 3배 burst 60초, peak 30초. 계정은 겹치지 않게 1, 6001, 42001 부터 쓴다(합 48,000).
    ( $H load 200 300 30 1; $H load 600 900 60 6001; $H load 200 300 30 42001 ) > "$cache/$run.load.json" &
    expected_notif=$((200*30 + 600*60 + 200*30)); expected_audit=$((300*30 + 900*60 + 300*30))
    ;;
  *) $H load "$NOTIF" "$AUDIT" "$SECS" 1 > "$cache/$run.load.json" & ;;
esac
load_pid=$!

case "$name" in
  kill9)
    sleep 20; victim="$(container "${1:?consumer service}")"; event_ms="$(now_ms)"
    docker kill -s KILL "$victim" >/dev/null ;;
  relaykill)
    sleep 20; victim="$(container application)"; event_ms="$(now_ms)"
    docker kill -s KILL "$victim" >/dev/null ;;
  rebalance)
    sleep 15; event_ms="$(now_ms)"; dc stop consumer-3 >/dev/null
    sleep 15
    # ATLAS_APP_IMAGE 가 없으면 compose 가 consumer-4 를 새로 빌드하려다 조용히 실패한다(#1255 C-1 에서 확인): 실행 중인 consumer-1 의 이미지를 쓰고 --no-build 로 올린다.
    ATLAS_APP_IMAGE="${ATLAS_APP_IMAGE:-$(docker inspect --format '{{.Config.Image}}' "$(container consumer-1)")}" \
      EV_PROFILES="${EV_PROFILES:-} consumer-scale" bash load-tests/evidence/stack.sh compose "$tag" up -d --no-build consumer-4 >/dev/null 2>&1 ;;
  broker)
    sleep 20; event_ms="$(now_ms)"; dc stop kafka-2 >/dev/null
    sleep "${BROKER_STOP_SECS:-60}"; dc start kafka-2 >/dev/null ;;
  provider)
    sleep 15; event_ms="$(now_ms)"; $H toxic add "${PROVIDER_DELAY_MS:-8000}"
    sleep 30; $H toxic remove ;;
  poison)
    sleep 8; event_ms="$(now_ms)"
    {
      for n in 1 2; do echo "ev-poison-$n|{not json"; done
      for n in 1 2 3; do
        echo "ev-poison-$((n+2))|{\"schemaVersion\":1,\"eventId\":\"poison-$n\",\"accountId\":\"00000000-0000-7000-8000-00000000000$n\",\"purpose\":\"EMAIL_VERIFICATION\",\"requestedAt\":\"2026-12-11T00:00:00Z\"}"
      done
    } | kexec /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka-1:9092 --topic atlas.notification.events \
        --property parse.key=true --property key.separator='|' ;;
esac

wait "$load_pid"
[[ -n "$probe_pid" ]] && wait "$probe_pid"
cpu_t_end="$(python3 -c 'import time; print(time.time())')"
cpu_end="$(cpu_usage_snapshot)"
if [[ "$name" == "baseline" || "$name" == "dbsaturate" ]]; then
  drain="$($H wait 0 0 "${DRAIN_LIMIT:-300}")"
else
  drain="$($H wait "$expected_notif" "$expected_audit" "${DRAIN_LIMIT:-300}")"
fi
sleep 5
if [[ "$name" == "provider" ]]; then
  # 원인(응답 지연)을 푼 뒤 이 run 에서 DLQ 로 간 record 를 원래 topic 으로 되돌리고 다시 drain 을 기다린다.
  $H replay atlas.notification.events.dlq "$cache/$run.dlqbefore.json" 1 atlas.notification.events > "$cache/$run.dlqreplay.json"
  drain="$($H wait "$expected_notif" "$expected_audit" 300)"
  sleep 5
fi
t1="$(now_ms)"
EV_THROTTLE="$(bash load-tests/event-platform/run-gate.sh end "$tag" "$run" | head -1)"; export EV_THROTTLE
sleep 6
failed_json="$($H failed "$t0")"
cpu_json="[]"
if [[ "$name" == "peak" || "$name" == "baseline" ]]; then
  cpu_json="$($H prom "$t0" "$t1" 'avg(process_cpu_usage{job="Atlas-application"})')"
fi

db_outcomes="[]"
if [[ "$name" == "baseline" || "$name" == "dbsaturate" ]]; then
  db_outcomes="$($H prom "$t0" "$t1" 'sum by (outcome) (atlas_account_notification_outcomes_total)')"
fi
cpu_json_cores="$(python3 - "$cpu_t_begin" "$cpu_t_end" <<PYC
import json, sys
t0, t1 = float(sys.argv[1]), float(sys.argv[2])
def load(text):
    return {line.split()[0]: int(line.split()[1]) for line in text.strip().splitlines() if line.strip()}
b, e = load('''$cpu_begin'''), load('''$cpu_end''')
wall = max(t1 - t0, 1e-9)
cores = {name: round((e[name] - b[name]) / 1e6 / wall, 3) for name in e if name in b}
jvm = round(sum(v for k, v in cores.items() if k.startswith(('application', 'consumer')) or '-application' in k or '-consumer' in k), 3)
print(json.dumps({"window_s": round(wall, 1), "cores": cores, "jvm_cores_sum": jvm, "stack_cores_sum": round(sum(cores.values()), 3)}))
PYC
)"
extra=""
[[ "$name" == "provider" ]] && dlq_mid="$($H offsets atlas.notification.events.dlq | python3 -c 'import json,sys; print(sum(json.load(sys.stdin).values()))')"
dlq_after="$($H offsets atlas.notification.events.dlq | python3 -c 'import json,sys; print(sum(json.load(sys.stdin).values()))')"
case "$name" in
  poison|provider) extra=",\"dlq_added\":$((dlq_after - dlq_before))" ;;
esac
if [[ "$name" == "dup" ]]; then
  # 처리가 끝난 이벤트의 record 를 2회 더 발행한다. 메일이 늘면 안 되고 duplicate 결과가 2배수만큼 늘어야 한다.
  before_dup="$($H prom "$t0" "$(now_ms)" 'sum(atlas_notification_consumer_outcomes_total{outcome="duplicate"})' | python3 -c 'import json,sys; d=json.load(sys.stdin); print(int(d[0]["last"]) if d else 0)')"
  $H replay atlas.notification.events "$cache/$run.before.json" "${DUP_REPLAY:-2}" atlas.notification.events > "$cache/$run.replay.json"
  sleep 20
  after_dup="$($H prom "$t0" "$(now_ms)" 'sum(atlas_notification_consumer_outcomes_total{outcome="duplicate"})' | python3 -c 'import json,sys; d=json.load(sys.stdin); print(int(d[0]["last"]) if d else 0)')"
  extra=",\"replayed\":$(cat "$cache/$run.replay.json"),\"duplicate_outcomes_added\":$((after_dup - before_dup))"
fi
if [[ "$name" == "poison" ]]; then
  # 없는 계정으로 DLQ 에 간 3건의 원인(계정 없음)을 고친 뒤 DLQ 의 같은 record 를 원래 topic 으로 되돌린다. 깨진 payload 2건은 되돌리지 않는다.
  for n in 1 2 3; do
    bash load-tests/evidence/stack.sh psql "$tag" -c "INSERT INTO user_account(account_id, email, password_hash) VALUES ('00000000-0000-7000-8000-00000000000$n', 'poison-$n@load.test', 'x') ON CONFLICT DO NOTHING" >/dev/null
  done
  $H replay atlas.notification.events.dlq - 1 atlas.notification.events '"poison-' > "$cache/$run.dlqreplay.json"
  sleep 20
  mails="$(for n in 1 2 3; do $H mailto "poison-$n@load.test"; done | paste -sd, -)"
  extra="$extra,\"dlq_replay\":$(cat "$cache/$run.dlqreplay.json"),\"poison_replay_mails_per_account\":[${mails}]"
fi

report="$($H report "$expected_notif")"
printf '%s' "$report" > "$cache/$run.report.json"
analysis="{}"
if [[ -n "$event_ms" ]]; then
  analysis="$($H analyze "$cache/$run.lag.csv" "$event_ms" "${EXPECT_MEMBERS:-3}")"
  printf '%s' "$analysis" > "$cache/$run.analysis.json"
  $H rebalance "$event_ms" > "$cache/$run.rebalance.json"
  echo "$event_ms" > "$cache/$run.event_ms"
fi
python3 - "$run" "$start_load1|$start_vm_load1|$accounts|$failed_json|$cpu_json" "$(load1)" "$t0" "$t1" "$expected_notif" "$expected_audit" "$drain" "$extra" "$cache/$run.report.json" "$cache/$run.probe.json" "$cpu_json_cores" "$db_outcomes" "${RUN_NOTE:-}" <<'PY'
import json, os, sys
run, l0pack, l1, t0, t1, en, ea, drain, extra, report_path, probe_path, cpu_cores, db_outcomes, note = sys.argv[1:]
report = json.load(open(report_path))
l0, vm0, accounts, failed, cpu = l0pack.split("|", 4)
out = {"gate": os.environ.get("EV_GATE_LINE", ""), "throttle": os.environ.get("EV_THROTTLE", ""), "run": run, "load1_start": l0, "vm_load1_start": vm0, "ev_accounts": int(accounts), "failed": json.loads(failed),
       "app_cpu": json.loads(cpu), "load1_end": l1, "start_ms": int(t0), "end_ms": int(t1),
       "expected_notifications": int(en), "expected_audits": int(ea), "drain": json.loads(drain),
       "mails_total": report["mails_total"], "duplicate_mails": report["duplicate_mails"],
       "missing_mails": report["missing_mails"], "delay_s": report["delivery_delay_s"],
       "inbox": report["inbox_consumer_status_count_extra_attempts"],
       "cpu_load_window": json.loads(cpu_cores), "db_outcomes": json.loads(db_outcomes), "config": note}
if extra:
    out.update(json.loads("{" + extra.lstrip(",") + "}"))
reb = report_path.replace(".report.json", ".rebalance.json")
if os.path.exists(reb):
    out["rebalance"] = json.load(open(reb))
if os.path.exists(probe_path):
    out["probe"] = json.load(open(probe_path))
print(json.dumps(out))
PY
