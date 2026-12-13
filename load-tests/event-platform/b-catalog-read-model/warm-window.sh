#!/usr/bin/env bash
# 부하 워밍업 윈도 한 개(#1255, run-gate.sh warmup 이 부른다): 검색 100건/s 를 15초 보내고 검색 p95(ms)를 마지막 줄에 출력한다.
#   warm-window.sh <host:port> <path>     예) warm-window.sh indexer-os:8080 /api/read-model/products/search
# env.sh 와 run-lib.sh 를 source 하므로 EVB_TAG, EVB_OUT 은 호출한 셸과 같게 둔다.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "$HERE/env.sh" "${EVB_TAG:-evb}" >/dev/null
source "$HERE/run-lib.sh"
host="${1:?host:port}"; path="${2:?path}"
line="$(search_run "settle-${WINDOW_N:-0}" "$host" 100 15s "$path" | tail -1)"
python3 -c 'import json,sys; l=sys.argv[1]; print(json.loads(l.split("RESULT ",1)[1])["search"]["p95"])' "$line"
