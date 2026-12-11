#!/usr/bin/env bash
# EXP-190 Grafana 대시보드를 실행 중인 스택에 올린다. provisioning 디렉터리는 checkout 의 grafana/ 를 마운트하므로
# 시나리오 전용 대시보드는 HTTP API 로 올린다(저장소의 공용 대시보드 디렉터리를 늘리지 않는다).
#   import-dashboard.sh   (EV_GRAFANA_PORT, GRAFANA_PASSWORD 는 load-tests/evidence/lib.sh 기본값)
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
source "$here/../../evidence/lib.sh"
ev_need curl python3
payload="$(python3 -c 'import json,sys; print(json.dumps({"dashboard": json.load(open(sys.argv[1])), "overwrite": True, "folderId": 0}))' "$here/dashboard.json")"
curl -fsS -u "$GRAFANA_USER:$GRAFANA_PASSWORD" -H 'Content-Type: application/json' \
  -X POST "$GRAFANA_URL/api/dashboards/db" -d "$payload" >/dev/null
echo "$GRAFANA_URL/d/atlas-b-catalog-read-model"
