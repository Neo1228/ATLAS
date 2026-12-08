#!/usr/bin/env bash
# EXP-159: two application replicas share one Redis global load-shedding budget.
# Run from the repository root. Builds the bootJar first; this script owns the measure lock.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
RUN_ID="${LOAD_RUN_ID:-exp159-$(date +%Y%m%d-%H%M%S)}"
OUT="load-tests/evidence/exp159/artifacts"
COMPOSE=(docker compose --project-directory "$ROOT" -f load-tests/compose-global-load-shedding.yaml)
TAG="exp159-global-${RUN_ID}"
DB_PORT="${ATLAS_GLOBAL_DB_PORT:-55433}"
REDIS_PORT="${ATLAS_GLOBAL_REDIS_PORT:-56379}"
EDGE_PORT="${ATLAS_GLOBAL_EDGE_PORT:-18080}"
GRAFANA_PORT="${ATLAS_GLOBAL_GRAFANA_PORT:-13001}"
PROM_PORT="${ATLAS_GLOBAL_PROM_PORT:-19091}"
mkdir -p "$OUT"
trap '${COMPOSE[@]} --profile loadtest down --remove-orphans >/dev/null 2>&1 || true; .omp/scripts/measure-lock.sh release "$TAG" >/dev/null 2>&1 || true' EXIT
.omp/scripts/measure-lock.sh acquire "$TAG" 30

JAVA_HOME="${JDK25_HOME:-/opt/homebrew/opt/openjdk@25}" ./gradlew --no-daemon :atlas-application:bootJar >/dev/null

wait_http() {
  local url="$1"
  for _ in $(seq 1 90); do
    if curl -fsS "$url" >/dev/null 2>&1; then return 0; fi
    sleep 2
  done
  return 1
}

start_app_a() {
  local global="$1"
  ATLAS_GLOBAL_DB_PORT="$DB_PORT" ATLAS_GLOBAL_REDIS_PORT="$REDIS_PORT" \
  ATLAS_LOAD_SHEDDING_GLOBAL_ENABLED="$global" \
  "${COMPOSE[@]}" up -d --build app-a postgres redis mailpit
  wait_http "http://127.0.0.1:18081/api/products?limit=1"
}

start_app_b_and_edge() {
  local global="$1"
  ATLAS_GLOBAL_DB_PORT="$DB_PORT" ATLAS_GLOBAL_REDIS_PORT="$REDIS_PORT" \
  ATLAS_LOAD_SHEDDING_GLOBAL_ENABLED="$global" \
  "${COMPOSE[@]}" up -d app-b nginx prometheus grafana grafana-image-renderer
  wait_http "http://127.0.0.1:${EDGE_PORT}/api/products?limit=1"
}

run_arm() {
  local arm="$1" global="$2" expect="$3" critical="$4" low="$5" expect_critical="$6"
  echo "== arm=$arm global=$global expect_shed=$expect critical_vus=$critical low_vus=$low"
  start_app_a "$global"
  start_app_b_and_edge "$global"
  BASE_URL="http://127.0.0.1:${EDGE_PORT}" EXPECT_SHED="$expect" EXPECT_CRITICAL_SHED="$expect_critical" \
    DURATION="${LOAD_DURATION:-15s}" CRITICAL_VUS="$critical" LOW_VUS="$low" \
    k6 run --summary-export "$OUT/${arm}.json" load-tests/priority-load-shedding.js \
    2>&1 | tee "$OUT/${arm}.log"
  curl -fsS "http://127.0.0.1:${PROM_PORT}/api/v1/query?query=atlas_http_load_shedding_global_total" \
    > "$OUT/${arm}-global-prom.json" || true
}

run_arm disabled-global false false 12 1 false
run_arm enabled-global true true 12 1 true
printf 'run_id=%s\nout=%s\n' "$RUN_ID" "$OUT"
