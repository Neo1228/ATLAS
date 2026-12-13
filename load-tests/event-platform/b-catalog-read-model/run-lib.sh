# EXP-190 실행 보조 함수. env.sh 다음에 source 한다. 원자료는 저장소 밖 $EVB_OUT 에 둔다.
#   source env.sh <tag>; source run-lib.sh
: "${EVB_OUT:=$(mktemp -d -t evb-out)}"
mkdir -p "$EVB_OUT"
HERE_B="$R/load-tests/event-platform/b-catalog-read-model"
QUERIES="$(cat "$HERE_B/queries.json")"

now_ms() { python3 -c 'import time; print(int(time.time()*1000))'; }
load1() { sysctl -n vm.loadavg | awk '{print $2}'; }

# mark <label>: 구간 경계를 epoch ms 와 load1 로 남긴다(Grafana 캡처 범위와 공변량).
mark() { printf '%s\t%s\t%s\n' "$(now_ms)" "$(load1)" "$1" | tee -a "$EVB_OUT/marks.tsv"; }

# kaf <args...>: kafka-1 컨테이너의 CLI 실행
kaf() { S compose "$EVB_TAG" exec -T kafka-1 "$@"; }

# lag <group>: topic 의 consumer group lag 합계
lag() {
  kaf /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server kafka-1:9092 --describe --group "$1" 2>/dev/null \
    | awk 'NR>1 && $6 ~ /^[0-9]+$/ {s+=$6} END{print s+0}'
}

# wait_lag0 <group> <timeout_s>: lag 0 까지 걸린 초(소수 1자리)를 출력, 시간 초과면 TIMEOUT
wait_lag0() {
  local g="$1" to="$2" t0 v; t0=$(date +%s.%N)
  while :; do
    v="$(lag "$g")"
    if [[ "$v" == 0 ]]; then python3 -c "import time;print(round(time.time()-$t0,1))"; return 0; fi
    python3 -c "import sys,time; sys.exit(0 if time.time()-$t0 < $to else 1)" || { echo "TIMEOUT(lag=$v)"; return 1; }
    sleep 2
  done
}

# search_run <label> <host:port> <rate> <duration> [path]: mix.js 를 실행하고 RESULT 한 줄을 $EVB_OUT/<label>.search 에 남긴다.
# path 기본값은 원본 앱의 검색 API이고, 읽기 모델 JVM(indexer-pg, indexer-os)은 /api/read-model/products/search 를 준다.
search_run() {
  local label="$1" host="$2" rate="$3" dur="$4" path="${5:-/api/products/search}"
  S k6 "$EVB_TAG" catalog-search/mix.js -e BASE_URL="http://$host" -e SEARCH_PATH="$path" -e ARM="$label" -e RATE="$rate" -e DURATION="$dur" \
    -e LIMIT=5 -e SEARCH_VUS="${SEARCH_VUS:-64}" -e QUERIES_JSON="$QUERIES" 2>&1 | grep '^RESULT\|RESULT ' | sed 's/.*RESULT /RESULT /' > "$EVB_OUT/$label.search" || true
  cat "$EVB_OUT/$label.search"
}

# write_run <label> <rate> <duration> [k6 -e 추가 인자...]: write.js(MODE=run) 실행, RESULT 한 줄을 $EVB_OUT/<label>.write 에 남긴다
write_run() {
  local label="$1" rate="$2" dur="$3"; shift 3
  S k6 "$EVB_TAG" event-platform/b-catalog-read-model/k6/write.js -e MODE=run -e RUN_ID="$EVB_RUN_ID" -e RATE="$rate" -e DURATION="$dur" \
    -e HOTSET_JSON="$(cat "$EVB_OUT/hotset.json")" "$@" 2>&1 | grep 'RESULT ' | sed 's/.*RESULT /RESULT /' > "$EVB_OUT/$label.write" || true
  cat "$EVB_OUT/$label.write"
}

# stats_loop <label> <seconds>: docker stats 를 5초마다 CSV 로 남긴다(백그라운드 실행용)
stats_loop() {
  local label="$1" secs="$2" end=$((SECONDS+$2))
  while (( SECONDS < end )); do
    docker stats --no-stream --format '{{.Name}},{{.CPUPerc}},{{.MemUsage}}' 2>/dev/null | grep "atlas-ev-$EVB_TAG" | sed "s/^/$(now_ms),/" >> "$EVB_OUT/$label.stats"
    sleep 5
  done
}
