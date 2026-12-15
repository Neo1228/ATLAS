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

# wait_clean <label> [max_s]: run 시작 게이트(#1255 교정, 정본은 event-platform/run-gate.sh). 호스트와 VM load1 은 기록만 하고, guard 종료코드 0 과
# 이 스택 컨테이너의 유휴 CPU 합이 VM CPU 의 25% 미만일 때 CLEAN(반환 0). max_s 안에 못 넘기면 DIRTY(반환 1), 잠금이 없으면 반환 7. 결과 줄은 clean.tsv 에 쌓인다.
wait_clean() {
  # EVB_CLEAN_WAIT: 기본 대기 초 조정. 호스트 load1 로 폐기를 우회하는 변수(EVB_ALLOW_DIRTY)는 두지 않는다: DIRTY 는 항상 중단(DISCARD)이고,
  # DIRTY 에서 억지로 돌린 run 은 판정 제외 참고 값으로만 EXP 에 기록한다(3회차 창의 참고 run 이 그 사례).
  local label="$1" max="${2:-${EVB_CLEAN_WAIT:-180}}" line rc
  line="$(bash "$R/load-tests/event-platform/run-gate.sh" start "$EVB_TAG" "$label" "${EVB_LOCK_TAG:-$EVB_TAG}" "$max")"; rc=$?
  printf '%s\t%s\t%s\n' "$(now_ms)" "$label" "$line" >> "$EVB_OUT/clean.tsv"
  echo "$line"
  return "$rc"
}

# stack_up [commit]: (가) 스택 기동 전 호스트 load1 기준선(8 미만)과 guard → 스택 기동. 후보 저장소는 올리지 않는다(cand_up).
stack_up() {
  bash "$R/load-tests/event-platform/run-gate.sh" pre "${EVB_LOCK_TAG:-$EVB_TAG}" || return $?
  S up "$EVB_TAG" "${1:-${EVB_COMMIT:-HEAD}}"
}
# stack_down: 후보 profile 컨테이너와 볼륨까지 지운다(S down 은 켜지지 않은 profile 의 컨테이너를 남긴다).
stack_down() { EVB_SC --profile loadtest down -v --remove-orphans; }

# warmup [max_windows]: (나) 부하 워밍업. 지금 올라와 있는 후보(EVB_CAND)에 검색 100건/s 15초 윈도를 반복해 첫 윈도를 폐기하고 이어진 3 윈도의 p95 가
# 안정(run-gate.sh settle-check)일 때까지 한다. 부하 없는 sleep 은 쓰지 않는다. 안정 판정의 range 가 이 후보 구간의 A/A 노이즈 하한이다.
warmup() {
  local host path
  case "${EVB_CAND:-none}" in
    b) host=indexer-pg:8080; path=/api/read-model/products/search ;;
    c) host=indexer-os:8080; path=/api/read-model/products/search ;;
    cs) host=search-os:8080; path=/api/read-model/products/search ;;   # #1261 검색 전용 JVM(split-lib.sh)
    *) host=application:8080; path=/api/products/search ;;
  esac
  bash "$R/load-tests/event-platform/run-gate.sh" warmup "b-${EVB_CAND:-base}" "${1:-${EVB_WARMUP_MAX_WINDOWS:-8}}" -- \
    bash "$R/load-tests/event-platform/b-catalog-read-model/warm-window.sh" "$host" "$path" | tee -a "$EVB_OUT/warmup.log"
  return "${PIPESTATUS[0]}"
}

