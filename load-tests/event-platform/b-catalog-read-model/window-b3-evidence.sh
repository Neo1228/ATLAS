#!/usr/bin/env bash
# EXP-190(#1259) GUI 증거 전용 창(판정 입력 아님): 새 스택에서 후보 A, A-P, C 를 증거 run 1회씩(검색 100건/s + 쓰기 100건/s, 60초/65초) 돌리고
# 스택을 내리기 전에 Grafana 패널(검색 p95, 쓰기 API p95, consumer lag)과 후보 A 의 SQL 단계 1 pev2 plan 을 캡처한다. 이전 판정 창의 캡처는
# 대시보드 미적재(Dashboard not found)로 실패했고 stack_down 이 Prometheus 볼륨을 지워 재캡처가 불가능했다.
source "$(dirname "${BASH_SOURCE[0]}")/../../lib/atlas-local.sh"
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"; ROOT="$(cd "$HERE/../../.." && pwd)"; cd "$ROOT" || exit 1
unset ATLAS_APP_IMAGE EV_TAG
TAG=evb; M=".omp/scripts/measure-lock.sh"
export EVB_OUT="${EVB_OUT:-$ATLAS_LOCAL/out/evb/b13e}" EVB_COMMIT="${EVB_COMMIT:?}" EVB_SDUR=60s EVB_WDUR=65s EVB_WARMUP_MAX_WINDOWS=20; mkdir -p "$EVB_OUT"
source "$HERE/env.sh" "$TAG"; source "$HERE/run-lib.sh"; source "$HERE/rerun-lib.sh"; source "$HERE/variants-lib.sh"
LOG="$EVB_OUT/window.log"; PNG="${PNG:-$ATLAS_LOCAL/cache/evidence/png/1259-b}"; mkdir -p "$PNG"
step() { echo "[$(date +%H:%M:%S)] $*" | tee -a "$LOG"; }
try() { local name="$1" rc; shift; step "BEGIN $name"; "$@" > >(tee -a "$LOG") 2>&1; rc=$?; sleep 1; step "END $name rc=$rc"; return $rc; }
must() { try "$@" || { step "ABORT at $1"; exit 4; }; }
bash "$M" status | tee -a "$LOG"
bash "$M" acquire "$TAG" "${EVB_LOCK_MIN:-45}" || { echo "FAIL acquire"; exit 3; }
( while sleep 240; do bash "$M" heartbeat "$TAG"; done ) & HB=$!; disown "$HB"
finish() { kill "$HB" 2>/dev/null; step "release"; bash "$M" release "$TAG" | tee -a "$LOG"; }
trap finish EXIT
step "EVIDENCE window start commit=$EVB_COMMIT"
up() { local i; for i in 1 2 3; do stack_up && return 0; sleep 20; done; return 1; }
if [[ -z "${RESUME:-}" ]]; then must stack_up_retry up; fi
# 대시보드 적재와 renderer 응답 확인 후에만 부하를 시작한다.
dash_ready() { local i; bash "$HERE/import-dashboard.sh" >/dev/null 2>&1; for i in $(seq 1 20); do
  [[ "$(curl -s -o /dev/null -w '%{http_code}' -u "${GRAFANA_USER:-admin}:${GRAFANA_PASSWORD:-admin}" "http://127.0.0.1:${EV_GRAFANA_PORT:-23000}/api/dashboards/uid/atlas-b-catalog-read-model")" == 200 ]] && return 0
  bash "$HERE/import-dashboard.sh" >/dev/null 2>&1; sleep 3; done; return 1; }
source "$ROOT/load-tests/evidence/lib.sh" 2>/dev/null
must dashboard_loaded dash_ready
# rend <panel> <out.png> <from_ms> <to_ms>: render-panel.sh 의 인자 순서는 <uid> <panel> <from> <to> <out>
rend() { RENDER_WIDTH=1200 RENDER_HEIGHT=480 bash load-tests/evidence/render-panel.sh atlas-b-catalog-read-model "$1" "$3" "$4" "$2"; }
must renderer_ok rend 1 $PNG/render-probe.png "$(( $(now_ms) - 120000 ))" "$(now_ms)"
if [[ -z "${RESUME:-}" ]]; then must seed_db seed_db; must hotset hotset; try scan_fill_c scan_fill os; fi   # 증거 run 은 판정 입력이 아니라 워밍업 UNSTABLE 이어도 계속
try cand_none cand_up none
# pev2: 후보 A 의 SQL(searchPublic) 한 질의의 실행 계획(단계 1이 14,246행 안팎을 읽는 흔한 한 단어 질의)
ATLAS_REPO="$ROOT" python3 - > "$EVB_OUT/plan.sql" <<'PY'
import sys, re
sys.argv = ["x"]
exec(open("load-tests/event-platform/b-catalog-read-model/sql-variants.py").read().split("def gen")[0])
s = extract("searchPublic")
s = s.replace(":query", "'운동화'").replace(":minPriceWon", "NULL").replace(":maxPriceWon", "NULL").replace(":asOf", "now()").replace(":limit", "5")
print("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) " + s + ";")
PY
S psql "$EVB_TAG" -c "SELECT 1" >/dev/null
sq "SELECT 1" >/dev/null
S psql "$EVB_TAG" < "$EVB_OUT/plan.sql" > "$EVB_OUT/plan.out" 2>>"$LOG"; S psql "$EVB_TAG" < "$EVB_OUT/plan.sql" > "$EVB_OUT/plan.out" 2>>"$LOG"
python3 - "$EVB_OUT" <<'PY'
import sys, json
t = open(sys.argv[1] + "/plan.out").read().strip()
open(sys.argv[1] + "/plan.json", "w").write(t)
print("PLAN exec_ms", json.loads(t)[0]["Execution Time"])
PY
bash load-tests/evidence/explain-visual.sh "$EVB_OUT/plan.json" "$PNG/b3-pev2-plan-a.png" - "후보 A searchPublic 운동화(300,120건)" 2>&1 | tail -1 | tee -a "$LOG"
for v in A AP C; do
  case "$v" in C) ;; *) must "app_$v" app_variant "$v" ;; esac
  try "run_$v" variant_run "$v" 9
  # 데이터 구간 캡처(스택을 내리기 전)
  lab="v-$v-9"; S0=$(awk -F'\t' -v s="$lab-start" '$3==s{print $1}' "$EVB_OUT/marks.tsv" | tail -1); E0=$(awk -F'\t' -v s="$lab-end" '$3==s{print $1}' "$EVB_OUT/marks.tsv" | tail -1)
  step "RANGE $v $S0..$E0"
  F=$((S0-15000)); T=$((E0+10000))
  rend 1 "$PNG/b3-search-p95-$v.png" "$F" "$T" 2>&1 | tail -1 | tee -a "$LOG" || true
  rend 7 "$PNG/b3-write-p95-$v.png" "$F" "$T" 2>&1 | tail -1 | tee -a "$LOG" || true
  [[ "$v" == C ]] && { rend 4 "$PNG/b3-consumer-lag-C.png" "$F" "$T" 2>&1 | tail -1 | tee -a "$LOG" || true; }
done
python3 "$HERE/status-breakdown.py" "$EVB_OUT/marks.tsv" "$PROM" 2>&1 | grep -E "v-.-9" | tee "$EVB_OUT/status-breakdown.tsv" >> "$LOG"
cat "$EVB_OUT"/v-*-9.search "$EVB_OUT"/v-*-9.write >> "$LOG"
step "EVIDENCE captures done"; ls -la "$PNG" | tee -a "$LOG"
stack_down | tail -1 | tee -a "$LOG"
step "EVIDENCE end"
