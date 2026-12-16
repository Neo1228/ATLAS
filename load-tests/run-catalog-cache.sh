#!/usr/bin/env bash
# EXP-161: compare public product search with and without the Redis read cache.
# One app process per arm, same database, same nginx edge, same k6 query mix.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
# #1335는 기존 스택, trap, 기본 포트에 진입하기 전에 별도 소유권 검사를 한다.
if [[ "${SALE_MODE:-}" == boundary ]]; then
  exec python3 load-tests/catalog-search/run-boundary.py
fi
RUN_ID="${LOAD_RUN_ID:-exp161-$(date +%Y%m%d-%H%M%S)}"
OUT="${LOAD_OUT:-load-tests/evidence/exp161/artifacts}"
COMPOSE=(docker compose --project-directory "$ROOT" -f load-tests/compose-global-load-shedding.yaml)
TAG="exp161-catalog-${RUN_ID}"
EDGE_PORT="${ATLAS_GLOBAL_EDGE_PORT:-18080}"
PROM_PORT="${ATLAS_GLOBAL_PROM_PORT:-19091}"
GRAFANA_PORT="${ATLAS_GLOBAL_GRAFANA_PORT:-13001}"
DB_PORT="${ATLAS_GLOBAL_DB_PORT:-55433}"
REDIS_PORT="${ATLAS_GLOBAL_REDIS_PORT:-56379}"
QUERIES='["atlas broad catalog item","atlas broad catalog","atlas needle","running shoes","운동화","backpack","coffee maker","dog food"]'
WARM_QUERIES=("atlas broad catalog item" "atlas broad catalog" "atlas needle" "running shoes" "운동화" "backpack" "coffee maker" "dog food")
export ATLAS_DB_POOL_MAX="${ATLAS_DB_POOL_MAX:-20}"
export ATLAS_LOAD_SHEDDING_ENABLED=false
mkdir -p "$OUT"
cleanup() {
  if [[ "${KEEP_STACK:-0}" == 1 ]]; then
    .omp/scripts/measure-lock.sh release "$TAG" >/dev/null 2>&1 || true
    return
  fi
  ${COMPOSE[@]} down --remove-orphans >/dev/null 2>&1 || true
  .omp/scripts/measure-lock.sh release "$TAG" >/dev/null 2>&1 || true
}
trap cleanup EXIT
.omp/scripts/measure-lock.sh acquire "$TAG" 30

JAVA_HOME="${JDK25_HOME:-/opt/homebrew/opt/openjdk@25}" ./gradlew --no-daemon :Atlas-application:bootJar >/dev/null

wait_http() {
  local url="$1"
  for _ in $(seq 1 120); do curl -fsS "$url" >/dev/null 2>&1 && return 0; sleep 2; done
  return 1
}

start_stack() {
  local cache="$1"
  ATLAS_GLOBAL_DB_PORT="$DB_PORT" ATLAS_GLOBAL_REDIS_PORT="$REDIS_PORT" \
  ATLAS_GLOBAL_EDGE_PORT="$EDGE_PORT" ATLAS_GLOBAL_PROM_PORT="$PROM_PORT" \
  ATLAS_GLOBAL_GRAFANA_PORT="$GRAFANA_PORT" ATLAS_CATALOG_CACHE_ENABLED="$cache" \
  "${COMPOSE[@]}" up -d --build postgres redis mailpit app-a app-b nginx prometheus grafana grafana-image-renderer
  wait_http "http://127.0.0.1:${EDGE_PORT}/api/products?limit=1"
}

seed() {
  "${COMPOSE[@]}" exec -T postgres psql -XAt -v ON_ERROR_STOP=1 -U atlas -d atlas \
    -v sellers=200 -v products_per_seller=500 < load-tests/seed-catalog-read.sql | tail -1
}

SEEDED=false
run_arm() {
  local arm="$1" cache="$2"
  start_stack "$cache"
  if [[ "$SEEDED" != true ]]; then
    seed | tee "$OUT/seed.txt"
    SEEDED=true
  fi
  for _ in 1 2 3 4; do
    for query in "${WARM_QUERIES[@]}"; do
      curl -fsS --get --data-urlencode "q=$query" --data-urlencode "limit=5" \
        "http://127.0.0.1:${EDGE_PORT}/api/products/search" >/dev/null || true
    done
  done
  curl -fsS "http://127.0.0.1:${PROM_PORT}/api/v1/query?query=sum(atlas_catalog_read_cache_hit_total)" \
    > "$OUT/${arm}-cache-before.json" || true
  BASE_URL="http://127.0.0.1:${EDGE_PORT}" ARM="$arm" RATE="${LOAD_RATE:-100}" \
    DURATION="${LOAD_DURATION:-30s}" QUERIES_JSON="$QUERIES" \
    k6 run --summary-export "$OUT/${arm}.json" load-tests/catalog-search/mix.js \
    2>&1 | tee "$OUT/${arm}.log"
  curl -fsS "http://127.0.0.1:${PROM_PORT}/api/v1/query?query=sum(atlas_catalog_read_cache_hit_total)" \
    > "$OUT/${arm}-cache-after.json" || true
  docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' \
    | grep -E "postgres|redis|app-a|app-b" > "$OUT/${arm}-docker-stats.txt" || true
}

run_arm cache-off false
run_arm cache-on true
printf 'run_id=%s\nout=%s\n' "$RUN_ID" "$OUT"