# stack_stop: 창 끝에서 스택을 내리지 않고 멈춘다(볼륨과 데이터 유지). 멈춘 컨테이너는 guard 가 보지 않으므로 잠금을 release 해도 된다.
# stack_resume: 다음 창에서 같은 EVB_TAG 로 이어서 기동한다(재적재와 재시드 생략, 후보 저장소는 cand_up 이 올린다).
stack_stop() { EVB_SC stop; }
stack_resume() {
  bash "$R/load-tests/event-platform/run-gate.sh" pre "${EVB_LOCK_TAG:-$EVB_TAG}" || return $?
  EVB_SC start postgres mailpit kafka-1 kafka-2 kafka-3 application prometheus grafana grafana-image-renderer node-exporter postgres-exporter kafka-exporter cadvisor >/dev/null 2>&1 || return 1
  EVB_CAND=none
  warmup
}

# 후보 저장소는 한 번에 하나만 올린다(자원 한도 합 예산: compose.b.yaml 머리 주석). 볼륨은 유지돼 stop 해도 데이터가 남는다.
EVB_SC() { S compose "$EVB_TAG" --profile cand-b --profile cand-c "$@"; }
cand_running() { [[ -n "$(EVB_SC ps -q --status running "$1" 2>/dev/null)" ]]; }

# cand_down <b|c|all>: 후보 컨테이너를 멈춘다(indexer 먼저).
cand_down() {
  case "$1" in
    b) EVB_SC stop indexer-pg search-postgres ;;
    c) EVB_SC stop search-os indexer-os opensearch ;;
    all) EVB_SC stop search-os indexer-pg indexer-os search-postgres opensearch ;;
  esac >/dev/null 2>&1
}

