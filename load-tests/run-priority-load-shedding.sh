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
OUT="docs/03-experiments/evidence/${RUN_ID}"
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
  ATLAS_LOAD_SHEDDING_LOW_LIMIT=2 \
  ATLAS_LOAD_SHEDDING_CRITICAL_LIMIT=8 \
  "${COMPOSE[@]}" up -d --build --force-recreate application postgres-exporter prometheus grafana grafana-image-renderer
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
  "${COMPOSE[@]}" run --rm \
    -e BASE_URL=http://application:8080 \
    -e EXPECT_SHED="$expect" \
    -e DURATION="${LOAD_DURATION:-20s}" \
    -e CRITICAL_VUS="${LOAD_CRITICAL_VUS:-4}" \
    -e LOW_VUS="${LOAD_LOW_VUS:-20}" \
    k6 run /scripts/priority-load-shedding.js \
    --summary-export "/results/$(basename "$summary")" | tee "$OUT/${arm}.log"
  cp "atlas-application/build/k6-results/$(basename "$summary")" "$OUT/${arm}.json"
}

run_arm disabled false false
run_arm enabled true true
printf 'run_id=%s\nout=%s\n' "$RUN_ID" "$OUT"
