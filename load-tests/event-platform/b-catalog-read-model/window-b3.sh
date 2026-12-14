#!/usr/bin/env bash
# EXP-190(#1259) 공정 대안 비교 창. 사전 등록: EXP-190 "공정 대안 재검토 사전 등록(#1259 B)".
#   window-b3.sh a   B-3a: 기동, 시드, 핫셋, replica 초기화, DB 단 비교, 후보 C 적재, W0, A, A-S, A-P, (조건부) A-PS
#   window-b3.sh b   B-3b: 재개, A-R, (조건부) A-RS, C, 조건부 칸
# 환경: EVB_COMMIT(이미지 커밋), EVB_OUT(기본 $ATLAS_LOCAL/out/evb/b13), 잠금 분 EVB_LOCK_MIN(a 80, b 70). 잠금 tag 와 스택 tag 는 evb.
# 창 전체를 acquire 한 번으로 잡고 25분마다 heartbeat, 끝나면 스택을 정지(a) 또는 삭제(b)하고 release 한다.
# 단계가 실패해도 다음 단계를 계속하고(실패는 $EVB_OUT/window.log 에 FAIL 로 남김) 창 시간 안에 끝낸다.
source "$(dirname "${BASH_SOURCE[0]}")/../../lib/atlas-local.sh"
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../../.." && pwd)"
cd "$ROOT" || exit 1
WHICH="${1:?a|b|c}"
# 이전 셸이 남긴 값이 이미지(x:y)와 태그를 덮어써 변형 기동이 전부 실패한 사례(1차 창): 창 스크립트는 환경을 직접 정한다.
unset ATLAS_APP_IMAGE EV_TAG
TAG=evb
M=".omp/scripts/measure-lock.sh"
export EVB_OUT="${EVB_OUT:-$ATLAS_LOCAL/out/evb/b13}"; mkdir -p "$EVB_OUT"
export EVB_COMMIT="${EVB_COMMIT:?image commit}"
source "$HERE/env.sh" "$TAG"; source "$HERE/run-lib.sh"; source "$HERE/rerun-lib.sh"; source "$HERE/variants-lib.sh"
LOG="$EVB_OUT/window.log"
step() { echo "[$(date +%H:%M:%S)] $*" | tee -a "$LOG"; }
# 함수를 현재 셸에서 실행한다(파이프의 하위 셸이면 EVB_CAND, EVB_VARIANT 같은 상태가 다음 단계로 넘어가지 않는다).
try() { local name="$1" rc; shift; bash "$M" guard "$TAG" >/dev/null 2>&1; [[ $? == 7 ]] && { step "ABORT: 잠금을 잃음(guard rc=7) before $name"; exit 5; }; step "BEGIN $name"; "$@" > >(tee -a "$LOG") 2>&1; rc=$?; sleep 1; step "END $name rc=$rc"; (( rc == 0 )) || step "FAIL $name rc=$rc"; return 0; }

# must: 실패하면 창을 중단하고 잠금을 반납한다(스택이 없는 채 뒤 단계를 돌며 잠금을 붙들던 2026-12-13 첫 시도의 결함 수정).
must() { try "$@"; (( $(grep -c "^\[[0-9:]*\] FAIL $1 " "$LOG") == 0 )) || { step "ABORT window at $1"; exit 4; }; }
# stack_up_retry: 기준선(호스트 load1 < 8)을 못 넘기면 5분씩 최대 3번 다시 시도하고, 그래도 안 되면 중단한다(다른 에이전트의 부하는 통제 불가).
stack_up_retry() { local i; for i in 1 2 3; do stack_up && return 0; step "stack_up 시도 $i 실패(rc=$?)"; [[ "$(EVB_SC ps -q postgres 2>/dev/null)" ]] && return 0; sleep 20; done; return 1; }