# cand_up <b|c|none>: 다른 후보를 내리고 이 후보를 올린다. 새로 올린 경우에만 indexer 응답, consumer lag 0(멈춘 동안 쌓인 backlog 소화), warmup 을 기다린다.
cand_up() {
  local c="$1" other port grp svcs fresh=0 i
  case "$c" in
    b) other=c; svcs="search-postgres indexer-pg"; port="$PG_PORT"; grp=catalog-search-pg ;;
    c) other=b; svcs="opensearch indexer-os"; port="$OS_PORT"; grp=catalog-search-os ;;
    none) local prev="${EVB_CAND:-}"; cand_down all; EVB_CAND=none; [[ "$prev" == none ]] || warmup; return $? ;;
    *) echo "cand_up: b|c|none"; return 2 ;;
  esac
  cand_down "$other"
  cand_running "${svcs#* }" || fresh=1
  EVB_SC up -d --wait $svcs >/dev/null 2>&1 || { echo "cand_up $c: compose up 실패"; return 1; }
  EVB_CAND="$c"
  (( fresh )) || return 0
  for i in $(seq 1 60); do [[ "$(curl -s -o /dev/null -m 2 -w '%{http_code}' "http://127.0.0.1:$port/")" != 000 ]] && break; sleep 3; done
  echo "CAND_UP $c lag0_s=$(wait_lag0 "$grp" 600)"
  [[ -n "${EVB_SKIP_WARMUP:-}" ]] || warmup   # 빈 저장소의 워밍업은 의미가 없어 scan_fill 은 건너뛰고 스캔 뒤에 부른다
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
  cat "$R/Atlas-application/src/test/resources/search/product-search-relevance.sql" "$R/load-tests/catalog-search/product-search-scale.sql" \
    | S psql "$EVB_TAG" -v n=300000 > "$EVB_OUT/seed.log" 2>&1
  sq "VACUUM ANALYZE product" >/dev/null; sq "VACUUM ANALYZE product_channel_availability" >/dev/null
  echo "SEED products=$(sq 'SELECT count(*) FROM product')"
}

# scan_fill: 원본 전체 스캔으로 B 와 C 를 채운다(H6 의 전체 스캔 소요). 후보를 하나씩 올려 따로 잰다(이전 창은 둘을 동시에 돌려 서로의 CPU 를 나눠 썼다).
# 소요 ms 를 scan-<pg|os>.ms 에 남긴다.
# 인자(pg, os)로 후보를 고를 수 있다(기본 둘 다). 스캔 전 cand_up 은 워밍업을 건너뛰고(빈 저장소), 스캔 뒤에 채워진 저장소로 워밍업한다.
scan_fill() {
  local c name cand port s sel="${*:-pg os}"
  mark scan-start
  for c in pg:b:$PG_PORT os:c:$OS_PORT; do
    IFS=: read -r name cand port <<<"$c"
    [[ " $sel " == *" $name "* ]] || continue
    EVB_SKIP_WARMUP=1 cand_up "$cand" || return 1
    wait_clean "scan-$name" 180 || { echo "DISCARD scan-$name (dirty start)"; return 1; }
    mark "scan-$name-start"; s=$(now_ms)
    curl -fsS -m 1800 -X POST -H "X-Atlas-Service-Token: $EVB_TOKEN" "http://127.0.0.1:$port/api/internal/read-model/products/reindex" > "$EVB_OUT/scan-$name.json"
    echo $(( $(now_ms) - s )) > "$EVB_OUT/scan-$name.ms"
    mark "scan-$name-end"
    echo "SCAN $name ms=$(cat "$EVB_OUT/scan-$name.ms") $(cat "$EVB_OUT/scan-$name.json") $([[ $name == pg ]] && echo "pg_rows=$(sq_search 'SELECT count(*) FROM product_search')" || echo "os_docs=$(os_count)")"
  done
  warmup || return 1   # 마지막 후보(채워진 저장소)의 워밍업
  mark scan-end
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
  bash "$R/load-tests/event-platform/run-gate.sh" end "$EVB_TAG" "$label" | tee -a "$EVB_OUT/clean.tsv"
  echo "WRITE $label $(cat "$EVB_OUT/$label.write")"
}

# p95_run <A|B|C> <n>: 후보 100건/s p95 연속 3회 중 n번째(검색 35초 + 쓰기 50건/s 40초 동시, 2차 창과 같은 구성). 해당 후보만 올린다(A 는 후보 저장소 없음).
# 라벨은 소문자 후보 + 100-n(c100-1 등). 후보마다 3회를 이어서 부르고 끝에 check_consistency 로 정합을 본다.
p95_run() {
  local cand="$1" n="$2" label host path
  label="$(echo "$cand" | tr A-Z a-z)100-$n"
  case "$cand" in
    A) host=application:8080; path=/api/products/search; cand_up none || return 1 ;;
    B) host=indexer-pg:8080; path=/api/read-model/products/search; cand_up b || return 1 ;;
    C) host=indexer-os:8080; path=/api/read-model/products/search; cand_up c || return 1 ;;
    *) echo "p95_run: A|B|C"; return 2 ;;
  esac
  wait_clean "$label" 180 || { echo "DISCARD $label (dirty start)"; return 1; }
  pair_run "$label" "$host" "$path" 100 35s 50 40s
  echo "LAG $label pg=$(lag catalog-search-pg) os=$(lag catalog-search-os)"
}
# c_p95_run <n>: 이전 이름 호환(후보 C).
c_p95_run() { p95_run C "$1"; }

# p95_series <A|B|C>: p95_run 을 연속 3회 CLEAN 으로 채운다. DISCARD(게이트 실패)는 같은 번호를 다시 시도하고 후보당 최대 6번 시도한다.
p95_series() {
  local cand="$1" n=1 tries=0
  while (( n <= 3 && tries < 6 )); do
    tries=$((tries+1))
    if p95_run "$cand" "$n"; then n=$((n+1)); else sleep 30; fi
  done
  (( n > 3 )) || { echo "SERIES_INCOMPLETE $cand done=$((n-1)) tries=$tries"; return 1; }
}

# check_consistency <label> [pg|os|both]: 올라와 있는 후보 저장소만 검사한다(both 는 두 후보가 모두 떠 있을 때만).
check_consistency() { python3 "$HERE_B/consistency.py" "$EVB_TAG" --store "${2:-both}" | tee "$EVB_OUT/consistency-$1.txt"; }

