#!/usr/bin/env bash
# 이 단계는 준비만 한다. 사용자가 부하 실행을 선택한 경우에만 명시적으로 호출한다.
set -euo pipefail
umask 077
cd "$(dirname "$0")/../.."
source load-tests/lib/atlas-local.sh
: "${ATLAS_MEASURE_LOCK:?Set an absolute path to the measurement lock with guard support}"
[[ "$ATLAS_MEASURE_LOCK" == /* && -x "$ATLAS_MEASURE_LOCK" ]] || exit 2
for tool in git java docker tar python3; do command -v "$tool" >/dev/null; done
[[ "$(java -version 2>&1 | head -1)" == *'"25'* ]] || { echo 'JDK 25 required' >&2; exit 2; }
docker compose version >/dev/null
exec python3 -B load-tests/pool-budget/orchestrate.py "$@"
