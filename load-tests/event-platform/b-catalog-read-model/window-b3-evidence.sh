#!/usr/bin/env bash
# EXP-190(#1259) GUI 증거 창: B-3 창의 스택은 stack_down(-v)로 지워져 Prometheus 이력이 없어졌고 그때의 캡처는 대시보드 미적재로 실패했다.
# 새 스택에서 후보마다 1 run 을 이어서 돌리고(판정 입력 아님, 라벨 v-<후보>-9) 후보별 구간을 Grafana 패널로 캡처한다.
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; ROOT="$(cd "$HERE/../../.." && pwd)"; cd "$ROOT" || exit 1
unset ATLAS_APP_IMAGE EV_TAG
TAG=evb; M=".omp/scripts/measure-lock.sh"
export EVB_OUT="${EVB_OUT:-$HOME/atlas-evb-out/b13e}" EVB_COMMIT="${EVB_COMMIT:?}"; mkdir -p "$EVB_OUT"
source "$HERE/env.sh" "$TAG"; source "$HERE/run-lib.sh"; source "$HERE/rerun-lib.sh"; source "$HERE/variants-lib.sh"
LOG="$EVB_OUT/window.log"; PNG="${PNG:-$HOME/.cache/atlas-evidence/png/1259-b}"; mkdir -p "$PNG"
step() { echo "[$(date +%H:%M:%S)] $*" | tee -a "$LOG"; }
try() { local name="$1" rc; shift; step "BEGIN $name"; "$@" > >(tee -a "$LOG") 2>&1; rc=$?; sleep 1; step "END $name rc=$rc"; return 0; }
bash "$M" status | tee -a "$LOG"
bash "$M" acquire "$TAG" "${EVB_LOCK_MIN:-60}" || { echo "FAIL acquire"; exit 3; }
( while sleep 240; do bash "$M" heartbeat "$TAG"; done ) & HB=$!; disown "$HB"
finish() { kill "$HB" 2>/dev/null; step "release"; bash "$M" release "$TAG" | tee -a "$LOG"; }
trap finish EXIT
step "EVIDENCE window start commit=$EVB_COMMIT"
try relevance_it bash "$HERE/relevance-it.sh"
try stack_up_retry bash -c 'for i in 1 2 3; do source '"$HERE"'/env.sh '"$TAG"'; source '"$HERE"'/run-lib.sh; source '"$HERE"'/rerun-lib.sh; stack_up && exit 0; sleep 20; done; exit 1'
bash "$HERE/import-dashboard.sh" >/dev/null 2>&1 || step "FAIL import-dashboard"
try seed_db seed_db
try hotset hotset
try replica_init replica_init
try scan_fill_c scan_fill os
try cand_none cand_up none
rng() { awk -F'\t' -v s="$1-start" -v e="$1-end" '$3==s{a=$1} $3==e{b=$1} END{print a, b}' "$EVB_OUT/marks.tsv"; }
for v in A AP AR; do
  try "app_$v" app_variant "$v"
  try "run_$v" variant_run "$v" 9
done
try run_C variant_run C 9
read -r A0 A1 < <(rng v-A-9); read -r P0 P1 < <(rng v-AP-9); read -r R0 R1 < <(rng v-AR-9); read -r C0 C1 < <(rng v-C-9)
step "RANGES A=$A0..$A1 AP=$P0..$P1 AR=$R0..$R1 C=$C0..$C1"
python3 "$HERE/status-breakdown.py" "$EVB_OUT/marks.tsv" "$PROM" 2>&1 | tee "$EVB_OUT/status-breakdown.tsv" > /dev/null
T0=$((A0-30000)); T1=$((C1+30000))
cap() { # cap <panel> <name> <from> <to>
  RENDER_WIDTH=1200 RENDER_HEIGHT=480 bash load-tests/evidence/render-panel.sh atlas-b-catalog-read-model "$1" "$3" "$4" "$PNG/$2.png" 2>&1 | tail -1 | tee -a "$LOG"; }
cand_down all; sleep 5
cap 1 b3-search-p95 "$T0" "$T1"          # 검색 p95 서버 측(후보 A, A-P, A-R는 job atlas-application, C는 indexer-os)
cap 7 b3-write-p95 "$T0" "$T1"           # 상품 변경 API p95
cap 10 b3-hikari-pending "$T0" "$T1"     # HikariCP 대기 수
cap 11 b3-search-status "$T0" "$T1"      # 검색 응답 상태별 처리율
step "RANGE epoch ms $T0 .. $T1"
step "EVIDENCE end"; stack_down | tail -1 | tee -a "$LOG"
