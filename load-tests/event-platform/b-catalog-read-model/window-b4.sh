#!/usr/bin/env bash
# EXP-190(#1261) 검색 전용 JVM 분리와 쓰기 p95 요인 분리 창. 사전 등록: EXP-190 "검색 전용 JVM 사전 등록(#1261 B)".
#   window-b4.sh      환경: EVB_COMMIT(이미지 커밋), EVB_OUT(기본 $ATLAS_LOCAL/out/evb/b4), 창 길이 EVB_WINDOW_S(기본 2100초 = 35분)
# 창 전체를 acquire 한 번으로 잡는다(잠금 tag 와 스택 tag 는 evb). 4분마다 heartbeat. 칸은 사전 등록 순서대로 돌리고 남은 시간이 모자라면 그 칸부터 실행하지 않는다.
# 이미지는 잠금 안에서 빌드한다(rerun-lib.sh 를 source 할 때 S image 가 돈다). 빌드 시간도 창 35분에 포함된다.
source "$(dirname "${BASH_SOURCE[0]}")/../../lib/atlas-local.sh"
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../../.." && pwd)"
cd "$ROOT" || exit 1
unset ATLAS_APP_IMAGE EV_TAG
TAG=evb
M=".omp/scripts/measure-lock.sh"
export EVB_OUT="${EVB_OUT:-$ATLAS_LOCAL/out/evb/b4}"; mkdir -p "$EVB_OUT"
export EVB_COMMIT="${EVB_COMMIT:?image commit}"
LIMIT_S="${EVB_WINDOW_S:-2100}"; CAPTURE_RESERVE_S="${EVB_CAPTURE_RESERVE_S:-150}"
PNG="${PNG:-$ATLAS_LOCAL/cache/evidence/png/1261-b}"; mkdir -p "$PNG"
LOG="$EVB_OUT/window.log"
step() { echo "[$(date +%H:%M:%S)] t+$(( SECONDS - ${T0:-$SECONDS} ))s $*" | tee -a "$LOG"; }
try() { local name="$1" rc; shift; bash "$M" guard "$TAG" >/dev/null 2>&1; [[ $? == 7 ]] && { step "ABORT: 잠금을 잃음(guard rc=7) before $name"; exit 5; }; step "BEGIN $name"; "$@" > >(tee -a "$LOG") 2>&1; rc=$?; sleep 1; step "END $name rc=$rc"; (( rc == 0 )) || step "FAIL $name rc=$rc"; return 0; }
must() { try "$@"; (( $(grep -c "^\[[0-9:]*\] t+[0-9]*s FAIL $1 " "$LOG") == 0 )) || { step "ABORT window at $1"; exit 4; }; }
left() { echo $(( LIMIT_S - CAPTURE_RESERVE_S - (SECONDS - T0) )); }
# fits <필요 초> <칸 이름>: 남은 시간이 모자라면 반환 1(그 칸은 실행 0건으로 기록한다).
fits() { (( $(left) >= $1 )) || { step "SKIP $2 (남은 $(left)초 < 필요 $1초)"; return 1; }; }
stack_up_retry() { local i; for i in 1 2 3; do stack_up && return 0; step "stack_up 시도 $i 실패(rc=$?)"; [[ "$(EVB_SC ps -q postgres 2>/dev/null)" ]] && return 0; sleep 20; done; return 1; }

step "WINDOW b4 start commit=$EVB_COMMIT out=$EVB_OUT"
bash "$M" status | tee -a "$LOG"
git fetch -q origin
bash "$M" acquire "$TAG" "$(( LIMIT_S / 60 ))" || { step "FAIL acquire"; exit 3; }
T0=$SECONDS
( while sleep 240; do bash "$M" heartbeat "$TAG"; done ) & HB=$!; disown "$HB"
cleanup() { kill "$HB" 2>/dev/null; step "release"; bash "$M" release "$TAG" | tee -a "$LOG"; }
trap cleanup EXIT
step "lock held limit=${LIMIT_S}s captures_reserve=${CAPTURE_RESERVE_S}s"
# 이미지 빌드(잠금 안). 라이브러리는 잠금을 잡은 뒤에 source 한다.
source "$HERE/env.sh" "$TAG"; source "$HERE/run-lib.sh"; source "$HERE/rerun-lib.sh"; source "$HERE/variants-lib.sh"; source "$HERE/split-lib.sh"
step "image=$ATLAS_APP_IMAGE host load $(load1)"

