#!/usr/bin/env bash
# 이벤트 기반 분산 실험(A~D) 공통 시작 게이트(#1255 측정 환경 교정). 판정 규칙의 정본은 이 파일이다.
#
#   run-gate.sh pre <lock-tag>                              (가) 스택 기동 전: 유휴 호스트 load1 기준선 + guard
#   run-gate.sh warmup <label> <max_windows> -- <cmd...>    (나) 부하 워밍업: 윈도마다 <cmd> 를 실행(stdout 마지막 줄 = 그 윈도의 p95 숫자)
#                                                           첫 윈도는 폐기하고, 이어진 3 윈도가 안정(settle-check)일 때까지 반복. 부하 없는 sleep 은 쓰지 않는다
#   run-gate.sh settle-check <v1> <v2> ...                  마지막 3값의 안정 판정(종료코드 0 안정, 1 불안정)과 노이즈 하한(A/A) 출력
#   run-gate.sh start <stack-tag> <label> [lock-tag] [max_wait_s]   (다) run 시작 직전 판정 + CPU throttle 기준 스냅샷
#   run-gate.sh end <stack-tag> <label>                     run 끝: 컨테이너 cpu.stat 의 nr_throttled 증가량 기록(--cpus 는 CFS quota 라 throttle 이 꼬리를 만든다)
#
# 규칙(이전 규칙 "호스트 load1 < 8"을 대체한다)
#   (가) 스택을 올리기 전 호스트 load1 이 EV_GATE_BASELINE_MAX(기본 8) 미만이고 `measure-lock.sh guard <lock-tag>` 종료코드가 0 이어야 스택을 올린다.
#   (나) 기동·시드 직후의 CPU 는 자기 스택의 JIT, cache, 시드 후처리가 만든다. 시나리오별 고정 시간(WARMUP_S)을 기다린 뒤에 잰다.
#   (다) run 시작 시 폐기 기준은 둘이다: guard 종료코드 0(남의 실험 컨테이너 없음, 잠금 보유)과 이 스택 컨테이너의 유휴 CPU 합이 VM CPU 의
#        EV_GATE_IDLE_PCT(기본 25)% 미만. 호스트 load1 과 VM load1 은 기록만 한다(폐기 기준 아님).
#   (나) 정의: 안정 = 마지막 3 윈도 p95 의 (최대-최소)/평균 <= EV_SETTLE_RANGE(기본 0.15) 이고 |기울기|/평균 <= EV_SETTLE_SLOPE(기본 0.05/윈도).
#        이 (최대-최소)/평균 이 그 창의 A/A 노이즈 하한이다: 이보다 작은 후보 간 차이는 해석하지 않는다. 최대 윈도에 못 닿으면 UNSTABLE(종료코드 1).
#   throttle: run 끝의 THROTTLED 줄(nr_throttled/nr_periods)이 EV_THROTTLE_WARN(기본 0.05)을 넘으면 그 run 의 꼬리 지연은 quota 효과로 표기한다.
#   종료코드: 0 CLEAN, 1 DIRTY(max_wait_s 안에 기준을 못 넘김), 3 기준선 실패, 6 guard 가 남의 컨테이너를 찾음, 7 이 tag 가 잠금을 쥐고 있지 않음.
#
# 기록: $EV_GATE_LOG(기본 $ATLAS_LOCAL/cache/evidence/gate/gate.tsv)에 한 줄(epoch_ms, 단계, label, 상태, host_load1, vm_load1, idle_cpu_pct, guard_rc, waited_s).
# 이 파일은 `.omp/scripts/measure-lock.sh` 를 수정하지 않고 호출만 한다. CPU 는 `docker stats --no-stream` 두 번 중 큰 합을 쓴다(100% = 1 CPU).
source "$(dirname "${BASH_SOURCE[0]}")/../lib/atlas-local.sh"
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
LOCK="${EV_MEASURE_LOCK:-$ROOT/.omp/scripts/measure-lock.sh}"
export DOCKER_HOST="${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}"
BASELINE_MAX="${EV_GATE_BASELINE_MAX:-8}"
IDLE_PCT="${EV_GATE_IDLE_PCT:-25}"
LOG="${EV_GATE_LOG:-${ATLAS_EVIDENCE_CACHE:-$ATLAS_LOCAL/cache/evidence}/gate/gate.tsv}"
mkdir -p "$(dirname "$LOG")"

now_ms() { python3 -c 'import time; print(int(time.time()*1000))'; }
host_load1() { uptime | sed 's/.*load averages*: *//' | awk '{print $1}' | tr -d ,; }
vm_load1() { local v; v="$(colima ssh -- cat /proc/loadavg 2>/dev/null | awk '{print $1}')"; echo "${v:--}"; }
vm_cpus() { local n; n="$(docker info --format '{{.NCPU}}' 2>/dev/null)"; echo "${n:-10}"; }
below() { awk -v a="$1" -v b="$2" 'BEGIN{exit !(a < b)}'; }
rec() { printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "$(now_ms)" "$1" "$2" "$3" "$4" "$5" "$6" "$7" "$8" >> "$LOG"; }

