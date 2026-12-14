#!/usr/bin/env bash
# One-command entry point for the two-instance SLO/fault matrix.
#
#   ./run.sh baseline              control scenario only (SLO baseline, ~2 min)
#   ./run.sh matrix                full fault matrix (~15 min)
#   ./run.sh matrix db-stop,redis-stop
#
# The script builds the jars before taking the host measure lock, then holds the
# lock for stack start, load, faults and audit. Results and logs live under
# $CHAOS_WORK/results/<timestamp>-<mode>; nothing is written into the repository.
#
# Requirements: JDK 25 (JDK25_HOME or a 25 JAVA_HOME), Docker
# (Colima), k6, python3.
source "$(dirname "${BASH_SOURCE[0]}")/../lib/atlas-local.sh"
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=${ATLAS_REPO:-$(cd "$HERE/../.." && pwd)}
WORK=${CHAOS_WORK:-$ATLAS_LOCAL/cache/chaos}
LOCK=${CHAOS_LOCK:-$ROOT/.omp/scripts/measure-lock.sh}
TAG=${CHAOS_LOCK_TAG:-chaos-954}
MODE=${1:-baseline}
SCENARIOS=${2:-}
STAMP=$(date +%Y%m%d-%H%M%S)
OUT=${CHAOS_RESULTS:-$WORK/results/$STAMP-$MODE}
KEEP_STACK=${KEEP_STACK:-0}

mkdir -p "$WORK" "$OUT"

if [[ -z ${DOCKER_HOST:-} && -S "$HOME/.colima/default/docker.sock" ]]; then
  export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock"
fi
export CHAOS_WORK=$WORK

log() { echo "[chaos] $*" >&2; }

# The build is not a measurement: do it before the lock so its CPU does not
# pollute the first scenario.
"$HERE/stack.sh" prepare

LOCK_HELD=0
cleanup() {
  local status=$?
  trap - EXIT INT TERM
  if [[ $KEEP_STACK != 1 ]]; then
    "$HERE/stack.sh" down >/dev/null 2>&1 || true
  else
    log "KEEP_STACK=1: stack left running"
  fi
  if [[ $LOCK_HELD == 1 ]]; then
    "$LOCK" release "$TAG" || true
  fi
  exit $status
}
trap cleanup EXIT INT TERM

if [[ ${SKIP_LOCK:-0} == 1 ]]; then
  log "SKIP_LOCK=1: assuming the caller already holds $TAG"
  echo "caller-held" | tee "$OUT/lock-status.txt"
elif [[ -x $LOCK ]]; then
  log "acquiring host measure lock ($TAG)"
  "$LOCK" acquire "$TAG" 40
  LOCK_HELD=1
  "$LOCK" status | tee "$OUT/lock-status.txt"
else
  # CI runners are single-tenant; there is no shared host lock to take.
  log "no measure lock at $LOCK: running unlocked (CI only)"
  echo "unlocked" | tee "$OUT/lock-status.txt"
fi

{
  echo "mode        $MODE"
  echo "started     $(date -Iseconds)"
  echo "commit      $(git -C "$ROOT" rev-parse HEAD)"
  echo "branch      $(git -C "$ROOT" branch --show-current)"
  echo "scenarios   ${SCENARIOS:-default}"
  echo "k6          $(k6 version 2>&1 | head -1)"
  echo "docker      $(docker version --format '{{.Server.Version}}' 2>/dev/null || echo unknown)"
  JDK_META=${JDK25_HOME:-$(/usr/libexec/java_home -v 25 2>/dev/null || echo "${JAVA_HOME:-}")}
  echo "jdk         $("$JDK_META/bin/java" -version 2>&1 | head -1)"
} > "$OUT/meta.txt"

log "starting stack"
"$HERE/stack.sh" up 2>&1 | tee "$OUT/stack-up.log"

log "running matrix ($MODE ${SCENARIOS:-all})"
set +e
if [[ -n $SCENARIOS ]]; then
  python3 "$HERE/matrix.py" --state "$WORK/state.env" --mode "$MODE" \
    --scenarios "$SCENARIOS" --out "$OUT" 2>&1 | tee "$OUT/matrix.log"
else
  python3 "$HERE/matrix.py" --state "$WORK/state.env" --mode "$MODE" \
    --out "$OUT" 2>&1 | tee "$OUT/matrix.log"
fi
STATUS=${PIPESTATUS[0]}
set -e

"$LOCK" status > "$OUT/lock-status-after.txt" 2>&1 || true
log "report: $OUT/report.md"
log "exit status $STATUS"
exit $STATUS
