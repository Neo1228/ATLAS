#!/bin/bash
# PIT mutation testing 실행기. 저장소 빌드에는 PIT가 없고 init script로만 붙인다.
# usage: config/pitest/run.sh <범위 이름|all|it> [태그=run] [threads=2]
#   범위는 scopes.txt의 이름. 결과: <모듈>/build/reports/pitest-<태그>-<이름>/mutations.xml, 요약 표(표준 출력)와
#   build/pitest-run/<태그>-<이름>.report. 최소 점수 미만인 범위가 있으면 종료 코드 1.
# -it 범위는 Testcontainers를 쓴다: DOCKER_HOST(Colima 소켓)를 설정하고 실행한다.
# 호스트 CPU를 쓰므로 시간 측정이 필요하면 .omp/scripts/measure-lock.sh 로 잠근 뒤 실행한다.
# JDK 25가 필요하다(JAVA_HOME 미설정이면 Homebrew openjdk@25).
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT"
export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk@25}
WANT=${1:?범위 이름 또는 all}
TAG=${2:-run}
THREADS=${3:-2}
SCOPES=config/pitest/scopes.txt
OUT=build/pitest-run
mkdir -p "$OUT"
status=0
while IFS='|' read -r name module classes excluded tests minimum methods; do
  case "$name" in ''|'#'*) continue ;; esac
  # all = 모듈 안 빠른 시험 범위만, it = Testcontainers를 쓰는 -it 범위만, 그 밖에는 범위 이름 하나.
  case "$WANT" in
    all) case "$name" in *-it) continue ;; esac ;;
    it) case "$name" in *-it) ;; *) continue ;; esac ;;
    *) [ "$WANT" = "$name" ] || continue ;;
  esac
  start=$(date +%s)
  args=(--init-script config/pitest/pitest.init.gradle --console=plain -q
        "-Ppit.classes=$classes" "-Ppit.tag=$TAG-$name" "-Ppit.threads=$THREADS")
  [ -n "$excluded" ] && args+=("-Ppit.excludedTests=$excluded")
  [ -n "$tests" ] && args+=("-Ppit.tests=$tests")
  ./gradlew "${args[@]}" ":$module:pitest" > "$OUT/$TAG-$name.log" 2>&1 || { tail -20 "$OUT/$TAG-$name.log"; exit 1; }
  echo "== $name ($module) elapsed $(( $(date +%s) - start ))s"
  report=(python3 config/pitest/report.py "$module/build/reports/pitest-$TAG-$name/mutations.xml" --methods --survivors)
  [ -n "$minimum" ] && report+=(--min "$minimum")
  [ -n "$methods" ] && report+=(--method-filter "$methods")
  "${report[@]}" | tee "$OUT/$TAG-$name.report" || status=1
done < "$SCOPES"
exit $status
