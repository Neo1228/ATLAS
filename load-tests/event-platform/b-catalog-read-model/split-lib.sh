# EXP-190(#1261) 검색 전용 JVM 분리와 쓰기 p95 요인 분리 함수. env.sh <tag>, run-lib.sh, rerun-lib.sh, variants-lib.sh 다음에 source 한다.
#   source env.sh evb; source run-lib.sh; source rerun-lib.sh; source variants-lib.sh; source split-lib.sh
# 토폴로지(후보 C, 같은 이미지, 같은 데이터):
#   SPLIT   쓰기 API application, 색인 indexer-os(Kafka consumer), 검색 search-os(search-only) 가 서로 다른 프로세스, 모두 같은 OpenSearch
#   UNSPLIT 검색을 indexer-os(색인과 검색을 함께 맡는 이전 구성, #1259 의 후보 C)로 보냄. 컨테이너는 SPLIT 과 같다
# 칸(요인): refresh_interval 과 translog durability 는 열려 있는 인덱스의 동적 설정(_settings)이라 컨테이너를 다시 만들지 않고 한 번에 하나씩 바꾼다.
# 원자료는 저장소 밖 $EVB_OUT 에 쌓는다(variants.tsv: 한 run 한 줄, os-stats.tsv: run 전후 OpenSearch 통계).

SEARCH_PORT="${EV_SEARCH_OS_PORT:-28103}"
OSE_URL="http://127.0.0.1:${EV_OPENSEARCH_PORT:-29200}"
RM_PATH=/api/read-model/products/search

# search_up: 후보 C(opensearch, indexer-os)는 올라와 있다고 보고 검색 전용 JVM 을 올려 응답을 기다린 뒤 부하 워밍업한다.
search_up() {
  local i
  EVB_SC up -d --wait search-os >/dev/null 2>&1 || { echo "search_up: search-os 기동 실패"; return 1; }
  for i in $(seq 1 60); do [[ "$(curl -s -o /dev/null -m 2 -w '%{http_code}' "http://127.0.0.1:$SEARCH_PORT/")" != 000 ]] && break; sleep 3; done
  EVB_CAND=cs
  # 사전 등록: 부하 워밍업이 UNSTABLE 이면 상한 14 윈도로 한 번 더 한다. 그래도 불안정하면 UNSTABLE 을 기록하고 계속한다(판정은 그대로 받는다).
  warmup || { echo "WARMUP_RETRY cs max_windows=14"; warmup 14 || echo "WARMUP_UNSTABLE cs"; }
  echo "SEARCH_UP port=$SEARCH_PORT image=$(S compose "$EVB_TAG" ps search-os --format '{{.Image}}')"
}

# os_fill: 원본 전체 스캔(재색인)으로 OpenSearch 를 채운다(indexer-os 의 재색인 트리거). 소요 ms 와 문서 수를 남긴다.
os_fill() {
  local s
  wait_clean scan-os 180 || { echo "DISCARD scan-os (dirty start)"; return 1; }
  mark scan-os-start; s=$(now_ms)
  curl -fsS -m 1800 -X POST -H "X-Atlas-Service-Token: $EVB_TOKEN" "http://127.0.0.1:$OS_PORT/api/internal/read-model/products/reindex" > "$EVB_OUT/scan-os.json" || return 1
  echo $(( $(now_ms) - s )) > "$EVB_OUT/scan-os.ms"; mark scan-os-end
  echo "SCAN os ms=$(cat "$EVB_OUT/scan-os.ms") $(cat "$EVB_OUT/scan-os.json") os_docs=$(os_count)"
}

# os_json <jq 식>: OpenSearch REST 응답에서 값을 뽑는다.
os_get() { curl -fsS -m 10 "$OSE_URL$1"; }

# cell_settings <base|refresh|translog>: 한 번에 한 요인만 바꾼다. base 는 refresh_interval 1s(인덱스 생성 값), translog.durability request(기본값).
cell_settings() {
  local body
  case "$1" in
    base) body='{"index":{"refresh_interval":"1s","translog.durability":"request"}}' ;;
    refresh) body='{"index":{"refresh_interval":"5s","translog.durability":"request"}}' ;;
    translog) body='{"index":{"refresh_interval":"1s","translog.durability":"async"}}' ;;
    *) echo "cell_settings: base|refresh|translog"; return 2 ;;
  esac
  curl -fsS -m 10 -X PUT -H 'Content-Type: application/json' "$OSE_URL/product_search/_settings" -d "$body" >/dev/null || { echo "cell_settings $1: 변경 실패"; return 1; }
  EVB_CELL="$1"
  echo "CELL_SETTINGS $1 $(os_get '/product_search/_settings?flat_settings=true' | jq -c '.product_search.settings | {refresh: .["index.refresh_interval"], durability: .["index.translog.durability"]}')"
}

