#!/usr/bin/env bash
# EXP-190(#1259) 창 B-3 보충(두 번째 잠금): window-b3.sh c 가 후보 C 에서 연속 run 을 채우지 못했다(부하 워밍업 UNSTABLE 5회로 시도 한도 소진, C 2 run).
# 같은 데이터 볼륨의 스택을 다시 올려(stack_down 이 도중에 중단돼 볼륨은 남음) C run 3개(v-C-3~5)를 보충하고 후보 C 를 내린 뒤 Grafana 캡처,
# 정합 검사, 요약을 하고 스택을 삭제한다.
source "$(dirname "${BASH_SOURCE[0]}")/../../lib/atlas-local.sh"
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; ROOT="$(cd "$HERE/../../.." && pwd)"; cd "$ROOT" || exit 1
unset ATLAS_APP_IMAGE EV_TAG
TAG=evb; M=".omp/scripts/measure-lock.sh"
export EVB_OUT="${EVB_OUT:-$ATLAS_LOCAL/out/evb/b13}" EVB_COMMIT="${EVB_COMMIT:?}"
source "$HERE/env.sh" "$TAG"; source "$HERE/run-lib.sh"; source "$HERE/rerun-lib.sh"; source "$HERE/variants-lib.sh"
LOG="$EVB_OUT/window.log"
step() { echo "[$(date +%H:%M:%S)] $*" | tee -a "$LOG"; }
bash "$M" status | tee -a "$LOG"
bash "$M" acquire "$TAG" "${EVB_LOCK_MIN:-50}" || { echo "FAIL acquire"; exit 3; }
( while sleep 240; do bash "$M" heartbeat "$TAG"; done ) & HB=$!; disown "$HB"
finish() { kill "$HB" 2>/dev/null; step "release"; bash "$M" release "$TAG" | tee -a "$LOG"; }
trap finish EXIT
step "TOPUP start (lock acquired)"
PNG="${PNG:-$ATLAS_LOCAL/cache/evidence/png/1259-b}"; mkdir -p "$PNG"

bash load-tests/event-platform/run-gate.sh pre "$TAG" || { step "FAIL baseline"; exit 4; }
EVB_SC up -d --no-build postgres mailpit kafka-1 kafka-2 kafka-3 kafka-init prometheus grafana grafana-image-renderer node-exporter postgres-exporter kafka-exporter cadvisor > /dev/null 2>&1 || step "FAIL resume infra"
export EV_SRP_ENABLED=false EV_SRP_URL= EV_SQL_S1=false
EVB_SC up -d --no-build --force-recreate --no-deps application > /dev/null 2>&1 || step "FAIL resume app"
EVB_CAND=none; export EVB_VARIANT=none
app_variant A || step "FAIL app_variant A"
cand_up c || step "FAIL cand_up c"
export EVB_VARIANT=C
warm_pair indexer-os:8080 /api/read-model/products/search | tee -a "$LOG"
n=3; tries=0
while (( n <= 5 && tries < 5 )); do
  tries=$((tries+1)); if variant_run C "$n" > >(tee -a "$LOG") 2>&1; then n=$((n+1)); else sleep 20; fi
done
step "C top-up done n=$((n-1)) tries=$tries"
check_consistency b3-c os | tee -a "$LOG"
step "STATUS_BREAKDOWN"; python3 "$HERE/status-breakdown.py" "$EVB_OUT/marks.tsv" "$PROM" 2>&1 | tee "$EVB_OUT/status-breakdown.tsv" | tee -a "$LOG" > /dev/null
T0="$(awk -F'\t' '$3=="w0-1-start"{print $1}' "$EVB_OUT/marks.tsv" | head -1)"; T1="$(now_ms)"
cand_down all; EVB_CAND=none; sleep 5
for spec in "1 b3-search-p95" "7 b3-write-p95"; do
  set -- $spec
  RENDER_WIDTH=1200 RENDER_HEIGHT=500 bash load-tests/evidence/render-panel.sh atlas-b-catalog-read-model "$1" "$T0" "$T1" "$PNG/$2.png" 2>&1 | tail -1 | tee -a "$LOG"
done
python3 "$HERE/summarize-variants.py" "$EVB_OUT/variants.tsv" | tee "$EVB_OUT/summary.txt" | tee -a "$LOG" > /dev/null
step "range epoch ms $T0 .. $T1"
stack_down | tail -2 | tee -a "$LOG"
step "TOPUP end"
