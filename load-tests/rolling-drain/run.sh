#!/usr/bin/env bash
# EXP-222: 운영 설정과 소유자가 다른 컨테이너를 건드리지 않는 로컬 시험 전용 실행기
set -euo pipefail
umask 077
cd "$(dirname "$0")/../.."
export ATLAS_LOCAL="$PWD/.local"
source load-tests/lib/atlas-local.sh
here="$PWD/load-tests/rolling-drain"
mode=reservation-only
base=
out=
args=()
while (($#)); do
  [[ $# -ge 2 ]] || { echo "missing value for $1" >&2; exit 2; }
  case "$1" in
    --mode) mode="$2" ;;
    --base) base="$2" ;;
    --out) out="$2" ;;
    --pairs|--seed|--rate|--duration|--grace|--cells) args+=("$1" "$2") ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
  shift 2
done
[[ "$mode" == protocol || "$mode" == reservation-only ]] || exit 2
if [[ "$mode" == reservation-only ]]; then
  [[ "$base" =~ ^[0-9a-f]{40}$ && "$(git rev-parse --verify "$base^{commit}")" == "$base" ]] ||
    { echo "reservation-only requires --base <full commit SHA>" >&2; exit 2; }

  # Git 기본 pathspec은 모듈 경계 뒤의 하위 파일 전체를 비교하지 않는다.
  production_paths=(':(glob)Atlas-*/src/main/**' ':(glob)Atlas-*/build.gradle' ':(exclude)Atlas-application/build.gradle'
                    build.gradle settings.gradle gradle gradle.properties gradlew config lombok.config)
  if ! git diff --quiet "$base" -- "${production_paths[@]}" ||
     [[ -n "$(git ls-files --others --exclude-standard -- "${production_paths[@]}")" ]]; then
    echo "baseline production source or build configuration differs: $base" >&2
    exit 2
  fi

  # 앱 build.gradle은 같은 시험 계측 파일의 apply 한 줄만 달라도 된다.
  app_build=Atlas-application/build.gradle
  overlay_statement="apply from: rootProject.file('load-tests/rolling-drain/drain-test.gradle')"
  app_at_base="$(git show "$base:$app_build" | grep -Fvx -- "$overlay_statement")"
  app_current="$(grep -Fvx -- "$overlay_statement" "$app_build")"
  if [[ "$app_at_base" != "$app_current" ]]; then
    echo "baseline application build differs beyond drain test wiring: $base" >&2
    exit 2
  fi