# relevance_run <b|c>: 해당 후보만 올려 관련도 일치율(라벨 질의 64건, limit 5, A 대비)을 잰다. 후보 B 와 C 를 따로 부른다.
relevance_run() {
  local c="$1"
  cand_up "$c" || return 1
  wait_clean "rel-$c" 180 || { echo "DISCARD rel-$c (dirty start)"; return 1; }
  python3 "$HERE_B/relevance.py" --cand "$(echo "$c" | tr a-z A-Z)" --out "$EVB_OUT/relevance-$c.json" | tee "$EVB_OUT/relevance-$c.txt"
}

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

# burst <A|B|C> <host:port> <path>: 쓰기 150건/s + 검색 1,500건/s 60초. 지연, 오류, dropped, lag 최대, 회복 시간, outbox 미발행. 해당 후보만 올린다(A 는 후보 저장소 없음).
burst() {
  local cand="$1" host="$2" path="$3" label="burst-$1" t_end sampler gpg="" gos="" store=""
  case "$cand" in
    A) cand_up none || return 1 ;;
    B) cand_up b || return 1; gpg=catalog-search-pg; store=pg ;;
    C) cand_up c || return 1; gos=catalog-search-os; store=os ;;
  esac
  wait_clean "$label" 200 || { echo "DISCARD $label (dirty start)"; return 1; }
  : > "$EVB_OUT/$label.lag"
  ( end=$((SECONDS+80)); while (( SECONDS < end )); do
      echo "$(now_ms),$([[ -n "$gpg" ]] && lag "$gpg" || echo 0),$([[ -n "$gos" ]] && lag "$gos" || echo 0),$(sq 'SELECT count(*) FROM product_change_event WHERE published_at IS NULL' 2>/dev/null)" >> "$EVB_OUT/$label.lag"; sleep 3; done ) &
  sampler=$!
  SEARCH_VUS=300 pair_run "$label" "$host" "$path" 1500 60s 150 60s
  t_end="$(now_ms)"
  kill "$sampler" 2>/dev/null || true; wait "$sampler" 2>/dev/null || true
  echo "RECOVERY $label pg_s=$(recovery_s "$gpg" "$t_end") os_s=$(recovery_s "$gos" "$t_end")"
  echo "LAGMAX $label $(awk -F, '{if($2>a)a=$2; if($3>b)b=$3; if($4>c)c=$4} END{print "pg="a+0, "os="b+0, "outbox_unpublished="c+0}' "$EVB_OUT/$label.lag")"
  prom 'histogram_quantile(0.99, sum by (le, job) (increase(catalog_search_index_lag_seconds_bucket[150s])))' "$(python3 -c "import time;print(time.time())")" | sed "s/^/LAG_P99_150S $label /"
  [[ -n "$store" ]] && check_consistency "$label" "$store"
  return 0
}
# recovery_s <group> <t_end_ms>: 그 group 이 없으면(올리지 않은 후보) -, 있으면 lag 0 까지 걸린 초 또는 TIMEOUT(lag=n)
recovery_s() { if [[ -z "$1" ]]; then echo -; else lag0_since "$1" "$2" 300 || true; fi; }

