# EXP-190 #1255 재측정 단계 함수. env.sh <tag> 와 run-lib.sh 다음에 source 한다.
#   source env.sh evb; source run-lib.sh; source rerun-lib.sh
# 모든 단계는 원자료를 저장소 밖 $EVB_OUT 에 남기고 한 줄 요약(RESULT/CLEAN/DIRTY/...)을 출력한다.
EVB_RUN_ID="${EVB_RUN_ID:-b1255}"; export EVB_RUN_ID
EVB_TOKEN=evb-local-service-token-0123456789abcdef
EVB_TOPIC=atlas.catalog.product-changes
ATLAS_APP_IMAGE="${ATLAS_APP_IMAGE:-$(S image "${EVB_COMMIT:-HEAD}")}"; export ATLAS_APP_IMAGE
export EV_JAVA_TOOL_OPTIONS="${EV_JAVA_OPTS_EXTRA:-}"
PG_PORT="${EV_INDEXER_PG_PORT:-28101}"; OS_PORT="${EV_INDEXER_OS_PORT:-28102}"; OSE_PORT="${EV_OPENSEARCH_PORT:-29200}"
PROM="http://127.0.0.1:${EV_PROM_PORT:-29090}"

vm_load1() { colima ssh -- cat /proc/loadavg 2>/dev/null | awk '{print $1}'; }

# wait_clean <label> [max_s]: 호스트와 Colima VM 의 load1 이 모두 8 미만일 때까지 5초 간격으로 기다린다. 못 기다리면 DIRTY(반환 1).
wait_clean() {
  local label="$1" max="${2:-180}" t0=$SECONDS h v
  while :; do
    h="$(load1)"; v="$(vm_load1)"
    if awk -v h="$h" -v v="$v" 'BEGIN{exit !(h<8 && v<8)}'; then
      printf '%s\t%s\tCLEAN\t%s\t%s\t%s\n' "$(now_ms)" "$label" "$h" "$v" "$((SECONDS-t0))" >> "$EVB_OUT/clean.tsv"
      echo "CLEAN $label host_load1=$h vm_load1=$v waited_s=$((SECONDS-t0))"; return 0
    fi
    if (( SECONDS-t0 >= max )); then
      printf '%s\t%s\tDIRTY\t%s\t%s\t%s\n' "$(now_ms)" "$label" "$h" "$v" "$((SECONDS-t0))" >> "$EVB_OUT/clean.tsv"
      echo "DIRTY $label host_load1=$h vm_load1=$v waited_s=$((SECONDS-t0))"; return 1
    fi
    sleep 5
  done
}

sq() { S psql "$EVB_TAG" -c "$1"; }                         # 쓰기 DB 한 줄 질의
sq_search() { S compose "$EVB_TAG" exec -T search-postgres psql -XAt -U atlas_search -d atlas_search -c "$1"; }
prom() { curl -fsS --data-urlencode "query=$1" ${2:+--data-urlencode "time=$2"} "$PROM/api/v1/query" \
  | jq -r '.data.result[]|[(.metric.job // .metric.consumergroup // .metric.name // ""), .value[1]]|@tsv'; }
os_count() { curl -fsS "http://127.0.0.1:$OSE_PORT/product_search/_count" 2>/dev/null | jq -r '.count // 0' 2>/dev/null || echo 0; }
topic_total() { kaf /opt/kafka/bin/kafka-get-offsets.sh --bootstrap-server kafka-1:9092 --topic "$EVB_TOPIC" 2>/dev/null | awk -F: '{s+=$3} END{print s+0}'; }

# seed_db: 쓰기 DB 에 300,120건(EXP-123 생성기). product.version 기본값 1(외부 version 0 회피).
seed_db() {
  sq "ALTER TABLE product ALTER COLUMN version SET DEFAULT 1" >/dev/null
  cat "$R/atlas-application/src/test/resources/search/product-search-relevance.sql" "$R/load-tests/catalog-search/product-search-scale.sql" \
    | S psql "$EVB_TAG" -v n=300000 > "$EVB_OUT/seed.log" 2>&1
  sq "VACUUM ANALYZE product" >/dev/null; sq "VACUUM ANALYZE product_channel_availability" >/dev/null
  echo "SEED products=$(sq 'SELECT count(*) FROM product')"
}

# scan_fill: 원본 전체 스캔으로 B 와 C 를 동시에 채운다(H6 의 전체 스캔 소요, 2차 창과 같은 동시 조건). 소요 ms 를 scan-<pg|os>.ms 에 남긴다.
scan_fill() {
  local c
  mark scan-start
  for c in pg:$PG_PORT os:$OS_PORT; do
    ( s=$(now_ms)
      curl -fsS -m 1800 -X POST -H "X-Atlas-Service-Token: $EVB_TOKEN" "http://127.0.0.1:${c#*:}/api/internal/read-model/products/reindex" > "$EVB_OUT/scan-${c%%:*}.json"
      echo $(( $(now_ms) - s )) > "$EVB_OUT/scan-${c%%:*}.ms" ) &
  done
  wait
  mark scan-end
  echo "SCAN pg_ms=$(cat "$EVB_OUT/scan-pg.ms") $(cat "$EVB_OUT/scan-pg.json") os_ms=$(cat "$EVB_OUT/scan-os.ms") $(cat "$EVB_OUT/scan-os.json") pg_rows=$(sq_search 'SELECT count(*) FROM product_search') os_docs=$(os_count)"
}