# os_stats: refresh 횟수와 시간, flush 횟수, merge 횟수, translog 연산 수, 색인 문서 수를 탭으로 한 줄(epoch_ms 포함).
os_stats() {
  os_get '/product_search/_stats/refresh,flush,merge,translog,indexing' \
    | jq -r --arg t "$(now_ms)" '.indices.product_search.primaries | [$t, .refresh.total, .refresh.total_time_in_millis, .flush.total, .merges.total, .translog.operations, .translog.uncommitted_operations, .indexing.index_total] | @tsv'
}

# warm_pair_to <host:port> <label>: 검색 100건/s 와 쓰기 100건/s 20초(판정 제외). 설정을 바꾼 직후와 워밍업 시간 칸에서 쓴다.
warm_pair_to() {
  local host="${1:-search-os:8080}" tag="${2:-warm}" token
  token="$(fresh_token)"; [[ -n "$token" ]] || return 1
  write_run "$tag" 100 20s -e PREAUTH_TOKEN="$token" > /dev/null &
  local wpid=$!
  search_run "$tag" "$host" 100 20s "$RM_PATH" > /dev/null
  wait "$wpid"; echo "WARM_PAIR $tag done"
}

# split_run <cell> <n> <host:port> [search_rate=100] [write_rate=100]: 검색과 쓰기를 동시에 낸다. 라벨 v-<cell>-<n>, 판정 규칙은 EXP-190 #1259 와 같다.
# 게이트가 DIRTY 이면 DISCARD(반환 1). 결과 한 줄은 variants.tsv(label, 검색 RESULT, 쓰기 RESULT, clean 줄), run 전후 OpenSearch 통계는 os-stats.tsv.
split_run() {
  local cell="$1" n="$2" host="$3" srate="${4:-100}" wrate="${5:-100}" label="v-$1-$2"
  wait_clean "$label" 180 || { echo "DISCARD $label (dirty start)"; return 1; }
  printf '%s\tbefore\t%s\n' "$label" "$(os_stats)" >> "$EVB_OUT/os-stats.tsv"
  local prof=""   # EVB_PROFILE_OUT 이 있으면 이 run 에 겹쳐 application 의 cpu flamegraph 를 36초 잡는다(판정 칸이 아닌 run 에만 쓴다).
  if [[ -n "${EVB_PROFILE_OUT:-}" ]]; then profile_application 36 "$EVB_PROFILE_OUT" > >(tee -a "$EVB_OUT/profile.log") 2>&1 & prof=$!; fi
  variant_pair "$label" "$host" "$RM_PATH" "$srate" "${EVB_SDUR:-35s}" "$wrate" "${EVB_WDUR:-40s}"
  [[ -n "$prof" ]] && wait "$prof"
  printf '%s\tafter\t%s\n' "$label" "$(os_stats)" >> "$EVB_OUT/os-stats.tsv"
  printf '%s\t%s\t%s\t%s\n' "$label" "$(cat "$EVB_OUT/$label.search" 2>/dev/null)" "$(cat "$EVB_OUT/$label.write" 2>/dev/null)" "$(grep -h "$label" "$EVB_OUT/clean.tsv" | tail -1)" >> "$EVB_OUT/variants.tsv"
  echo "CELL $label settings=${EVB_CELL:-base} host=$host"
}

