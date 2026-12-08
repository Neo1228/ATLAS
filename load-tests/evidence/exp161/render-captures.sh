#!/usr/bin/env bash
# EXP-161 Grafana captures. Run while the cache experiment stack is up.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../../.." && pwd)"
OUT="$ROOT/load-tests/evidence/exp161/artifacts"
GRAFANA="${GRAFANA_URL:-http://127.0.0.1:13001}"
AUTH="${GRAFANA_AUTH:-admin:local-only-change-me}"
FROM="${EXP_FROM:?EXP_FROM epoch seconds required}"
TO="${EXP_TO:?EXP_TO epoch seconds required}"
mkdir -p "$OUT"
curl -fsS -u "$AUTH" \
  "$GRAFANA/render/d-solo/atlas-catalog-cache-local/catalog?orgId=1&panelId=2&from=${FROM}000&to=${TO}000&width=1600&height=650&render=1" \
  -o "$OUT/cache-hit-miss.png"
curl -fsS -u "$AUTH" \
  "$GRAFANA/render/d-solo/atlas-catalog-cache-local/catalog?orgId=1&panelId=3&from=${FROM}000&to=${TO}000&width=1600&height=650&render=1" \
  -o "$OUT/search-p95.png"
shasum -a 256 "$OUT/cache-hit-miss.png" "$OUT/search-p95.png"