# hotset: 핫셋 1,000건을 API 로 만든다(상품 생성 경로도 outbox 이벤트를 낸다).
hotset() {
  S k6 "$EVB_TAG" event-platform/b-catalog-read-model/k6/write.js -e MODE=seed -e RUN_ID="$EVB_RUN_ID" > "$EVB_OUT/hotset.log" 2>&1 || true
  python3 - "$EVB_OUT/hotset.log" "$EVB_OUT/hotset.json" <<'PY'
import json, re, sys
text = open(sys.argv[1]).read()
m = re.search(r'HOTSET (\{.*?\})(?:"| source|\n)', text.replace('\\"', '"'))
if not m: sys.exit("HOTSET line not found")
data = json.loads(m.group(1)); open(sys.argv[2], "w").write(json.dumps(data))
print("HOTSET products=%d" % len(data["productIds"]))
PY
}

# pair_run <label> <host:port> <path> <search_rate> <search_dur> <write_rate> <write_dur>: 검색과 쓰기를 동시에 낸다.
pair_run() {
  local label="$1" host="$2" path="$3" srate="$4" sdur="$5" wrate="$6" wdur="$7"
  mark "$label-start"
  write_run "$label" "$wrate" "$wdur" > /dev/null &
  search_run "$label" "$host" "$srate" "$sdur" "$path"
  wait
  mark "$label-end"
  echo "WRITE $label $(cat "$EVB_OUT/$label.write")"
}

# c_p95_run <n>: 후보 C 100건/s p95 연속 3회 중 n번째(검색 35초 + 쓰기 50건/s 40초 동시, 2차 창과 같은 구성).
c_p95_run() {
  local n="$1" label="c100-$1"
  wait_clean "$label" 180 || { echo "DISCARD $label (dirty start)"; return 1; }
  pair_run "$label" indexer-os:8080 /api/read-model/products/search 100 35s 50 40s
  echo "LAG $label pg=$(lag catalog-search-pg) os=$(lag catalog-search-os)"
}

check_consistency() { python3 "$HERE_B/consistency.py" "$EVB_TAG" --store both | tee "$EVB_OUT/consistency-$1.txt"; }

# write_path_check: 합친 구조의 쓰기 경로(상품 변경 outbox, relay, Kafka, indexer)가 도는지 센다.
write_path_check() {
  echo "OUTBOX $(sq "SELECT count(*) || ' total, ' || count(*) FILTER (WHERE published_at IS NOT NULL) || ' published, ' || count(*) FILTER (WHERE published_at IS NULL) || ' unpublished' FROM product_change_event")"
  echo "TOPIC_MESSAGES $(topic_total)"
  echo "RELAY_PUBLISHED $(curl -fsS "http://127.0.0.1:${EV_MGMT_PORT:-28181}/actuator/prometheus" | awk '/^atlas_catalog_change_relay_published_total/ {print $2}')"
  prom 'sum by (job) (catalog_search_index_applied_total)' | sed 's/^/INDEXER_APPLIED /'
  prom 'sum by (job) (catalog_search_index_ignored_total)' | sed 's/^/INDEXER_IGNORED /'
}

# lag0_since <group> <t_end_ms> <timeout_s>: t_end 부터 consumer group lag 0 이 될 때까지 걸린 초(소수 1자리) 또는 TIMEOUT
lag0_since() {
  local g="$1" t_end="$2" to="$3" v
  while :; do
    v="$(lag "$g")"
    if [[ "$v" == 0 ]]; then python3 -c "import time;print(round(time.time()-$t_end/1000,1))"; return 0; fi
    python3 -c "import time,sys; sys.exit(0 if time.time()-$t_end/1000 < $to else 1)" || { echo "TIMEOUT(lag=$v)"; return 1; }
    sleep 2
  done
}