# stack_cpu <stack-tag>: 이 스택 컨테이너 CPU% 합(100% = 1 CPU). 샘플 2번 중 큰 값. 상위 3개는 stderr 로 낸다.
stack_cpu() {
  local tag="$1" ids best=0 s n out top=""
  ids="$(docker ps -q --filter "label=atlasexp=$tag")"
  [[ -n "$ids" ]] || { echo 0; return; }
  for n in 1 2; do
    out="$(docker stats --no-stream --format '{{.Name}} {{.CPUPerc}}' $ids 2>/dev/null | tr -d '%')"
    s="$(awk '{s+=$2} END{printf "%.1f", s+0}' <<<"$out")"
    if awk -v a="$s" -v b="$best" 'BEGIN{exit !(a > b)}'; then best="$s"; top="$(sort -k2 -nr <<<"$out" | head -3 | awk '{printf "%s=%s ", $1, $2}')"; fi
    sleep 1
  done
  echo "top: $top" >&2
  echo "$best"
}

# cpu_stat_snapshot <stack-tag> <out-file>: 이 스택 컨테이너마다 `이름 nr_periods nr_throttled throttled_usec`(cgroup v2, 없으면 v1)
cpu_stat_snapshot() {
  local tag="$1" out="$2" id name raw
  : > "$out"
  for id in $(docker ps -q --filter "label=atlasexp=$tag"); do
    name="$(docker inspect -f '{{.Name}}' "$id" | tr -d /)"
    raw="$(docker exec "$id" cat /sys/fs/cgroup/cpu.stat 2>/dev/null || docker exec "$id" cat /sys/fs/cgroup/cpu/cpu.stat 2>/dev/null || true)"
    printf '%s\n' "$raw" | awk -v n="$name" '$1=="nr_periods"{p=$2} $1=="nr_throttled"{t=$2} $1=="throttled_usec"{u=$2} $1=="throttled_time"{u=int($2/1000)} END{printf "%s %d %d %d\n", n, p, t, u}' >> "$out"
  done
}