# 조건부 칸 판정(사전 등록): 합친 칸은 S1 이 결과 동일(64/64)이고 A-S 의 검색 p95 중앙값이 A 의 0.8배 미만이거나 A-P 의 쓰기가 쓰기 기준 안일 때만.
cond_combo() {  # cond_combo <P|R>
  python3 - "$EVB_OUT" "$1" <<'PY'
import json, re, statistics, sys
out, kind = sys.argv[1], sys.argv[2]
rep = open(out + "/sql-bench.report").read() if __import__("os").path.exists(out + "/sql-bench.report") else ""
m = re.search(r"^S1\t\d+\t[\d.]+\t[\d.]+\t[\d.]+\t\d+\t(\d+)\t", rep, re.M)
exact = int(m.group(1)) if m else -1
def runs(label_prefix):
    res = []
    for line in open(out + "/variants.tsv"):
        f = line.rstrip("\n").split("\t")
        if f[0].startswith(label_prefix) and len(f) > 2 and "RESULT" in f[1]:
            s = json.loads(f[1].split("RESULT ", 1)[1])["search"]["p95"]
            w = json.loads(f[2].split("RESULT ", 1)[1])
            res.append((s, w))
    return res
def write_p95(w):
    return w["write"]["p95"]
w0 = []
for line in open(out + "/variants.tsv"):
    f = line.rstrip("\n").split("\t")
    if f[0].startswith("w0-") and "RESULT" in f[2]:
        w0.append(write_p95(json.loads(f[2].split("RESULT ", 1)[1])))
base = max(statistics.median(w0) * 1.10, max(w0)) if w0 else float("inf")
a = [s for s, _ in runs("v-A-")]; as_ = [s for s, _ in runs("v-AS-")]
ok_s = bool(a and as_ and statistics.median(as_) < 0.8 * statistics.median(a))
key = "v-AP-" if kind == "P" else "v-AR-"
ok_w = bool(runs(key)) and all(write_p95(w) <= base for _, w in runs(key))
print("COND combo=%s exact=%d ok_s=%s ok_w=%s write_base=%.1f" % (kind, exact, ok_s, ok_w, base))
sys.exit(0 if exact == 64 and (ok_s or ok_w) else 1)
PY
}

step "WINDOW b3$WHICH start commit=$EVB_COMMIT out=$EVB_OUT"
bash "$M" status | tee -a "$LOG"
git fetch -q origin
bash "$M" acquire "$TAG" "${EVB_LOCK_MIN:-$([[ $WHICH == a ]] && echo 60 || echo 110)}" || { step "FAIL acquire"; exit 3; }
# heartbeat 는 이 셸의 job 이 아니어야 한다(pair_run 의 인자 없는 wait 가 heartbeat 루프를 기다리다 멈춘 사고가 있었다): disown.
# 4분마다: 25분 간격은 첫 시도에서 "세션이 15분 조용함"으로 잠금이 회수된 원인이었다(스택 기동 전에는 라벨 컨테이너도 없다).
( while sleep 240; do bash "$M" heartbeat "$TAG"; done ) & HB=$!; disown "$HB"
finish() { kill "$HB" 2>/dev/null; step "release"; bash "$M" release "$TAG" | tee -a "$LOG"; }
trap finish EXIT
step "lock held, host load $(load1)"

# 모드 a: 기동, 시드, 핫셋, replica 초기화, DB 단 비교(스택 정지로 끝). 모드 c: 같은 데이터 볼륨을 이어받아 후보 비교 전부(스택 삭제로 끝).
# 모드 b 는 쓰지 않는다(첫 시도 뒤 a 와 b 를 c 하나로 합쳤다).
if [[ "$WHICH" == a ]]; then
  try relevance_it bash "$HERE/relevance-it.sh"
  must stack_up_retry stack_up_retry
  bash "$HERE/import-dashboard.sh" >/dev/null 2>&1
  must seed_db seed_db
  must hotset hotset
  must replica_init replica_init
  try sql_bench sql_bench
  try stack_stop stack_stop
elif [[ "$WHICH" == c ]]; then
  try relevance_it bash "$HERE/relevance-it.sh"
  must stack_resume stack_resume
  must token_check bash -c '[[ -n "$(source '"$HERE"'/env.sh '"$TAG"'; source '"$HERE"'/run-lib.sh; source '"$HERE"'/rerun-lib.sh; source '"$HERE"'/variants-lib.sh; fresh_token)" ]]'
  must replica_init replica_init            # 데이터가 있으면 건너뜀
  must scan_fill_c scan_fill os              # 후보 C 적재(전체 스캔)
  try cand_none cand_up none
  try w0 write_only_series
  for v in A AS AP; do must "app_$v" app_variant "$v"; try "series_$v" variant_series "$v"; done
  step "CONFLICTS_BEFORE $(replica_conflicts 2>/dev/null)"
  CONF_NOTE=1
  must app_AR app_variant AR
  try series_AR variant_series AR
  step "CONFLICTS_AFTER_AR $(replica_conflicts 2>/dev/null)"
  try series_C variant_series C
  try consistency check_consistency b3-c os
  if cond_combo P | tee -a "$LOG"; then must app_APS app_variant APS; try series_APS variant_series APS; else step "SKIP APS (condition not met)"; fi
  if cond_combo R | tee -a "$LOG"; then must app_ARS app_variant ARS; try series_ARS variant_series ARS; else step "SKIP ARS (condition not met)"; fi
  try summary bash -c "python3 '$HERE/summarize-variants.py' '$EVB_OUT/variants.tsv' | tee '$EVB_OUT/summary.txt'"
  try stack_down stack_down
fi
step "WINDOW b3$WHICH end"
