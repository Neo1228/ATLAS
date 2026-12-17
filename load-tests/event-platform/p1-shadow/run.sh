#!/usr/bin/env bash
# EDA P1 shadow 검증 하네스. 기존 시나리오 C(알림·감사 consumer group) 스택을 재사용한다.
#
#   run.sh up <commit>   P1 overlay로 스택 기동과 계정 seed. measure-lock 보유 뒤 호출한다.
#   run.sh round         duplicate 3,000, reverse replay, consumer 중지·재개, rebalance, broker pause, poison/DLQ replay
#   run.sh down          스택과 볼륨 정리
#
# 결과 JSON과 원자료는 $ATLAS_LOCAL/out/p1ev/round 에 둔다. 스택은 EV_COMPOSE_FILES와 EV_PROFILES를
# env로 고정한다. 실행 전에 `measure-lock.sh acquire p1ev 30`과 `run-gate.sh pre p1ev`가 필요하다.
source "$(dirname "${BASH_SOURCE[0]}")/../../lib/atlas-local.sh"
set -euo pipefail
cd "$(dirname "$0")/../../.."
REPO=$(pwd)
TAG=${TAG:-p1ev}
HERE=$REPO/load-tests/event-platform/p1-shadow
C=$REPO/load-tests/event-platform/c-notification-consumer
OUT=${OUT:-$ATLAS_LOCAL/out/p1ev/round}
export DOCKER_HOST=${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}
export EV_COMPOSE_FILES=${EV_COMPOSE_FILES:-$REPO/load-tests/event-platform/compose.kafka.yaml:$C/compose.c.yaml:$HERE/compose.p1.yaml}
export EV_PROFILES=${EV_PROFILES:-consumer}
export EV_LOCK_TAG=${EV_LOCK_TAG:-$TAG}
export ATLAS_EVIDENCE_CACHE=${ATLAS_EVIDENCE_CACHE:-$ATLAS_LOCAL/cache/evidence}
H="python3 $C/harness.py $TAG"
dc() { bash "$REPO/load-tests/evidence/stack.sh" compose "$TAG" "$@"; }
gate() { bash "$REPO/load-tests/event-platform/run-gate.sh" "$@"; }
mkdir -p "$OUT"

stop_resume() {
  local label=p1-stop-resume
  local before="$OUT/$label.before.json" loadj="$OUT/$label.load.json"
  gate start "$TAG" "$label" "$TAG" "${EV_GATE_WAIT_S:-180}" > "$OUT/$label.gate"
  $H reset >/dev/null
  $H offsets atlas.notification.events > "$before"
  $H load 100 100 20 1 > "$loadj" &
  local pid=$!
  sleep 5
  dc stop consumer-2 consumer-3 >/dev/null
  sleep 8
  dc start consumer-2 consumer-3 >/dev/null
  wait "$pid"
  $H wait 2000 2000 180 > "$OUT/$label.wait.json"
  $H report 2000 > "$OUT/$label.report.json"
  gate end "$TAG" "$label" > "$OUT/$label.gate.end"
  echo "STOP_RESUME $(cat "$OUT/$label.report.json" | python3 -c 'import json,sys; d=json.load(sys.stdin); print(json.dumps({k:d[k] for k in ("mails_total","duplicate_mails","missing_mails")}))')"
}

reverse_replay() {
  local label=p1-reverse
  local before="$OUT/$label.before.json" loadj="$OUT/$label.load.json"
  gate start "$TAG" "$label" "$TAG" "${EV_GATE_WAIT_S:-180}" > "$OUT/$label.gate"
  $H reset >/dev/null
  $H offsets atlas.notification.events > "$before"
  $H load 100 100 10 1 > "$loadj"
  $H wait 1000 1000 180 > "$OUT/$label.wait.json"
  $H report 1000 > "$OUT/$label.before-report.json"
  $H replay atlas.notification.events "$before" 1 atlas.notification.events "" reverse > "$OUT/$label.replay.json"
  sleep 15
  $H report 1000 > "$OUT/$label.after-report.json"
  gate end "$TAG" "$label" > "$OUT/$label.gate.end"
  echo "REVERSE $(cat "$OUT/$label.replay.json")"
}

metrics_snapshot() {
  local port=${EV_MGMT_PORT:-28181} prom=${EV_PROM_PORT:-29090}
  local out="$OUT/p1-metrics.txt"
  : > "$out"
  for q in \
    'sum by (topic) (atlas_event_dlq_records)' \
    'max by (topic) (atlas_event_dlq_oldest_age_seconds)' \
    'max(atlas_notification_relay_oldest_pending_age_seconds)' \
    'max(atlas_domain_audit_relay_oldest_lag_seconds)' \
    'sum(atlas_notification_consumer_outcomes_total)' \
    'histogram_quantile(0.99, sum by (le) (rate(atlas_notification_consumer_end_to_end_seconds_bucket[5m])))'; do
    printf '%s=' "$q" >> "$out"
    curl -fsS --get --data-urlencode "query=$q" "http://127.0.0.1:$prom/api/v1/query" | python3 -c 'import json,sys; d=json.load(sys.stdin); print(json.dumps(d.get("data",{}).get("result",[])))' >> "$out" || echo '[]' >> "$out"
  done
  curl -fsS "http://127.0.0.1:$port/actuator/prometheus" | grep -E '^(atlas_event_dlq_|atlas_notification_relay_oldest|atlas_domain_audit_relay_oldest)' > "$OUT/actuator-p1-metrics.txt" || true
}

case "${1:-}" in
  up)
    commit=${2:?usage: run.sh up <commit>}
    gate pre "$TAG"
    bash "$REPO/load-tests/evidence/stack.sh" up "$TAG" "$commit"
    $H seed 50000
    ;;
  round)
    echo "== duplicate 3000 =="
    DUP_REPLAY=3 PEAK_NOTIF=100 PEAK_AUDIT=100 PEAK_SECS=10 bash "$C/scenario.sh" "$TAG" dup | tee "$OUT/dup.json"
    echo "== reverse replay =="
    reverse_replay
    echo "== consumer stop/resume =="
    stop_resume
    echo "== rebalance =="
    PEAK_NOTIF=100 PEAK_AUDIT=100 PEAK_SECS=40 bash "$C/scenario.sh" "$TAG" rebalance | tee "$OUT/rebalance.json"
    echo "== broker pause =="
    BROKER_NOTIF=100 BROKER_AUDIT=100 BROKER_SECS=40 BROKER_STOP_SECS=20 bash "$C/scenario.sh" "$TAG" broker | tee "$OUT/broker.json"
    echo "== poison and DLQ replay =="
    bash "$C/scenario.sh" "$TAG" poison | tee "$OUT/poison.json"
    sleep 10
    metrics_snapshot
    echo "metrics=$OUT/p1-metrics.txt"
    ;;
  down)
    bash "$REPO/load-tests/evidence/stack.sh" down "$TAG"
    ;;
  *) sed -n 1,10p "$0"; exit 2 ;;
esac
