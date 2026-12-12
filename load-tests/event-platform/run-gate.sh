#!/usr/bin/env bash
# 이벤트 기반 분산 실험(A~D) 공통 시작 게이트(#1255 측정 환경 교정). 판정 규칙의 정본은 이 파일이다.
#
#   run-gate.sh pre <lock-tag>                              (가) 스택 기동 전: 유휴 호스트 load1 기준선 + guard
#   run-gate.sh warmup <seconds> [label]                    (나) 스택 기동·시드 뒤: JVM·cache 워밍업 고정 대기
#   run-gate.sh start <stack-tag> <label> [lock-tag] [max_wait_s]   (다) run 시작 직전 판정
#
# 규칙(이전 규칙 "호스트 load1 < 8"을 대체한다)
#   (가) 스택을 올리기 전 호스트 load1 이 EV_GATE_BASELINE_MAX(기본 8) 미만이고 `measure-lock.sh guard <lock-tag>` 종료코드가 0 이어야 스택을 올린다.
#   (나) 기동·시드 직후의 CPU 는 자기 스택의 JIT, cache, 시드 후처리가 만든다. 시나리오별 고정 시간(WARMUP_S)을 기다린 뒤에 잰다.
#   (다) run 시작 시 폐기 기준은 둘이다: guard 종료코드 0(남의 실험 컨테이너 없음, 잠금 보유)과 이 스택 컨테이너의 유휴 CPU 합이 VM CPU 의
#        EV_GATE_IDLE_PCT(기본 25)% 미만. 호스트 load1 과 VM load1 은 기록만 한다(폐기 기준 아님).
#   종료코드: 0 CLEAN, 1 DIRTY(max_wait_s 안에 기준을 못 넘김), 3 기준선 실패, 6 guard 가 남의 컨테이너를 찾음, 7 이 tag 가 잠금을 쥐고 있지 않음.
#
# 기록: $EV_GATE_LOG(기본 ~/.cache/atlas-evidence/gate/gate.tsv)에 한 줄(epoch_ms, 단계, label, 상태, host_load1, vm_load1, idle_cpu_pct, guard_rc, waited_s).
# 이 파일은 `.omp/scripts/measure-lock.sh` 를 수정하지 않고 호출만 한다. CPU 는 `docker stats --no-stream` 두 번 중 큰 합을 쓴다(100% = 1 CPU).
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
LOCK="${EV_MEASURE_LOCK:-$ROOT/.omp/scripts/measure-lock.sh}"
export DOCKER_HOST="${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}"
BASELINE_MAX="${EV_GATE_BASELINE_MAX:-8}"
IDLE_PCT="${EV_GATE_IDLE_PCT:-25}"
LOG="${EV_GATE_LOG:-${ATLAS_EVIDENCE_CACHE:-$HOME/.cache/atlas-evidence}/gate/gate.tsv}"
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
    secs="${1:?usage: run-gate.sh warmup <seconds> [label]}"; label="${2:-warmup}"
    echo "WARMUP $label ${secs}s(JIT, cache, 시드 후처리). host_load1=$(host_load1) 는 기록만 한다"
    sleep "$secs"
    rec warmup "$label" DONE "$(host_load1)" "$(vm_load1)" - - "$secs"
    ;;
  start)
    stack="${1:?usage: run-gate.sh start <stack-tag> <label> [lock-tag] [max_wait_s]}"; label="${2:?label}"
    lock_tag="${3:-$stack}"; max="${4:-180}"; t0=$SECONDS
    cpus="$(vm_cpus)"; status=""; grc=0; idle="-"; pct="-"; why=""
    while :; do
      bash "$LOCK" guard "$lock_tag" >/tmp/run-gate.guard.$$ 2>&1; grc=$?
      if [[ $grc == 7 ]]; then status=NOLOCK; why="guard_rc=7(잠금 없음)"; break; fi
      if [[ $grc == 0 ]]; then
        idle="$(stack_cpu "$stack" 2>/tmp/run-gate.top.$$)"
        pct="$(awk -v s="$idle" -v n="$cpus" 'BEGIN{printf "%.1f", s / n}')"
        if below "$pct" "$IDLE_PCT"; then status=CLEAN; break; fi
        why="idle_cpu_pct=$pct(>= $IDLE_PCT) $(cat /tmp/run-gate.top.$$ 2>/dev/null)"
      else
        why="guard_rc=$grc $(head -3 /tmp/run-gate.guard.$$ | tr '\n' ' ' | cut -c1-200)"
      fi
      (( SECONDS - t0 >= max )) && { status=DIRTY; break; }
      sleep 5
    done
    rm -f /tmp/run-gate.guard.$$ /tmp/run-gate.top.$$
    waited=$((SECONDS - t0)); h="$(host_load1)"; v="$(vm_load1)"
    rec start "$label" "$status" "$h" "$v" "$pct" "$grc" "$waited"
    echo "$status $label host_load1=$h vm_load1=$v(기록만) idle_cpu_pct=$pct(기준 < $IDLE_PCT, VM ${cpus} CPU) guard_rc=$grc waited_s=$waited${why:+ | $why}"
    case "$status" in CLEAN) exit 0 ;; NOLOCK) exit 7 ;; *) [[ $grc == 6 ]] && exit 6; exit 1 ;; esac
    ;;
  *) sed -n 2,19p "$0"; exit 2 ;;
esac