# replay [group-suffix]: 이벤트 로그 replay 소요(72시간 보관 안). outbox 에 원본 전 행을 넣어 topic 을 채운 뒤, 후보를 하나씩 저장소를 비우고 indexer 를
# 새 consumer group 으로 기동해 저장소 행 수가 원본 상품 수와 같아질 때까지 잰다. 시간 시작은 indexer 컨테이너 기동 명령(JVM 기동 포함)이다.
# 전체 스캔(scan_fill)과 같은 조건이 되도록 후보를 따로 잰다(이전 창은 두 후보를 동시에 돌렸다). 원자료는 $EVB_OUT/replay.tsv(경과 ms, 후보, 행 수).
replay() {
  local n tf grp="${1:-r1}"
  cand_up none
  wait_clean "replay-$grp" 240 || { echo "DISCARD replay-$grp (dirty start, 중단)"; return 1; }
  n="$(sq 'SELECT count(*) FROM product')"
  mark replay-fill-start
  sq "INSERT INTO product_change_event(product_id) SELECT product_id FROM product" >/dev/null
  tf="$(now_ms)"
  until [[ "$(sq 'SELECT count(*) FROM product_change_event WHERE published_at IS NULL')" == 0 ]]; do
    sleep 2; (( $(now_ms) - tf < 900000 )) || { echo "RELAY TIMEOUT"; return 1; }
  done
  echo "REPLAY_FILL rows=$n relay_s=$(python3 -c "print(round(($(now_ms)-$tf)/1000,1))") topic_messages=$(topic_total)"
  : > "$EVB_OUT/replay.tsv"
  local c
  for c in ${EVB_REPLAY_CANDS:-b c}; do replay_one "$c" "$grp" "$n" || return 1; done   # EVB_REPLAY_CANDS=c 로 후보 C 만(#1257)
}

# replay_one <b|c> <group-suffix> <target_rows>: 한 후보의 replay. 저장소만 올려 비우고, indexer 를 새 group 으로 띄워 센다.
replay_one() {
  local c="$1" grp="$2" n="$3" t0 ms_done="" cnt svc store
  cand_down all
  case "$c" in
    b) svc=indexer-pg; store=pg; EVB_SC up -d --wait search-postgres >/dev/null 2>&1; sq_search "TRUNCATE product_search" >/dev/null ;;
    c) svc=indexer-os; store=os; EVB_SC up -d --wait opensearch >/dev/null 2>&1; curl -fsS -X DELETE "http://127.0.0.1:$OSE_PORT/product_search" >/dev/null ;;
  esac
  sleep 2
  echo "REPLAY_CLEARED $c pg_rows=$([[ $c == b ]] && sq_search 'SELECT count(*) FROM product_search' || echo -) os_docs=$([[ $c == c ]] && { curl -s "http://127.0.0.1:$OSE_PORT/product_search/_count" | jq -r '.count // "index_gone"'; } || echo -)"
  wait_clean "replay-$grp-$c" 240 || { echo "DISCARD replay-$grp-$c (dirty start, 중단)"; return 1; }
  mark "replay-$c-start"; t0="$(now_ms)"
  case "$c" in
    b) EV_B_GROUP_PG="catalog-search-pg-$grp" EVB_SC up -d --force-recreate --no-deps indexer-pg >/dev/null 2>&1 ;;
    c) EV_B_GROUP_OS="catalog-search-os-$grp" EVB_SC up -d --force-recreate --no-deps indexer-os >/dev/null 2>&1 ;;
  esac
  while :; do
    if [[ $c == b ]]; then cnt="$(sq_search 'SELECT count(*) FROM product_search' 2>/dev/null || echo 0)"; else cnt="$(os_count)"; fi
    printf '%s\t%s\t%s\n' "$(( $(now_ms) - t0 ))" "$c" "$cnt" >> "$EVB_OUT/replay.tsv"
    [[ -z "$ms_done" && "${cnt:-0}" -ge "$n" ]] && { ms_done=$(( $(now_ms) - t0 )); break; }
    (( $(now_ms) - t0 < 1200000 )) || { echo "REPLAY TIMEOUT $c count=$cnt"; break; }
    sleep 3
  done
  mark "replay-$c-end"
  echo "REPLAY $c target=$n ms=${ms_done:-TIMEOUT}"
  echo "BOOT $svc $(docker logs "atlas-ev-$EVB_TAG-$svc-1" 2>&1 | grep -o 'Started [A-Za-z]* in [0-9.]* seconds' | head -1)"
  check_consistency "replay-$c" "$store"
}