else
  [[ -z "$base" && ${#args[@]} == 0 ]] || { echo "protocol does not use --base or load options" >&2; exit 2; }
fi
[[ "$out" == "$ATLAS_LOCAL/out/issue-1337/"* && "$out" != *..* && ! -e "$out" ]] || exit 2
python3 -B - "$out" <<'PY'
import pathlib, sys
out = pathlib.Path(sys.argv[1])
if out.resolve() != out.absolute():
    raise SystemExit("출력 경로에 심볼릭 링크 사용 불가")
PY
: "${ATLAS_MEASURE_LOCK:?shared measure-lock.sh required}"
lock="$ATLAS_MEASURE_LOCK"
[[ -x "$lock" && "$lock" == "$(git rev-parse --path-format=absolute --git-common-dir)/../.omp/scripts/measure-lock.sh" ]] || exit 2
unset ATLAS_MEASURE_PREFIX ATLAS_MEASURE_OWNER_PID ATLAS_MEASURE_SESSION_FILE ATLAS_TEST_SHARD
unset ATLAS_MEASURE_NO_DOCKER ATLAS_GUARD_FAKE_CONTAINERS ATLAS_GUARD_PATTERN DOCKER_CONTEXT
# 공유 잠금의 Docker 대상과 정리 방지 분기를 확인하지 못하면 acquire 자체를 금지한다.
# 잠금 스크립트 원문의 변수명 비교
# shellcheck disable=SC2016
grep -Fq 'NODOCKER=${ATLAS_MEASURE_NO_DOCKER:-}' "$lock"
# shellcheck disable=SC2016
grep -A1 '^prune_volumes() {' "$lock" | grep -Fq '[ -n "$NODOCKER" ] && return 0'
host="$(sed -n 's/^export DOCKER_HOST=//p' "$lock")"
[[ "$host" == "unix://$HOME/.colima/default/docker.sock" && "${DOCKER_HOST:-$host}" == "$host" ]] || exit 2
export DOCKER_HOST="$host"
DRAIN_GUARD_TAG="drain1337$(openssl rand -hex 6)"
export DRAIN_GUARD_TAG
tag="$DRAIN_GUARD_TAG"
mkdir -p "$out"
# 실패한 사전 검사의 결과도 남긴다. 잠금은 실행 구간에서만 보유한다.
docker ps -q >/dev/null
guard_rc=0
"$lock" guard > "$out/guard.log" 2>&1 || guard_rc=$?
echo "$guard_rc" > "$out/guard.rc"
cat "$out/guard.log"
[[ "$guard_rc" -eq 0 ]] || exit "$guard_rc"
docker image inspect postgres:18.6 >/dev/null
git rev-parse HEAD > "$out/head.txt"
[[ -x "${JAVA_HOME:?JDK 25 required}/bin/java" ]] || exit 2
export PATH="$JAVA_HOME/bin:$PATH"
java -version > "$out/java.txt" 2>&1
grep -q 'version "25' "$out/java.txt" || exit 2
if [[ "$mode" == reservation-only ]]; then
  command -v k6 >/dev/null
  printf '%s\n' "$base" > "$out/base.txt"
  build="$out/baseline"
  mkdir "$build"
  git archive "$base" ':(glob)Atlas-*/src/main/**' ':(glob)Atlas-*/build.gradle' \
    gradle gradlew gradle.properties build.gradle settings.gradle config lombok.config | tar -xf - -C "$build"
  # 예약 전용 A는 일반 테스트 소스를 복사하지 않고 자식 계측 진입점만 사용한다.
  cp Atlas-application/build.gradle "$build/Atlas-application/"
  mkdir -p "$build/load-tests/rolling-drain" "$build/Atlas-application/src/test/java/com/atlas/payment"
  cp "$here/drain-test.gradle" "$build/load-tests/rolling-drain/"
  cp Atlas-application/src/test/java/com/atlas/payment/PaymentDrainNode.java \
     "$build/Atlas-application/src/test/java/com/atlas/payment/"
  (cd "$build" && ./gradlew :Atlas-application:drainTestClasspath --max-workers=1)
  ./gradlew :Atlas-application:drainTestClasspath --max-workers=1
  export DRAIN_BASE="$build"
fi
ATLAS_MEASURE_NO_DOCKER=1 "$lock" acquire "$tag" 240
cleanup() {
  rc=$?
  trap - EXIT
  if [[ -n "${beat:-}" ]]; then kill "$beat" 2>/dev/null || true; wait "$beat" || true; fi
  if "$lock" heartbeat "$tag"; then
    ATLAS_MEASURE_NO_DOCKER=1 "$lock" release "$tag" || rc=1
  else
    rc=1
  fi
  echo "$rc" > "$out/exit-code.txt"
  exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT TERM
"$lock" guard "$tag"
parent=$$
(while kill -0 "$parent" 2>/dev/null; do
  "$lock" heartbeat "$tag" >/dev/null || { kill -TERM "$parent"; exit 1; }
  sleep 20
done) &
beat=$!
if [[ "$mode" == protocol ]]; then
  export DRAIN_OUT="$out" DRAIN_PROTOCOL_IT=true
  # 소유 라벨 없는 Testcontainers 보조 컨테이너를 금지하고 기존 이미지만 사용한다.
  unset TESTCONTAINERS_HOST_OVERRIDE TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE TESTCONTAINERS_DOCKER_CLIENT_STRATEGY
  export TESTCONTAINERS_RYUK_DISABLED=true TESTCONTAINERS_CHECKS_DISABLE=true
  xml="Atlas-application/build/test-results/test/TEST-com.atlas.payment.PaymentDrainProcessIntegrationTest.xml"
  touch "$out/test-start"
  test_rc=0
  ./gradlew :Atlas-application:test --tests '*PaymentDrainProcessIntegrationTest' --max-workers=1 > "$out/gradle.log" 2>&1 || test_rc=$?
  echo "$test_rc" > "$out/gradle.rc"
  if [[ -f "$xml" && "$xml" -nt "$out/test-start" ]]; then
    cp "$xml" "$out/"
  fi
  [[ "$test_rc" -eq 0 ]] || exit "$test_rc"
  [[ -f "$out/${xml##*/}" ]] || exit 1
  python3 -B - "$xml" <<'PY'
import sys, xml.etree.ElementTree as et
suite = et.parse(sys.argv[1]).getroot()
if int(suite.get("tests", 0)) != 1 or any(int(suite.get(k, 0)) for k in ("skipped", "errors", "failures")):
    raise SystemExit("실제 실행한 통합 시험 1건 필요")
PY
else
  python3 -B "$here/observe.py" --out "$out" "${args[@]}"
fi