# split_series <cell> <runs> <host:port>: split_run 을 CLEAN 으로 채운다. DISCARD 는 같은 번호를 다시 시도하고 최대 3번 더 시도한다(사전 등록: 최대 3회 재시도).
split_series() {
  local cell="$1" want="$2" host="$3" n=1 tries=0
  while (( n <= want && tries < want + 3 )); do
    tries=$((tries+1))
    if split_run "$cell" "$n" "$host"; then n=$((n+1)); else sleep 30; fi
  done
  (( n > want )) || { echo "SERIES_INCOMPLETE $cell done=$((n-1)) tries=$tries"; return 1; }
}

# write_only_cell <label-prefix> <n>: 검색 0건/s, 쓰기 100건/s 40초 한 run(OpenSearch, indexer-os, search-os 는 떠 있고 검색만 없다). 결과는 variants.tsv 에 w1-<n> 줄.
write_only_cell() {
  local prefix="$1" n="$2" label token
  label="$prefix-$n"
  wait_clean "$label" 180 || { echo "DISCARD $label"; return 1; }
  token="$(fresh_token)"; [[ -n "$token" ]] || return 1
  printf '%s\tbefore\t%s\n' "$label" "$(os_stats)" >> "$EVB_OUT/os-stats.tsv"
  mark "$label-start"; write_run "$label" 100 40s -e PREAUTH_TOKEN="$token"; mark "$label-end"
  printf '%s\tafter\t%s\n' "$label" "$(os_stats)" >> "$EVB_OUT/os-stats.tsv"
  bash "$R/load-tests/event-platform/run-gate.sh" end "$EVB_TAG" "$label" | tee -a "$EVB_OUT/clean.tsv"
  printf '%s\t-\t%s\n' "$label" "$(cat "$EVB_OUT/$label.write")" >> "$EVB_OUT/variants.tsv"
}

# profile_application <seconds> <out.html>: application(쓰기 API JVM) 컨테이너 PID 1 에 async-profiler 를 붙여 cpu flamegraph(스레드별)를 만든다.
# 백그라운드로 돌려 run 과 겹친다. 도구는 load-tests/profiling/fetch-async-profiler.sh 가 저장소 밖 ignored 디렉터리에 받는다.
profile_application() {
  local secs="$1" out="$2" cid dir
  dir="$(ls -d "$R"/.local/tools/async-profiler-*-linux-arm64 2>/dev/null | head -1)"
  [[ -n "$dir" ]] || { echo "profile_application: async-profiler 없음"; return 1; }
  cid="$(EVB_SC ps -q application)"
  docker cp "$dir" "$cid:/tmp/async-profiler" >/dev/null && docker exec "$cid" chmod +x /tmp/async-profiler/bin/asprof || return 1
  docker exec "$cid" sh -c "/tmp/async-profiler/bin/asprof -d $secs -e cpu -t -o flamegraph -f /tmp/fg.html 1 > /tmp/asprof.log 2>&1"
  docker cp "$cid:/tmp/fg.html" "$out" >/dev/null 2>&1; docker cp "$cid:/tmp/asprof.log" "${out%.html}.log" >/dev/null 2>&1
  [[ -s "$out" ]] && echo "PROFILE $out bytes=$(wc -c < "$out")" || echo "PROFILE_FAIL $(tail -2 "${out%.html}.log" 2>/dev/null | tr '\n' ' ')"
}

# oom_check: 스택 컨테이너의 OOMKilled 와 재시작 수. 하나라도 있으면 그 시각 이후 run 은 무효 표기 대상이다.
oom_check() {
  local id
  for id in $(docker ps -aq --filter "label=atlasexp=$EVB_TAG"); do
    docker inspect -f '{{.Name}} oom={{.State.OOMKilled}} restarts={{.RestartCount}} exit={{.State.ExitCode}} status={{.State.Status}}' "$id"
  done
}