# 1) 기동, 대시보드 적재와 renderer 확인(후보 C 기동 전, OpenSearch 와 렌더가 겹치지 않게), 시드, 핫셋, 후보 C 적재
source "$ROOT/load-tests/evidence/lib.sh" 2>/dev/null
dash_ready() { local i; bash "$HERE/import-dashboard.sh" >/dev/null 2>&1; for i in $(seq 1 20); do
  [[ "$(curl -s -o /dev/null -w '%{http_code}' -u "${GRAFANA_USER:-admin}:${GRAFANA_PASSWORD:-admin}" "http://127.0.0.1:${EV_GRAFANA_PORT:-23000}/api/dashboards/uid/atlas-b-catalog-read-model")" == 200 ]] && return 0
  bash "$HERE/import-dashboard.sh" >/dev/null 2>&1; sleep 3; done; return 1; }
rend() { RENDER_WIDTH=1200 RENDER_HEIGHT=480 bash load-tests/evidence/render-panel.sh atlas-b-catalog-read-model "$1" "$3" "$4" "$2"; }
must stack_up stack_up_retry
must dashboard_loaded dash_ready
must renderer_ok rend 1 "$EVB_OUT/render-probe.png" "$(( $(now_ms) - 120000 ))" "$(now_ms)"
must seed_db seed_db
must hotset hotset

# 2) W0: 검색 0건/s, 쓰기 100건/s(후보 저장소 없음). 판정 제외 워밍 2회 뒤 3 run. 시간 때문에 시드 직후(재시작 없이) 잰다(규칙 밖 판단, EXP-190 "달라진 점")
EVB_CAND=none
try w0 write_only_series

# 3) 후보 C 기동(빈 인덱스 적재 뒤), 검색 전용 JVM. 워밍업은 search_up 이 검색 전용 JVM 에 대해 한 번만 한다
EVB_SKIP_WARMUP=1 try cand_c cand_up c
try os_fill os_fill
try search_up search_up
step "OOM_CHECK $(oom_check | tr '\n' ';')"

# 4) 칸. 사전 등록 순서: SPLIT(판정 칸), W1, REFRESH, TRANSLOG, LATER, UNSPLIT
cell_settings base | tee -a "$LOG"
fits 200 SPLIT && try series_SPLIT split_series SPLIT 3 "search-os:8080"
fits 130 W1 && { for n in 1 2; do try "w1_$n" write_only_cell w1 "$n"; done; }
fits 170 REFRESH && { try cell_refresh cell_settings refresh; try warm_refresh warm_pair_to search-os:8080 warm-refresh; for n in 1 2; do try "refresh_$n" split_run REFRESH "$n" "search-os:8080"; done; }
fits 170 TRANSLOG && { try cell_translog cell_settings translog; try warm_translog warm_pair_to search-os:8080 warm-translog; for n in 1 2; do try "translog_$n" split_run TRANSLOG "$n" "search-os:8080"; done; }
if fits 230 LATER; then
  try cell_later cell_settings base
  for n in 1 2 3; do try "warm_later_$n" warm_pair_to search-os:8080 "warm-later-$n"; done
  EVB_PROFILE_OUT="$EVB_OUT/application-cpu.html" try "later_1" split_run LATER 1 "search-os:8080"
  try "later_2" split_run LATER 2 "search-os:8080"
fi
if fits 240 UNSPLIT; then
  EVB_CAND=c; try warmup_unsplit warmup
  for n in 1 2; do try "unsplit_$n" split_run UNSPLIT "$n" "indexer-os:8080"; done
fi
step "OOM_CHECK_END $(oom_check | tr '\n' ';')"

# 5) 요약과 캡처(스택을 내리기 전). OpenSearch 계열을 먼저 멈춰 렌더와 겹치지 않게 한다(Prometheus 데이터는 남는다).
try summary bash -c "python3 '$HERE/summarize-split.py' '$EVB_OUT/variants.tsv' '$EVB_OUT/os-stats.tsv' | tee '$EVB_OUT/summary.txt'"
try cand_down_all cand_down all
first="$(awk -F'\t' '$3=="v-SPLIT-1-start"{print $1}' "$EVB_OUT/marks.tsv" | tail -1)"
last="$(awk -F'\t' '$3 ~ /-end$/{print $1}' "$EVB_OUT/marks.tsv" | tail -1)"
s3="$(awk -F'\t' '$3=="v-SPLIT-3-end"{print $1}' "$EVB_OUT/marks.tsv" | tail -1)"
step "RANGE split=$first..$s3 all=$first..$last"
if [[ -n "$first" && -n "$s3" ]]; then
  try cap_search rend 1 "$PNG/b4-search-p95-split.png" "$((first-15000))" "$((s3+10000))"
  try cap_lag rend 3 "$PNG/b4-index-lag-split.png" "$((first-15000))" "$((s3+10000))"
fi
[[ -n "$first" && -n "$last" ]] && try cap_write rend 7 "$PNG/b4-write-p95-cells.png" "$((first-15000))" "$((last+10000))"
ls -la "$PNG" | tee -a "$LOG"
try stack_down stack_down
step "WINDOW b4 end"