cmd="${1:-}"; shift || true
case "$cmd" in
  pre)
    lock_tag="${1:?usage: run-gate.sh pre <lock-tag>}"
    h="$(host_load1)"; waited=0
    while ! below "$h" "$BASELINE_MAX"; do
      (( waited >= ${EV_GATE_BASELINE_WAIT_S:-300} )) && { rec pre baseline BASELINE_FAIL "$h" - - - "$waited"; echo "BASELINE_FAIL host_load1=$h(>= $BASELINE_MAX) waited_s=$waited: 스택을 올리지 않는다"; exit 3; }
      sleep 10; waited=$((waited + 10)); h="$(host_load1)"
    done
    bash "$LOCK" guard "$lock_tag"; grc=$?
    rec pre baseline "$([[ $grc == 0 ]] && echo OK || echo GUARD_FAIL)" "$h" "$(vm_load1)" - "$grc" "$waited"
    echo "PRE host_load1=$h(기준선 < $BASELINE_MAX) guard_rc=$grc waited_s=$waited"
    exit "$grc"
    ;;
  warmup)
    label="${1:?usage: run-gate.sh warmup <label> <max_windows> -- <cmd...>}"; maxw="${2:?max_windows}"; shift 2
    [[ "${1:-}" == "--" ]] && shift
    [[ $# -gt 0 ]] || { echo "warmup: 부하 윈도 명령이 필요하다(부하 없는 sleep 대기는 폐기됨)"; exit 2; }
    vals=(); n=0; series="$(dirname "$LOG")/settle-$label.tsv"; : > "$series"
    while (( n < maxw )); do
      n=$((n + 1))
      out="$(WINDOW_N=$n WINDOW_LABEL="$label" "$@" 2>/dev/null | tail -1)"
      v="$(printf '%s' "$out" | tr -dc '0-9.')"
      [[ -n "$v" ]] || { echo "WARMUP $label window=$n: 명령이 숫자를 내지 않음: $out"; rec warmup "$label" NO_VALUE "$(host_load1)" "$(vm_load1)" - - "$n"; exit 1; }
      printf '%s\t%s\t%s\n' "$(now_ms)" "$n" "$v" >> "$series"
      (( n == 1 )) && { echo "WARMUP $label window=1 p95=$v (폐기 윈도)"; continue; }
      vals+=("$v")
      echo "WARMUP $label window=$n p95=$v"
      if (( ${#vals[@]} >= 3 )) && res="$(bash "$0" settle-check "${vals[@]}")"; then
        rec warmup "$label" STABLE "$(host_load1)" "$(vm_load1)" "${res##* }" - "$n"
        echo "STABLE $label windows=$n $res host_load1=$(host_load1)(기록만)"; exit 0
      fi
    done
    res="$(bash "$0" settle-check "${vals[@]}" 2>&1 || true)"
    rec warmup "$label" UNSTABLE "$(host_load1)" "$(vm_load1)" - - "$n"
    echo "UNSTABLE $label windows=$n series=${vals[*]} $res"; exit 1
    ;;
  settle-check)
    python3 - "$@" <<'PY'
import os, sys
v = [float(x) for x in sys.argv[1:]]
rng_max = float(os.environ.get('EV_SETTLE_RANGE', '0.15')); slope_max = float(os.environ.get('EV_SETTLE_SLOPE', '0.05'))
if len(v) < 3:
    print('UNSTABLE windows<3 noise=-'); sys.exit(1)
w = v[-3:]; mean = sum(w) / 3
rng = (max(w) - min(w)) / mean if mean else 0.0
slope = abs(w[2] - w[0]) / 2 / mean if mean else 0.0
ok = rng <= rng_max and slope <= slope_max
print(f"{'STABLE' if ok else 'UNSTABLE'} range={rng:.3f} slope={slope:.3f} noise={rng:.3f}")
sys.exit(0 if ok else 1)
PY
    ;;
  start)
    stack="${1:?usage: run-gate.sh start <stack-tag> <label> [lock-tag] [max_wait_s]}"; label="${2:?label}"
    lock_tag="${3:-$stack}"; max="${4:-180}"; t0=$SECONDS
    gtmp="$(mktemp -d)"; trap 'rm -rf "$gtmp"' EXIT
    cpus="$(vm_cpus)"; status=""; grc=0; idle="-"; pct="-"; why=""
    while :; do
      bash "$LOCK" guard "$lock_tag" >$gtmp/guard 2>&1; grc=$?
      if [[ $grc == 7 ]]; then status=NOLOCK; why="guard_rc=7(잠금 없음)"; break; fi
      if [[ $grc == 0 ]]; then
        idle="$(stack_cpu "$stack" 2>$gtmp/top)"
        pct="$(awk -v s="$idle" -v n="$cpus" 'BEGIN{printf "%.1f", s / n}')"
        if below "$pct" "$IDLE_PCT"; then status=CLEAN; break; fi
        why="idle_cpu_pct=$pct(>= $IDLE_PCT) $(cat $gtmp/top 2>/dev/null)"
      else
        why="guard_rc=$grc $(head -3 $gtmp/guard | tr '\n' ' ' | cut -c1-200)"
      fi
      (( SECONDS - t0 >= max )) && { status=DIRTY; break; }
      sleep 5
    done
    waited=$((SECONDS - t0)); h="$(host_load1)"; v="$(vm_load1)"
    [[ "$status" == CLEAN ]] && cpu_stat_snapshot "$stack" "$(dirname "$LOG")/throttle-$stack-$label.begin"
    rec start "$label" "$status" "$h" "$v" "$pct" "$grc" "$waited"
    echo "$status $label host_load1=$h vm_load1=$v(기록만) idle_cpu_pct=$pct(기준 < $IDLE_PCT, VM ${cpus} CPU) guard_rc=$grc waited_s=$waited${why:+ | $why}"
    case "$status" in CLEAN) exit 0 ;; NOLOCK) exit 7 ;; *) [[ $grc == 6 ]] && exit 6; exit 1 ;; esac
    ;;
  end)
    stack="${1:?usage: run-gate.sh end <stack-tag> <label>}"; label="${2:?label}"
    b="$(dirname "$LOG")/throttle-$stack-$label.begin"; e="$b.end"
    [[ -f "$b" ]] || { echo "THROTTLE $label: 시작 스냅샷 없음(start 가 CLEAN 이 아니었음)"; exit 0; }
    cpu_stat_snapshot "$stack" "$e"
    res="$(python3 - "$b" "$e" <<'PY'
import os, sys
def load(p):
    d = {}
    for line in open(p):
        f = line.split()
        if len(f) == 4: d[f[0]] = tuple(int(x) for x in f[1:])
    return d
b, e = load(sys.argv[1]), load(sys.argv[2])
per = []
tp = tt = tu = 0
for k, (p1, t1, u1) in e.items():
    p0, t0, u0 = b.get(k, (0, 0, 0))
    dp, dt, du = p1 - p0, t1 - t0, u1 - u0
    if dp < 0 or dt < 0: continue
    tp += dp; tt += dt; tu += du
    per.append((dt, k, dp, du))
per.sort(reverse=True)
ratio = tt / tp if tp else 0.0
warn = float(os.environ.get('EV_THROTTLE_WARN', '0.05'))
top = ' '.join(f'{k}={dt}/{dp}({du / 1000:.0f}ms)' for dt, k, dp, du in per[:3] if dt)
print(f"{'THROTTLED' if ratio > warn else 'THROTTLE_OK'} nr_throttled={tt} nr_periods={tp} ratio={ratio:.3f} throttled_ms={tu / 1000:.0f} top: {top or '-'}")
PY
)"
    rec end "$label" "${res%% *}" "$(host_load1)" "$(vm_load1)" "$(sed -n 's/.*ratio=\([0-9.]*\).*/\1/p' <<<"$res")" - 0
    echo "THROTTLE $label $res"
    ;;
  *) sed -n 2,26p "$0"; exit 2 ;;
esac
