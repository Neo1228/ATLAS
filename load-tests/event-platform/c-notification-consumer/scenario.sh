#!/usr/bin/env bash
# 시나리오 C(EXP-191) 한 run: 초기화, 부하, 장애 주입, drain 대기, 계수까지 하고 결과 JSON 한 줄을 stdout 으로 낸다.
#
#   scenario.sh <tag> <name> [인자]
#   name: peak | burst | kill9 <consumer> | rebalance | broker | provider | dup | poison | saturate | baseline
#
# 스택은 stack.sh 로 미리 띄운다(README 주석: compose.c.yaml). EV_COMPOSE_FILES, EV_PROFILES 는 띄운 때와 같게 둔다.
# 원자료(lag csv, load json, report json)는 저장소 밖 $ATLAS_EVIDENCE_CACHE/out/<tag>/results 에 둔다.
set -uo pipefail
cd "$(dirname "$0")/../../.."
tag="${1:?tag}"; name="${2:?name}"; shift 2
H="python3 load-tests/event-platform/c-notification-consumer/harness.py $tag"
cache="${ATLAS_EVIDENCE_CACHE:-$HOME/.cache/atlas-evidence}/out/$tag/results"
mkdir -p "$cache"
run="$name-$(date +%H%M%S)"
dc() { bash load-tests/evidence/stack.sh compose "$tag" "$@"; }
kexec() { dc exec -T kafka-1 "$@"; }
now_ms() { python3 -c 'import time; print(int(time.time()*1000))'; }
load1() { uptime | sed 's/.*load averages*: *//' | cut -d' ' -f1 | tr -d ','; }
container() { dc ps --format '{{.Name}}' "$1" | head -1; }

NOTIF=200 AUDIT=300 SECS=60
case "$name" in
  baseline) AUDIT=300 ;;
  broker) SECS=120 ;;
  provider) NOTIF=100 AUDIT=0 SECS=90 ;;
  poison) NOTIF=100 AUDIT=100 SECS=30 ;;
  dup) NOTIF=100 AUDIT=0 SECS=10 ;;
  saturate) NOTIF=600 AUDIT=0 SECS=5 ;;
  burst) ;;
esac

# clean 규칙: 시작 호스트 load1 이 8 미만일 때만 시작한다. 최대 180초 기다려도 8 이상이면 이 run 은 폐기(종료코드 3).
vmload() { colima ssh -- cat /proc/loadavg 2>/dev/null | cut -d' ' -f1; }
for _ in $(seq 1 18); do
  [[ "$(load1)" == "" ]] && break
  awk -v l="$(load1)" 'BEGIN{exit !(l < 8)}' && break
  sleep 10
done
if ! awk -v l="$(load1)" 'BEGIN{exit !(l < 8)}'; then
  echo "{\"run\":\"$run\",\"discarded\":true,\"load1_start\":\"$(load1)\"}"
  exit 3
fi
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
  rebalance)
    sleep 15; event_ms="$(now_ms)"; dc stop consumer-3 >/dev/null
    sleep 15
    EV_PROFILES="${EV_PROFILES:-} consumer-scale" bash load-tests/evidence/stack.sh compose "$tag" up -d consumer-4 >/dev/null 2>&1 ;;
  broker)
    sleep 20; event_ms="$(now_ms)"; dc stop kafka-2 >/dev/null
    sleep 60; dc start kafka-2 >/dev/null ;;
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
if [[ "$name" == "baseline" ]]; then
  drain="$($H wait 0 0 300)"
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
sleep 6
failed_json="$($H failed "$t0")"
cpu_json="[]"
if [[ "$name" == "peak" || "$name" == "baseline" ]]; then
  cpu_json="$($H prom "$t0" "$t1" 'avg(process_cpu_usage{job="atlas-application"})')"
fi

extra=""
[[ "$name" == "provider" ]] && dlq_mid="$($H offsets atlas.notification.events.dlq | python3 -c 'import json,sys; print(sum(json.load(sys.stdin).values()))')"
dlq_after="$($H offsets atlas.notification.events.dlq | python3 -c 'import json,sys; print(sum(json.load(sys.stdin).values()))')"
case "$name" in
  poison|provider) extra=",\"dlq_added\":$((dlq_after - dlq_before))" ;;
esac
if [[ "$name" == "dup" ]]; then
  # 처리가 끝난 이벤트의 record 를 2회 더 발행한다. 메일이 늘면 안 되고 duplicate 결과가 2배수만큼 늘어야 한다.
  before_dup="$($H prom "$t0" "$(now_ms)" 'sum(atlas_notification_consumer_outcomes_total{outcome="duplicate"})' | python3 -c 'import json,sys; d=json.load(sys.stdin); print(int(d[0]["last"]) if d else 0)')"
  $H replay atlas.notification.events "$cache/$run.before.json" 2 atlas.notification.events > "$cache/$run.replay.json"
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
python3 - "$run" "$start_load1|$start_vm_load1|$accounts|$failed_json|$cpu_json" "$(load1)" "$t0" "$t1" "$expected_notif" "$expected_audit" "$drain" "$extra" "$cache/$run.report.json" "$cache/$run.probe.json" <<'PY'
import json, os, sys
run, l0pack, l1, t0, t1, en, ea, drain, extra, report_path, probe_path = sys.argv[1:]
report = json.load(open(report_path))
l0, vm0, accounts, failed, cpu = l0pack.split("|", 4)
out = {"run": run, "load1_start": l0, "vm_load1_start": vm0, "ev_accounts": int(accounts), "failed": json.loads(failed),
       "app_cpu": json.loads(cpu), "load1_end": l1, "start_ms": int(t0), "end_ms": int(t1),
       "expected_notifications": int(en), "expected_audits": int(ea), "drain": json.loads(drain),
       "mails_total": report["mails_total"], "duplicate_mails": report["duplicate_mails"],
       "missing_mails": report["missing_mails"], "delay_s": report["delivery_delay_s"],
       "inbox": report["inbox_consumer_status_count_extra_attempts"]}
if extra:
    out.update(json.loads("{" + extra.lstrip(",") + "}"))
reb = report_path.replace(".report.json", ".rebalance.json")
if os.path.exists(reb):
    out["rebalance"] = json.load(open(reb))
if os.path.exists(probe_path):
    out["probe"] = json.load(open(probe_path))
print(json.dumps(out))
PY
