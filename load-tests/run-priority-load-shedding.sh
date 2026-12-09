#!/usr/bin/env bash
# Reproduces EXP-158: critical webhook traffic stays admitted while low product reads
# are shed under an intentionally tiny LOW limit. Run from the repository root.
#
#   LOAD_RUN_ID=exp158 ./load-tests/run-priority-load-shedding.sh
#
# Requires Docker Compose, the loadtest profile, and the host's measure lock.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
RUN_ID="${LOAD_RUN_ID:-exp158-$(date +%Y%m%d-%H%M%S)}"
# EXP-181: 산출물 위치와 한도 5개를 바깥에서 정한다. 기본값은 EXP-158과 같다(저장소 안 evidence 경로).
# 한도 합계는 Tomcat max threads(기본 40)를 넘으면 앱이 기동하지 않으므로 critical을 올리면 나머지를 줄인다.
OUT="${LOAD_OUT:-docs/03-experiments/evidence/${RUN_ID}}"
CRITICAL_LIMIT="${LOAD_CRITICAL_LIMIT:-8}"
HIGH_LIMIT="${LOAD_HIGH_LIMIT:-12}"
NORMAL_LIMIT="${LOAD_NORMAL_LIMIT:-12}"
LOW_LIMIT="${LOAD_LOW_LIMIT:-2}"
BACKGROUND_LIMIT="${LOAD_BACKGROUND_LIMIT:-2}"
# 포화 변형은 EXPECT_CRITICAL_SHED=true와 LOAD_CRITICAL_VUS를 critical 한도보다 크게 준다.
EXPECT_CRITICAL_SHED="${LOAD_EXPECT_CRITICAL_SHED:-false}"
# EXP-181: 고정 포트를 쓰는 관측 서비스 없이 application과 DB만 올리려면 LOAD_UP_SERVICES="application"을 준다.
COMPOSE=(docker compose --profile loadtest --profile observability)
TAG="exp158-load-shedding-${RUN_ID}"
"$ROOT/.omp/scripts/measure-lock.sh" acquire "$TAG" 30
cleanup() {
  "$ROOT/.omp/scripts/measure-lock.sh" release "$TAG" >/dev/null 2>&1 || true
}
trap cleanup EXIT
mkdir -p "$OUT" atlas-application/build/k6-results

run_arm() {
  local arm="$1" enabled="$2" expect="$3"
  echo "== arm=$arm enabled=$enabled expect_shed=$expect"
  ATLAS_POSTGRES_PORT="${ATLAS_LOAD_TEST_DB_PORT:-5432}" \
  ATLAS_PAYMENT_RETURN_PORT="${ATLAS_LOAD_TEST_PORT:-18080}" \
  ATLAS_LOAD_SHEDDING_ENABLED="$enabled" \
  ATLAS_LOAD_SHEDDING_DRY_RUN=false \
  ATLAS_LOAD_SHEDDING_LOW_LIMIT="$LOW_LIMIT" \
  ATLAS_LOAD_SHEDDING_CRITICAL_LIMIT="$CRITICAL_LIMIT" \
  ATLAS_LOAD_SHEDDING_HIGH_LIMIT="$HIGH_LIMIT" \
  ATLAS_LOAD_SHEDDING_NORMAL_LIMIT="$NORMAL_LIMIT" \
  ATLAS_LOAD_SHEDDING_BACKGROUND_LIMIT="$BACKGROUND_LIMIT" \
  "${COMPOSE[@]}" up -d --build --force-recreate ${LOAD_UP_SERVICES:-application postgres-exporter prometheus grafana grafana-image-renderer}
  for _ in $(seq 1 60); do
    if curl -fsS "http://127.0.0.1:${ATLAS_LOAD_TEST_PORT:-18080}/api/products?limit=1" >/dev/null 2>&1; then
      break
    fi
    sleep 2
  done
  local summary="atlas-application/build/k6-results/${RUN_ID}-${arm}.json"
  LOAD_RUN_ID="$RUN_ID" \
  BASE_URL=http://application:8080 \
  EXPECT_SHED="$expect" \
  DURATION="${LOAD_DURATION:-20s}" \
  CRITICAL_VUS="${LOAD_CRITICAL_VUS:-4}" \
  LOW_VUS="${LOAD_LOW_VUS:-20}" \
  # --no-deps: k6 실행이 application을 다시 만들지 않게 한다. run 호출 환경에는 한도 변수가 없어서
  # 의존 서비스를 기본값으로 재생성하면 측정 대상이 EXP-181 한도가 아닌 기본 한도로 바뀐다.
  "${COMPOSE[@]}" run --rm --no-deps \
    -e BASE_URL=http://application:8080 \
    -e EXPECT_SHED="$expect" \
    -e EXPECT_CRITICAL_SHED="$EXPECT_CRITICAL_SHED" \
    -e DURATION="${LOAD_DURATION:-20s}" \
    -e CRITICAL_VUS="${LOAD_CRITICAL_VUS:-4}" \
    -e LOW_VUS="${LOAD_LOW_VUS:-20}" \
    k6 run /scripts/priority-load-shedding.js \
    --summary-export "/results/$(basename "$summary")" | tee "$OUT/${arm}.log"
  cp "atlas-application/build/k6-results/$(basename "$summary")" "$OUT/${arm}.json"
}

# EXP-181: LOAD_ARMS=enabled처럼 일부 arm만 실행할 수 있다. 기본은 EXP-158과 같은 두 arm.
for arm in ${LOAD_ARMS:-disabled enabled}; do
  case "$arm" in
    disabled) run_arm disabled false false ;;
    enabled) run_arm enabled true true ;;
    *) echo "unknown arm: $arm" >&2; exit 2 ;;
  esac
done
printf 'run_id=%s\nout=%s\n' "$RUN_ID" "$OUT"