# burst <A|B|C> <host:port> <path>: 쓰기 150건/s + 검색 1,500건/s 60초. 지연, 오류, dropped, lag 최대, 회복 시간, outbox 미발행.
burst() {
  local cand="$1" host="$2" path="$3" label="burst-$1" t_end sampler
  wait_clean "$label" 200 || { echo "DISCARD $label (dirty start)"; return 1; }
  : > "$EVB_OUT/$label.lag"
  ( end=$((SECONDS+80)); while (( SECONDS < end )); do
      echo "$(now_ms),$(lag catalog-search-pg),$(lag catalog-search-os),$(sq 'SELECT count(*) FROM product_change_event WHERE published_at IS NULL' 2>/dev/null)" >> "$EVB_OUT/$label.lag"; sleep 3; done ) &
  sampler=$!
  SEARCH_VUS=300 pair_run "$label" "$host" "$path" 1500 60s 150 60s
  t_end="$(now_ms)"
  kill "$sampler" 2>/dev/null || true; wait "$sampler" 2>/dev/null || true
  echo "RECOVERY $label pg_s=$(lag0_since catalog-search-pg "$t_end" 300) os_s=$(lag0_since catalog-search-os "$t_end" 300)"
  echo "LAGMAX $label $(awk -F, '{if($2>a)a=$2; if($3>b)b=$3; if($4>c)c=$4} END{print "pg="a+0, "os="b+0, "outbox_unpublished="c+0}' "$EVB_OUT/$label.lag")"
  prom 'histogram_quantile(0.99, sum by (le, job) (increase(catalog_search_index_lag_seconds_bucket[150s])))' "$(python3 -c "import time;print(time.time())")" | sed "s/^/LAG_P99_150S $label /"
  check_consistency "$label"
}

# replay: 이벤트 로그 replay 소요(72시간 보관 안). outbox 에 원본 전 행을 넣어 topic 을 채우고, 두 저장소를 비운 뒤 indexer 를 새 consumer group 으로 기동해
# 저장소 행 수가 원본 상품 수와 같아질 때까지 잰다. 시간 시작은 indexer 컨테이너 기동 명령(JVM 기동 포함, 전체 스캔 쪽은 JVM 이미 실행)이다.
replay() {
  local n t0 tf pgdone osdone pgc osc grp="${1:-r1}"
  # DIRTY 면 중단한다. EVB_ALLOW_DIRTY=1 이면 DIRTY 표기를 남기고 진행하며 그 값은 판정에 쓰지 않는 참고 값이다(규칙 밖 판단).
  wait_clean "replay-$grp" "${EVB_CLEAN_WAIT:-240}" || { [[ -n "${EVB_ALLOW_DIRTY:-}" ]] && echo "PROCEED_DIRTY replay-$grp (참고 값, 판정 제외)" || { echo "DISCARD replay-$grp (dirty start, 중단)"; return 1; }; }
  n="$(sq 'SELECT count(*) FROM product')"
  mark replay-fill-start
  sq "INSERT INTO product_change_event(product_id) SELECT product_id FROM product" >/dev/null
  tf="$(now_ms)"
  until [[ "$(sq 'SELECT count(*) FROM product_change_event WHERE published_at IS NULL')" == 0 ]]; do sleep 2; (( $(now_ms) - tf < 900000 )) || { echo "RELAY TIMEOUT"; return 1; }; done
  echo "REPLAY_FILL rows=$n relay_s=$(python3 -c "print(round(($(now_ms)-$tf)/1000,1))") topic_messages=$(topic_total)"
  S compose "$EVB_TAG" stop indexer-pg indexer-os >/dev/null 2>&1
  sq_search "TRUNCATE product_search" >/dev/null
  curl -fsS -X DELETE "http://127.0.0.1:$OSE_PORT/product_search" >/dev/null
  sleep 2
  echo "REPLAY_CLEARED pg_rows=$(sq_search 'SELECT count(*) FROM product_search') os_docs=$(curl -s "http://127.0.0.1:$OSE_PORT/product_search/_count" | jq -r '.count // "index_gone"')"
  : > "$EVB_OUT/replay.tsv"; pgdone=""; osdone=""
  mark replay-start; t0="$(now_ms)"
  EV_B_GROUP_PG="catalog-search-pg-$grp" EV_B_GROUP_OS="catalog-search-os-$grp" S compose "$EVB_TAG" up -d --force-recreate --no-deps indexer-pg indexer-os >/dev/null 2>&1
  while :; do
    pgc="$(sq_search 'SELECT count(*) FROM product_search' 2>/dev/null || echo 0)"; osc="$(os_count)"
    printf '%s\t%s\t%s\n' "$(( $(now_ms) - t0 ))" "$pgc" "$osc" >> "$EVB_OUT/replay.tsv"
    [[ -z "$pgdone" && "${pgc:-0}" -ge "$n" ]] && pgdone=$(( $(now_ms) - t0 ))
    [[ -z "$osdone" && "${osc:-0}" -ge "$n" ]] && osdone=$(( $(now_ms) - t0 ))
    [[ -n "$pgdone" && -n "$osdone" ]] && break
    (( $(now_ms) - t0 < 1200000 )) || { echo "REPLAY TIMEOUT pg=$pgc os=$osc"; break; }
    sleep 3
  done
  mark replay-end
  echo "REPLAY target=$n pg_ms=${pgdone:-TIMEOUT} os_ms=${osdone:-TIMEOUT}"
  for s in indexer-pg indexer-os; do echo "BOOT $s $(docker logs "atlas-ev-$EVB_TAG-$s-1" 2>&1 | grep -o 'Started [A-Za-z]* in [0-9.]* seconds' | head -1)"; done
  check_consistency replay
}
