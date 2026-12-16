#!/usr/bin/env bash
# Hot-SKU flash-sale baseline for the PostgreSQL-only order coordinator.
#
# For every offered rate it brings up a FRESH isolated compose project (own network and volumes, throwaway
# secrets, fixed CPU/memory limits, free loopback ports), warms the JVM, measures a constant-arrival-rate flood of
# single-unit orders against ONE seeded SKU (stock << orders, so most orders are rejected), collects the order-DB
# cost and the application saturation signals, checks the stock invariants, and tears the project down.
#
# Usage: load-tests/run-hot-sku-coordinator.sh            # rates 100 300 500 1000 2000, 20s each, stock 100
#        RATES="500 1000" STOCK=100 load-tests/run-hot-sku-coordinator.sh
#        SKUS=10 RATES=2000 DURATION=60s STOCK=100 load-tests/run-hot-sku-coordinator.sh
#        APP_REPLICAS=2 RATES=2000 DURATION=60s load-tests/run-hot-sku-coordinator.sh
# Results: .local/hot-sku-coordinator/<timestamp>/ (git-ignored). No secret is ever printed or written there.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# Dedicated fixed-window branch: do not inherit the baseline's error masking,
# early settle, wildcard cleanup, or temporary chmod policy.
if [[ "${TRANSPORT_AUDIT:-0}" == 1 ]]; then
  exec python3 -B "$repo_root/load-tests/reservation-transport/run.py" "$@"
fi
compose_file="$repo_root/load-tests/compose-hot-sku-coordinator.yaml"
rates="${RATES:-100 300 500 1000 2000}"
duration="${DURATION:-20s}"
stock="${STOCK:-100}"
# SKUS>1이면 같은 재고 수량(STOCK)을 가진 독립 SKU 여러 개에 주문을 분산한다.
skus="${SKUS:-1}"
warmup_rate=100
warmup_duration=10s
warmup_stock=""
warmup_settle="${WARMUP_SETTLE:-0}"
idle_seconds=10
settle_timeout=60
# GATE=redis adds a Redis admission gate (redis:7.4-alpine) in front of the PostgreSQL workflow; default off.
# GATE=redis-sentinel uses Redis primary/replica + 3 sentinels and the app's Sentinel URI path.
# GATE=precheck uses the Redis-free availability pre-check gate (one location read per request, no order-DB write
# before admission, no redis service). redis and precheck are mutually exclusive.
gate="${GATE:-off}"
# EXECUTOR=ramp: 도착률을 0에서 RATES까지 RAMP_SECONDS 동안 선형으로 올린 뒤 유지한다(EXP-180 C 팔). 기본 constant는 step.
executor="${EXECUTOR:-constant}"
ramp_seconds="${RAMP_SECONDS:-10}"
# K6_RW=1: k6 지표를 1초 간격으로 Prometheus remote write로 보낸다. OBSERVABILITY=1이 필요하며 GUI 증거 실행에만 쓴다.
k6_rw="${K6_RW:-0}"
# POLL=1: k6가 202 workflow를 terminal까지 polling한다. 기본은 submit 처리량 측정.
poll="${POLL:-0}"
poll_interval_ms="${POLL_INTERVAL_MS:-1000}"
poll_timeout_ms="${POLL_TIMEOUT_MS:-30000}"
max_vus="${MAX_VUS:-3000}"
# polling 동시 VU = admitted rate × poll interval(Little's law). stock 1,000이 burst로 모두
# admit되면 최대 1,000 VU가 5초 동안 점유된다. generator 2개면 500씩이므로 600을 preallocate한다.
# 300이면 2,000/s에서 active VU가 부족해 dropped가 발생한다(EXP-152).
pre_vus="${PRE_VUS:-}"
if [[ "$poll" == "1" && -z "$pre_vus" ]]; then
  pre_vus=600
fi
# polling 실행의 기본 k6 메모리는 6g다. 1g에서는 VU 스케줄링이 무너져 dropped가 급증했다.
if [[ "$poll" == "1" && -z "${K6_MEM_LIMIT:-}" ]]; then
  export K6_MEM_LIMIT=6g
fi
# REDIS_KILL_AFTER=<seconds>: stop the redis container that many seconds after the measured k6 run starts.
redis_kill_after="${REDIS_KILL_AFTER:-}"
# REDIS_FAILOVER_AFTER=<seconds>: request Sentinel failover that many seconds after the measured k6 run starts.
redis_failover_after="${REDIS_FAILOVER_AFTER:-}"
# REDIS_STOP_PRIMARY_AFTER=<seconds>: stop the old primary; Sentinel must promote the replica.
redis_stop_primary_after="${REDIS_STOP_PRIMARY_AFTER:-}"
# JFR=1: 앱 JVM 에 60초 창을 덮는 비행 기록을 걸고, 산출물을 run 디렉터리로 옮긴다(profile 설정, ~1-2% 오버헤드).
jfr="${JFR:-0}"
# PROFILE=1: JFR + async-profiler flamegraph for the measured arm. The profiler runs inside the app container.
profile="${PROFILE:-0}"
# PROFILE_EVENT=cpu|alloc: async-profiler event. JFR always records CPU and allocation samples.
profile_event="${PROFILE_EVENT:-cpu}"
if [[ ! "$profile_event" =~ ^(cpu|alloc|lock)$ ]]; then
  echo 'PROFILE_EVENT must be cpu, alloc or lock' >&2; exit 2
fi
if [[ "$profile" == "1" ]]; then jfr=1; fi
asprof_dir="${ASPROF_DIR:-$repo_root/.local/tools/async-profiler-4.0-linux-arm64}"
# KEEP_STACK=1: 끝나도 스택을 남긴다. 기록 파일을 호스트에서 확인한 뒤 손으로 내릴 때 쓴다.
# WEBHOOK_RETRY_BUDGET_RATIO=1.0: DEAD end-to-end처럼 retry budget을 키워야 할 때만 사용한다. 기본값은 0.1.
keep_stack="${KEEP_STACK:-0}"
# APP_CPUS=4: app 컨테이너 CPU 한도(기본 3). 용량 민감도 측정에만 사용한다.
# APP_REPLICAS=2|3: 같은 스택에서 app 컨테이너를 여러 대 띄워 k6가 인스턴스별 URL로 분산한다.
# 기본 1은 기존 단일 인스턴스 측정과 같다. 컨테이너 IP로 직접 분산하므로 compose DNS 분배에 기대지 않는다.
app_replicas="${APP_REPLICAS:-1}"
if [[ ! "$app_replicas" =~ ^[1-3]$ ]]; then
  echo 'APP_REPLICAS must be 1, 2 or 3' >&2; exit 2
fi
# GENERATORS=2|3|4: k6 컨테이너를 여러 개 띄워 도착률을 나눈다. generator CPU 포화를 분리하는 용도.
generators="${GENERATORS:-1}"
if [[ ! "$generators" =~ ^[1-4]$ ]]; then
  echo 'GENERATORS must be 1, 2, 3 or 4' >&2; exit 2
fi
# Redis gate의 command timeout과 breaker cooldown은 애플리케이션이 읽는 변수 이름 그대로 넘긴다.
# 설정하지 않으면 애플리케이션 기본값을 쓴다.
#   ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_COMMAND_TIMEOUT=PT0.05S
#   ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_BREAKER_COOLDOWN=PT10S
if [[ "$executor" != "constant" && "$executor" != "ramp" ]]; then
  echo 'EXECUTOR must be constant or ramp' >&2; exit 2
fi
if [[ ! "$ramp_seconds" =~ ^[1-9][0-9]*$ ]]; then
  echo 'RAMP_SECONDS must be a positive integer' >&2; exit 2
fi
if [[ ! "$stock" =~ ^[0-9]+$ ]]; then
  echo 'STOCK must be a non-negative integer' >&2; exit 2
fi
if [[ "$k6_rw" == "1" && "${OBSERVABILITY:-0}" != "1" ]]; then
  echo 'K6_RW=1 requires OBSERVABILITY=1' >&2; exit 2
fi
case "$gate" in
  off|redis|redis-sentinel|precheck) ;;
  *) echo "GATE must be off, redis, redis-sentinel or precheck" >&2; exit 2 ;;
esac
if [[ -n "$redis_kill_after" && ! "$redis_kill_after" =~ ^[0-9]+$ ]]; then
  echo 'REDIS_KILL_AFTER must be an integer number of seconds' >&2; exit 2
fi
if [[ -n "$redis_kill_after" && "$gate" != "redis" ]]; then
  echo 'REDIS_KILL_AFTER requires GATE=redis' >&2; exit 2
fi
if [[ -n "$redis_failover_after" && ! "$redis_failover_after" =~ ^[0-9]+$ ]]; then
  echo 'REDIS_FAILOVER_AFTER must be an integer number of seconds' >&2; exit 2
fi
if [[ -n "$redis_failover_after" && "$gate" != "redis-sentinel" ]]; then
  echo 'REDIS_FAILOVER_AFTER requires GATE=redis-sentinel' >&2; exit 2
fi
if [[ -n "$redis_stop_primary_after" && ! "$redis_stop_primary_after" =~ ^[0-9]+$ ]]; then
  echo 'REDIS_STOP_PRIMARY_AFTER must be an integer number of seconds' >&2; exit 2
fi
if [[ -n "$redis_stop_primary_after" && "$gate" != "redis-sentinel" ]]; then
  echo 'REDIS_STOP_PRIMARY_AFTER requires GATE=redis-sentinel' >&2; exit 2
fi

[[ "$duration" =~ ^([0-9]+)s$ ]] || { echo 'DURATION must look like 20s' >&2; exit 2; }
duration_seconds="${BASH_REMATCH[1]}"
if [[ "$executor" == "ramp" ]] && (( ramp_seconds >= duration_seconds )); then
  echo 'RAMP_SECONDS must be smaller than DURATION' >&2; exit 2
fi
[[ "$skus" =~ ^[1-9][0-9]*$ ]] && (( skus <= 1000 )) || { echo 'SKUS must be an integer 1..1000' >&2; exit 2; }
for rate in $rates; do
  [[ "$rate" =~ ^[1-9][0-9]*$ ]] || { echo "invalid rate: $rate" >&2; exit 2; }
done

timestamp="$(date +%Y%m%d-%H%M%S)"
out="${OUT:-$repo_root/.local/hot-sku-coordinator/$timestamp}"
mkdir -p "$out"
chmod 777 "$out"   # the k6 container runs as a non-root uid and writes its summary here

# 같은 산출물 디렉터리에서 두 실행이 겹치면 k6 결과가 서로를 덮고 호스트에는 2배 부하가 걸린다.
# 2026-12-02 #803 재측정에서 실제로 3개가 겹쳐 산출물이 무효가 됐다. 디렉터리 생성(mkdir)을 원자 잠금으로 쓴다.
run_lock="$out/.harness-lock"
take_run_lock() {
  local owner
  if mkdir "$run_lock" 2>/dev/null; then
    printf '%s\n' "$$" > "$run_lock/pid"
    return 0
  fi
  owner="$(cat "$run_lock/pid" 2>/dev/null)"
  if [[ -n "$owner" ]] && kill -0 "$owner" 2>/dev/null; then
    echo "another run (pid $owner) is using $out; choose a different OUT" >&2
    return 1
  fi
  # 죽은 소유자의 잠금만 회수한다. 회수와 생성을 한 번에 하지 않으므로 경합하면 다시 실패한다.
  rm -rf "$run_lock"
  mkdir "$run_lock" 2>/dev/null || { echo "another run took $out; choose a different OUT" >&2; return 1; }
  printf '%s\n' "$$" > "$run_lock/pid"
}
release_run_lock() {
  if [[ "$(cat "$run_lock/pid" 2>/dev/null)" == "$$" ]]; then rm -rf "$run_lock"; fi
  return 0
}
if compgen -G "$out/rate-*/summary.json" >/dev/null; then
  echo "$out already contains results; choose a new OUT" >&2
  exit 2
fi
take_run_lock || exit 2

project="atlas-hotsku-coord-$(openssl rand -hex 3)"
# Throwaway secrets: generated per invocation, kept only in this process environment.
DB_PASSWORD="$(openssl rand -hex 16)"
INVENTORY_LOCATION_SERVICE_TOKEN="$(openssl rand -hex 24)"
ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN="$(openssl rand -hex 24)"
ATLAS_JWT_SIGNING_SECRET="$(openssl rand -hex 32)"
RESULTS_DIR="$out"
export DB_PASSWORD INVENTORY_LOCATION_SERVICE_TOKEN ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN \
  ATLAS_JWT_SIGNING_SECRET RESULTS_DIR

ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_ENABLED=false
ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_PRECHECK_ENABLED=false
ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_SENTINEL_ENABLED=false
ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_REDIS_URI=redis://redis:6379
gate_profile=()
obs_profile=()
services=(order-postgres order-mailpit location-postgres location app)
if [[ "${OBSERVABILITY:-0}" == "1" ]]; then
  obs_profile=(--profile observability)
  services+=(prometheus grafana grafana-image-renderer cadvisor)
  # arm마다 plugin을 다시 설치하지 않도록 관측 데이터를 외부 volume에 유지한다.
  docker volume create atlas-observability-grafana >/dev/null
  docker volume create atlas-observability-prometheus >/dev/null
fi
if [[ "$gate" == "redis" ]]; then
  ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_ENABLED=true
  gate_profile=(--profile gate)
  services=(redis "${services[@]}")
fi
if [[ "$gate" == "redis-sentinel" ]]; then
  ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_ENABLED=true
  ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_SENTINEL_ENABLED=true
  ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_REDIS_URI=redis://redis-primary:6379
  ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_SENTINEL_MASTER_ID=atlas-gate
  ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_SENTINEL_NODES=sentinel-1:26379,sentinel-2:26379,sentinel-3:26379
  gate_profile=(--profile gate-sentinel)
  services=(redis-primary redis-replica sentinel-1 sentinel-2 sentinel-3 "${services[@]}")
fi
if [[ "$gate" == "precheck" ]]; then
  ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_PRECHECK_ENABLED=true
fi
export ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_ENABLED ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_PRECHECK_ENABLED   ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_SENTINEL_ENABLED   ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_SENTINEL_MASTER_ID   ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_SENTINEL_NODES   ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_REDIS_URI
if [[ "$jfr" == "1" ]]; then
  # 부팅 38초 뒤 시작해 측정 창(웜업 10초 + 유휴 10초 뒤)과 그 뒤 정착을 덮는다.
  APP_JAVA_TOOL_OPTIONS="${APP_JAVA_TOOL_OPTIONS:--XX:StartFlightRecording=name=hot,settings=profile,delay=25s,duration=100s,filename=/results/hot.jfr}"
  export APP_JAVA_TOOL_OPTIONS
fi
if [[ "$profile" == "1" && ! -x "$asprof_dir/bin/asprof" ]]; then
  echo "PROFILE=1 requires async-profiler: $asprof_dir/bin/asprof" >&2
  echo "run load-tests/profiling/fetch-async-profiler.sh first" >&2
  exit 2
fi
dc() { docker compose -p "$project" -f "$compose_file" --profile load ${gate_profile[@]+"${gate_profile[@]}"} ${obs_profile[@]+"${obs_profile[@]}"} "$@"; }
order_psql() { dc exec -T order-postgres psql -X -U atlas -d atlas_order -At -F '|' -c "$1"; }
location_psql() { dc exec -T location-postgres psql -X -U atlas_inventory -d atlas_inventory -At -F '|' -c "$1"; }

sampler_pid=""
wait_sampler_pid=""
cleanup() {
  local status=$?
  set +e
  if [[ -n "$sampler_pid" ]]; then kill "$sampler_pid" 2>/dev/null; wait "$sampler_pid" 2>/dev/null; fi
  if [[ -n "$wait_sampler_pid" ]]; then kill "$wait_sampler_pid" 2>/dev/null; wait "$wait_sampler_pid" 2>/dev/null; fi
  [[ "$keep_stack" == "1" ]] || dc down -v --remove-orphans >/dev/null 2>&1
  release_run_lock
  exit "$status"
}
trap cleanup EXIT INT TERM

stack_ready() {
  local url all_up
  for _ in $(seq 1 180); do
    all_up=1
    for url in "${app_health_urls[@]}"; do
      if ! curl -fsS --max-time 2 "$url" 2>/dev/null | grep -q '"UP"'; then all_up=0; break; fi
    done
    if (( all_up )); then return 0; fi
    sleep 1
  done
  return 1
}

# Snapshot of the order DB: transactions, WAL, per-table tuple counters, exact row counts of the workflow tables.
# actuator/prometheus 스냅샷(mgmt_url)은 첫 인스턴스 기준이다. APP_REPLICAS>1 이면 앱 지표(hikari, gate)는
# 첫 replica만 담고 DB 지표는 모든 replica가 공유하는 order DB 전체를 담는다.
snapshot() {
  local label="$1" file="$2"
  sleep 2   # pg_stat_* counters are flushed asynchronously
  {
    printf 'epoch|%s\n' "$(python3 -c 'import time; print(time.time())')"
    order_psql "SELECT 'xact|' || (xact_commit + xact_rollback) FROM pg_stat_database WHERE datname = 'atlas_order'"
    order_psql "SELECT 'wal|' || wal_records || '|' || wal_bytes FROM pg_stat_wal"
    order_psql "SELECT 'tbl|' || relname || '|' || n_tup_ins || '|' || n_tup_upd || '|' || n_tup_del FROM pg_stat_user_tables ORDER BY relname"
    local t
    for t in $(order_psql "SELECT relname FROM pg_stat_user_tables WHERE relname LIKE 'order_inventory%' ORDER BY relname"); do
      printf 'rows|%s|%s\n' "$t" "$(order_psql "SELECT count(*) FROM $t")"
    done
    location_psql "SELECT 'locxact|' || (xact_commit + xact_rollback) FROM pg_stat_database WHERE datname = 'atlas_inventory'"
    local i=0 u
    for u in "${mgmt_urls[@]}"; do
      curl -fsS --max-time 2 "$u/actuator/prometheus" 2>/dev/null \
        | awk -v inst="$i" '/^hikaricp_connections_timeout_total/ && inst == 0 {print "hikari_timeout_total|" $NF}
             /^atlas_order_admission_gate_total/ { r = $0; sub(/.*result="/, "", r); sub(/".*/, "", r); print "gate|" inst "|" r "|" $NF }
             /^atlas_order_admission_gate_fail_open_total/ { r = $0; sub(/.*reason="/, "", r); sub(/".*/, "", r); print "fail_open|" inst "|" r "|" $NF }
             /^atlas_http_load_shedding_requests/ { r = $0; sub(/.*result="/, "", r); sub(/".*/, "", r); p = $0; sub(/.*priority="/, "", p); sub(/".*/, "", p); print "load_shedding|" inst "|" p "|" r "|" $NF }
             /^atlas_http_load_shedding_duration_seconds_(sum|count)/ { k = $0; sub(/^atlas_http_load_shedding_duration_seconds_/, "", k); sub(/[{].*/, "", k); p = $0; sub(/.*priority="/, "", p); sub(/".*/, "", p); print "lsdur|" inst "|" p "|" k "|" $NF }
             /^atlas_http_load_shedding_(in_flight|limit)/ { print "load_shedding_" $1 "|" inst "|" $NF }'
      i=$((i + 1))
    done
  } > "$file"
  echo "snapshot $label ok" >/dev/null
}

run_k6() {
  local run_id="$1" rate="$2" length="$3" summary="$4" log="$5" name="$6" generator="${7:-0}"
  # warmup은 JIT/풀 준비만 한다. callback을 붙이면 warmup outbox가 측정 창과 sink fault를 오염시킨다.
  local callback="${CALLBACK_URL:-}"
  local run_stock="$stock"
  local run_executor="$executor"
  local run_pre_vus="$pre_vus"
  local rw_args=()
  if [[ "$name" == *k6-warm-* ]]; then
    callback=""
    run_stock="${warmup_stock:-$stock}"
    run_executor=constant
    run_pre_vus=""   # warmup은 100/s라 기본 VU면 충분하다. 큰 PRE_VUS를 warmup에서 두 번 만들지 않는다.
  elif [[ "$k6_rw" == "1" ]]; then
    rw_args=(-e K6_PROMETHEUS_RW_SERVER_URL=http://prometheus:9090/api/v1/write
             -e K6_PROMETHEUS_RW_PUSH_INTERVAL=1s
             -e "K6_PROMETHEUS_RW_TREND_STATS=p(95),p(99),max,count"
             -e K6_PROMETHEUS_RW_STALE_MARKERS=true)
  fi
  dc run --no-deps -T --name "$name" \
    -e RUN_ID="$run_id" -e RATE="$rate" -e DURATION="$length" \
    -e STOCK="$run_stock" -e SKUS="$skus" -e SUMMARY_FILE="/results/$summary" \
    -e GENERATOR_ID="$generator" \
    -e POLL="$poll" -e POLL_INTERVAL_MS="$poll_interval_ms" -e POLL_TIMEOUT_MS="$poll_timeout_ms" \
    -e MAX_VUS="$max_vus" -e PRE_VUS="$run_pre_vus" -e CALLBACK_URL="$callback" \
    -e COORDINATOR_URLS="$coordinator_urls" \
    -e EXECUTOR="$run_executor" -e RAMP_SECONDS="$ramp_seconds" \
    ${rw_args[@]+"${rw_args[@]}"} \
    k6 run ${rw_args[@]+-o experimental-prometheus-rw} /scenario.js >"$log" 2>&1 || true
  # k6가 요약 없이 끝날 때 원인을 남긴다. OOM으로 죽으면 OOMKilled=true, ExitCode=137이다.
  docker inspect --format 'OOMKilled={{.State.OOMKilled}} ExitCode={{.State.ExitCode}}' "$name" \
    >> "$(dirname "$log")/k6-container.txt" 2>/dev/null || true
}

# 도착률을 generator 수로 나눠 동시에 실행한다. summary/log/name은 generator별로 분리한다.
run_k6_parallel() {
  local run_id="$1" total_rate="$2" length="$3" summary_base="$4" log_base="$5" name_base="$6"
  local pids=() i r summary log name
  for ((i=0; i<generators; i++)); do
    r=$((total_rate / generators + (i < total_rate % generators ? 1 : 0)))
    if (( generators == 1 )); then
      summary="${summary_base}.json"; log="${log_base}.log"; name="$name_base"
    else
      summary="${summary_base}-g${i}.json"; log="${log_base}-g${i}.log"; name="${name_base}-g${i}"
    fi
    run_k6 "$run_id" "$r" "$length" "$summary" "$log" "$name" "$i" &
    pids+=("$!")
  done
  for i in "${pids[@]}"; do wait "$i" || true; done
}

sample_loop() {
  local flag="$1" dir="$2" ts
  # 계측 자체가 측정 구간을 흔들지 않도록 5초 간격으로만 샘플한다(EXP-106 protocol B).
  # actuator.log 는 첫 인스턴스(mgmt_url)만, docker-stats.log 는 모든 컨테이너를 남긴다.
  while [[ -e "$flag" ]]; do
    ts="$(python3 -c 'import time; print(int(time.time()))')"
    curl -fsS --max-time 2 "$mgmt_url/actuator/prometheus" 2>/dev/null \
      | awk -v ts="$ts" '/^(hikaricp_connections_(pending|active|max|idle|timeout_total)|process_cpu_usage|system_cpu_usage|tomcat_threads_busy_threads|jvm_threads_live_threads|atlas_order_admission_gate(_fail_open)?_total|atlas_http_load_shedding_(requests|in_flight|limit))[ {]/ {print ts, $0}' \
      >> "$dir/actuator.log" || true
    # shellcheck disable=SC2046
    docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' \
      $(docker ps -q --filter "label=com.docker.compose.project=$project") 2>/dev/null \
      | sed "s/^/$ts /" >> "$dir/docker-stats.log" || true
    sleep 5
  done
}

# Every 5 s: wait events and ungranted locks of both DBs, one psql exec per DB.
# The rows answer "was the run blocked on a lock or on CPU" without instrumenting the app.
wait_sample_loop() {
  local flag="$1" dir="$2" ts
  while [[ -e "$flag" ]]; do
    ts="$(python3 -c 'import time; print(int(time.time()))')"
    {
      order_psql "SELECT 'order|' || coalesce(wait_event_type, 'CPU') || '|' || coalesce(wait_event, '-') || '|' || count(*)::text
                    FROM pg_stat_activity WHERE datname = 'atlas_order' AND pid <> pg_backend_pid()
                    GROUP BY wait_event_type, wait_event
                  UNION ALL
                  SELECT 'order|lock-wait|ungranted|' || count(*)::text FROM pg_locks WHERE NOT granted" 2>/dev/null
      location_psql "SELECT 'location|' || coalesce(wait_event_type, 'CPU') || '|' || coalesce(wait_event, '-') || '|' || count(*)::text
                    FROM pg_stat_activity WHERE datname = 'atlas_inventory' AND pid <> pg_backend_pid()
                    GROUP BY wait_event_type, wait_event
                  UNION ALL
                  SELECT 'location|lock-wait|ungranted|' || count(*)::text FROM pg_locks WHERE NOT granted" 2>/dev/null
    } | sed "s/^/$ts|/" >> "$dir/pg-wait.log"
    sleep 5
  done
}

# Post-run plan of the exact conditional UPDATE used by reserveAvailable. Uncontended by construction:
# the row is seeded only for this probe and the transaction is rolled back. The plan and buffers are the
# claim; the waiting part of the hot path is the pg-wait.log samples above.
explain_hot_update() {
  local run_dir="$1" rate="$2"
  local sku="explain-hot-$rate"
  location_psql "INSERT INTO inventory_location_stock
      (fulfillment_location_id, seller_id, sku_id, initial_capacity, available_quantity, reserved_quantity, claimed_quantity)
    VALUES ('00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000011', '$sku', 1000000, 1000000, 0, 0)
    ON CONFLICT DO NOTHING" >/dev/null 2>&1 || true
  location_psql "BEGIN;
    EXPLAIN (ANALYZE, BUFFERS) UPDATE inventory_location_stock
      SET available_quantity = available_quantity - 1, reserved_quantity = reserved_quantity + 1
      WHERE fulfillment_location_id = '00000000-0000-0000-0000-000000000001'
        AND seller_id = '00000000-0000-0000-0000-000000000011'
        AND sku_id = '$sku' AND available_quantity >= 1;
    ROLLBACK;" > "$run_dir/explain-hot-update.txt" 2>&1 || true
}

for rate in $rates; do
  run_dir="$out/rate-$rate"
  mkdir -p "$run_dir"
  # k6 컨테이너는 non-root uid로 /results 에 쓴다. runner가 만든 하위 디렉터리 권한을 맞춘다.
  chmod 777 "$run_dir"
  echo "=== rate=$rate stock=$stock duration=$duration project=$project"
  # 이 팔의 호스트 공변량. 시작/끝 load1과 같은 시간 다른 실험 스택의 라벨을 남긴다.
  printf '%s %s\n' "$(date +%s)" "$(uptime | sed 's/.*averages*: //')" > "$run_dir/load-before.txt"
  docker ps --format '{{.Label "atlasexp"}}' | grep -v '^$' | sort | uniq -c > "$run_dir/other-stacks.txt" || true
  # 이 프로젝트 밖 컨테이너의 CPU. 같은 호스트에서 도는 다른 스택이 만드는 배경 부하다(스택 기동 전이라 전부 외부).
  docker stats --no-stream --format '{{.Name}} {{.CPUPerc}}' > "$run_dir/other-containers-before.txt" 2>/dev/null || true
  dc up -d --scale "app=$app_replicas" "${services[@]}" >"$run_dir/compose-up.log" 2>&1
  # app replica 마다 컨테이너 IP(8080, k6가 접속)와 호스트 published 8081 포트(health 확인)를 모은다.
  # compose DNS(`app`)의 replica 분배에 기대지 않고 k6에 명시적 URL 배열을 넘긴다.
  app_cids=()
  read -r -a app_cids <<< "$(dc ps -q app | tr '\n' ' ')"
  if (( ${#app_cids[@]} != app_replicas )); then
    echo "expected $app_replicas app containers, found ${#app_cids[@]}; see $run_dir/compose-up.log" >&2
    dc logs --no-color app >"$run_dir/app.log" 2>&1 || true
    exit 1
  fi
  coordinator_urls=""
  app_instances=""
  app_health_urls=()
  mgmt_urls=()
  first_app_port=""
  first_mgmt_port=""
  for cid in "${app_cids[@]}"; do
    ip="$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$cid")"
    mgmt_port="$(docker port "$cid" 8081/tcp | awk -F: 'NR == 1 {print $NF}')"
    app_port="$(docker port "$cid" 8080/tcp | awk -F: 'NR == 1 {print $NF}')"
    if [[ -z "$ip" || -z "$mgmt_port" || -z "$app_port" ]]; then
      echo "cannot resolve app instance address/ports for $cid" >&2
      exit 1
    fi
    coordinator_urls="${coordinator_urls:+$coordinator_urls,}http://$ip:8080/api/internal/order-inventory/reservations"
    app_instances+="$cid|$ip|$mgmt_port"$'\n'
    app_health_urls+=("http://127.0.0.1:$mgmt_port/actuator/health")
    mgmt_urls+=("http://127.0.0.1:$mgmt_port")
    [[ -n "$first_app_port" ]] || first_app_port="$app_port"
    [[ -n "$first_mgmt_port" ]] || first_mgmt_port="$mgmt_port"
  done
  # 기존 단일 URL 변수는 첫 인스턴스를 가리킨다. health 확인은 각 replica의 8081 포트로 하므로
  # 여기서는 계약 유지용으로만 남긴다.
  # shellcheck disable=SC2034
  app_url="http://127.0.0.1:$first_app_port"
  mgmt_url="http://127.0.0.1:$first_mgmt_port"
  printf '%s\n' "$app_replicas" > "$run_dir/app-replicas.txt"
  # 컨테이너 ID|컨테이너 IP|호스트 published 8081 포트
  printf '%s' "$app_instances" > "$run_dir/app-instances.txt"
  stack_ready || { echo "stack did not become healthy; see $run_dir/app.log" >&2; dc logs --no-color app >"$run_dir/app.log" 2>&1 || true; exit 1; }
  # EXP-181: 기동한 앱이 요청한 critical 한도로 떴는지 게이지로 확인한다. 어긋나면 이 run은 측정하지 않는다.
  expected_critical_limit="${LOAD_SHEDDING_CRITICAL_LIMIT:-8}"
  actual_critical_limit="$(curl -fsS --max-time 2 "$mgmt_url/actuator/prometheus" 2>/dev/null \
    | awk '/^atlas_http_load_shedding_limit[{]priority="critical"/ {print int($NF)}' | head -n 1)"
  printf 'critical=%s high=%s normal=%s low=%s background=%s tomcat_max_threads=%s actual_critical_gauge=%s\n' \
    "$expected_critical_limit" "${LOAD_SHEDDING_HIGH_LIMIT:-12}" "${LOAD_SHEDDING_NORMAL_LIMIT:-12}" \
    "${LOAD_SHEDDING_LOW_LIMIT:-6}" "${LOAD_SHEDDING_BACKGROUND_LIMIT:-2}" "${ATLAS_TOMCAT_MAX_THREADS:-40}" \
    "${actual_critical_limit:-none}" > "$run_dir/load-shedding-limits.txt"
  if [[ "$actual_critical_limit" != "$expected_critical_limit" ]]; then
    echo "critical limit gauge ($actual_critical_limit) differs from LOAD_SHEDDING_CRITICAL_LIMIT ($expected_critical_limit)" >&2
    exit 1
  fi
  profile_cid=""
  if [[ "$profile" == "1" ]]; then
    profile_cid="${app_cids[0]}"
    docker cp "$asprof_dir" "$profile_cid:/tmp/async-profiler"
    docker exec "$profile_cid" chmod +x /tmp/async-profiler/bin/asprof
  fi

  # Warm-up on a different SKU: JIT, connection pools, Hibernate/JDBC caches.
  warmup_rate="${WARMUP_RATE:-100}"
  warmup_duration="${WARMUP_DURATION:-10s}"
  warmup_stock="${WARMUP_STOCK:-$stock}"
  warm_id="$(uuidgen | tr 'A-Z' 'a-z')"
  run_k6_parallel "$warm_id" "$warmup_rate" "$warmup_duration" "rate-$rate/warmup" "$run_dir/k6-warmup" \
    "$project-k6-warm-$rate"
  if [[ "$warmup_settle" == "1" ]]; then
    for _ in $(seq 1 60); do
      warm_pending="$(order_psql "SELECT count(*) FROM order_inventory_reservation_workflow WHERE idempotency_key LIKE '${warm_id}-%' AND workflow_state IN ('PENDING','RETRY_PENDING','COMPENSATING','COMPENSATION_REQUIRED','CANCEL_PENDING')" 2>/dev/null || echo 1)"
      [[ "$warm_pending" == "0" ]] && break
      sleep 2
    done
    printf 'rate=%s duration=%s stock=%s settle=%s pending=%s\n' "$warmup_rate" "$warmup_duration" "$warmup_stock" "$warmup_settle" "$warm_pending" > "$run_dir/warmup.txt"
  else
    printf 'rate=%s duration=%s stock=%s settle=0\n' "$warmup_rate" "$warmup_duration" "$warmup_stock" > "$run_dir/warmup.txt"
  fi

  # Idle background cost (recovery pollers etc.) so it can be subtracted from the measured window.
  snapshot idle-start "$run_dir/idle-start.txt"
  sleep "$idle_seconds"
  snapshot idle-end "$run_dir/idle-end.txt"

  run_id="$(uuidgen | tr 'A-Z' 'a-z')"
  snapshot before "$run_dir/before.txt"
  flag="$run_dir/.sampling"; : > "$flag"
  sample_loop "$flag" "$run_dir" &
  sampler_pid=$!
  wait_sample_loop "$flag" "$run_dir" &
  wait_sampler_pid=$!
  k6_start="$(python3 -c 'import time; print(time.time())')"
  profile_pid=""
  if [[ "$profile" == "1" ]]; then
    docker exec "$profile_cid" sh -c       "nohup /tmp/async-profiler/bin/asprof -d ${duration_seconds}s -e ${profile_event} -o flamegraph -f /results/flamegraph.html 1 > /results/asprof.log 2>&1 & echo \$! > /results/asprof.pid"
    profile_pid=1
  fi
  killer_pid=""
  if [[ -n "$redis_kill_after" ]]; then
    ( sleep "$redis_kill_after"; python3 -c 'import time; print(time.time())' > "$run_dir/redis-stop-epoch.txt"; dc stop -t 1 redis >/dev/null 2>&1 ) &
    killer_pid=$!
  fi
  failover_pid=""
  if [[ -n "$redis_failover_after" ]]; then
    ( sleep "$redis_failover_after"; python3 -c 'import time; print(time.time())' > "$run_dir/redis-failover-epoch.txt"; dc exec -T sentinel-1 redis-cli -p 26379 sentinel failover atlas-gate > "$run_dir/redis-failover.log" 2>&1 ) &
    failover_pid=$!
  fi
  primary_stop_pid=""
  if [[ -n "$redis_stop_primary_after" ]]; then
    ( sleep "$redis_stop_primary_after"; python3 -c 'import time; print(time.time())' > "$run_dir/redis-primary-stop-epoch.txt"; dc stop -t 1 redis-primary > "$run_dir/redis-primary-stop.log" 2>&1 ) &
    primary_stop_pid=$!
  fi
  run_k6_parallel "$run_id" "$rate" "$duration" "rate-$rate/summary" "$run_dir/k6" \
    "$project-k6-run-$rate"
  if [[ -n "$killer_pid" ]]; then wait "$killer_pid" 2>/dev/null || true; fi
  if [[ -n "$failover_pid" ]]; then wait "$failover_pid" 2>/dev/null || true; fi
  if [[ -n "$primary_stop_pid" ]]; then wait "$primary_stop_pid" 2>/dev/null || true; fi
  if [[ "$profile" == "1" ]]; then
    for _ in $(seq 1 90); do
      docker exec "$profile_cid" test -s /results/flamegraph.html >/dev/null 2>&1 && break
      sleep 1
    done
    profile_file="flamegraph.html"
    if [[ "$profile_event" != "cpu" ]]; then profile_file="${profile_event}-flamegraph.html"; fi
    docker cp "$profile_cid:/results/flamegraph.html" "$run_dir/$profile_file" >/dev/null 2>&1 || true
    docker cp "$profile_cid:/results/asprof.log" "$run_dir/asprof.log" >/dev/null 2>&1 || true
    docker cp "$profile_cid:/results/asprof.pid" "$run_dir/asprof.pid" >/dev/null 2>&1 || true
    printf '%s\n' "${duration_seconds}s" > "$run_dir/profile-duration.txt"
    printf '%s\n' "$profile_event" > "$run_dir/profile-event.txt"
  fi
  k6_end="$(python3 -c 'import time; print(time.time())')"
  rm -f "$flag"; wait "$sampler_pid" 2>/dev/null || true; sampler_pid=""
  wait "$wait_sampler_pid" 2>/dev/null || true; wait_sampler_pid=""

  # Let asynchronous workflow work (recovery worker) converge before the final snapshot.
  nonterminal=-1
  for _ in $(seq 1 "$settle_timeout"); do
    nonterminal="$(order_psql "SELECT count(*) FROM order_inventory_reservation_workflow WHERE idempotency_key LIKE '${run_id}-%' AND workflow_state IN ('PENDING','RETRY_PENDING','COMPENSATING','COMPENSATION_REQUIRED','CANCEL_PENDING')")"
    [[ "$nonterminal" == "0" ]] && break
    sleep 1
  done
  snapshot after "$run_dir/after.txt"
  # k6 teardown은 generator별로 끝나는 시각이 달라 stock을 경합해 읽는다. 정착 뒤 DB에서 한 번만 판정한다.
  sku_prefix="hot-coordinator-$run_id"
  stock_row="$(location_psql "SELECT sum(initial_capacity) || '|' || sum(available_quantity) || '|' || sum(reserved_quantity) || '|' || sum(claimed_quantity) || '|' || count(*) FROM inventory_location_stock WHERE sku_id LIKE '${sku_prefix}%'")"
  workflow_reserved="$(order_psql "SELECT count(*) FROM order_inventory_reservation_workflow WHERE idempotency_key LIKE '${run_id}-%' AND workflow_state = 'RESERVED'")"
  python3 - "$stock_row" "$workflow_reserved" > "$run_dir/invariant.json" <<'PYINV'
import json, sys
parts = (sys.argv[1] or "").split("|")
reserved_workflows = int(sys.argv[2])
if len(parts) != 5:
    print(json.dumps({"readable": False}))
else:
    initial, available, reserved, claimed, sku_count = map(int, parts)
    print(json.dumps({
        "readable": True,
        "skuCount": sku_count,
        "initialCapacity": initial,
        "available": available,
        "reserved": reserved,
        "claimed": claimed,
        "capacityConserved": available + reserved + claimed == initial,
        "notOversold": reserved + claimed <= initial and available >= 0,
        "workflowReserved": reserved_workflows,
        "workflowReservedWithinCapacity": reserved_workflows <= initial,
    }, separators=(",", ":")))
PYINV
  explain_hot_update "$run_dir" "$rate"
  if [[ "$jfr" == "1" ]]; then
    # 녹화는 정착 구간에 끝난다. 파일이 생길 때까지 잠깐 기다린 뒤 run 디렉터리로 옮긴다.
    for _ in $(seq 1 40); do [[ -s "$out/hot.jfr" ]] && break; sleep 1; done
    [[ -s "$out/hot.jfr" ]] && mv "$out/hot.jfr" "$run_dir/app.jfr"
    if [[ -s "$run_dir/app.jfr" ]]; then
      jfr_bin="${JAVA_HOME:-/opt/homebrew/opt/openjdk@25}/bin/jfr"
      [[ -x "$jfr_bin" ]] || jfr_bin="$(command -v jfr || true)"
      if [[ -n "$jfr_bin" ]]; then
        "$jfr_bin" summary "$run_dir/app.jfr" > "$run_dir/jfr-summary.txt" 2>&1 || true
        "$jfr_bin" print --events jdk.ExecutionSample --stack-depth 1 "$run_dir/app.jfr" 2>/dev/null \
          | grep -c 'jdk.ExecutionSample' > "$run_dir/jfr-execution-samples.txt" || true
        "$jfr_bin" print --events jdk.ObjectAllocationSample --stack-depth 1 "$run_dir/app.jfr" 2>/dev/null \
          | grep -c 'jdk.ObjectAllocationSample' > "$run_dir/jfr-allocation-samples.txt" || true
        "$jfr_bin" view hot-methods "$run_dir/app.jfr" > "$run_dir/jfr-hot-methods.txt" 2>&1 || true
      fi
    fi
  fi
  order_psql "SELECT workflow_state || '|' || count(*) FROM order_inventory_reservation_workflow WHERE idempotency_key LIKE '${run_id}-%' GROUP BY workflow_state ORDER BY workflow_state" > "$run_dir/workflow-states.txt"
  printf '%s\n' "$nonterminal" > "$run_dir/nonterminal.txt"
  printf '%s %s %s %s\n' "$gate" "${redis_kill_after:-none}" "${redis_failover_after:-none}" "${redis_stop_primary_after:-none}" > "$run_dir/gate-mode.txt"
  printf 'command_timeout=%s breaker_cooldown=%s fail_open=%s sentinel_enabled=%s sentinel_master=%s sentinel_nodes=%s k6_cpus=%s\n' "${ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_COMMAND_TIMEOUT:-app-default}" "${ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_BREAKER_COOLDOWN:-app-default}" "${ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_FAIL_OPEN:-app-default}" "${ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_SENTINEL_ENABLED}" "${ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_SENTINEL_MASTER_ID:-none}" "${ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_SENTINEL_NODES:-none}" "${K6_CPUS:-1}" > "$run_dir/gate-config.txt"
  printf 'skus=%s stock_per_sku=%s poll=%s poll_interval_ms=%s poll_timeout_ms=%s max_vus=%s generators=%s app_cpus=%s tomcat_max_threads=%s accept_count=%s webhook_retry_budget_ratio=%s async_submit=%s security_observations=%s location_http_client=%s\n' "$skus" "$stock" "$poll" "$poll_interval_ms" "$poll_timeout_ms" "$max_vus" "$generators" "${APP_CPUS:-3}" "${ATLAS_TOMCAT_MAX_THREADS:-app-default}" "${ATLAS_TOMCAT_ACCEPT_COUNT:-app-default}" "${WEBHOOK_RETRY_BUDGET_RATIO:-app-default}" "${ATLAS_ORDER_INVENTORY_RESERVATION_ASYNC_SUBMIT:-app-default}" "${SECURITY_OBSERVATIONS:-true}" "${LOCATION_HTTP_CLIENT:-simple}" > "$run_dir/server-config.txt"
  printf '%s %s\n' "$k6_start" "$k6_end" > "$run_dir/k6-window.txt"
  printf 'executor=%s ramp_seconds=%s pre_vus=%s max_vus=%s k6_rw=%s stock=%s\n' "$executor" "$ramp_seconds" "${pre_vus:-default-300}" "$max_vus" "$k6_rw" "$stock" > "$run_dir/experiment-config.txt"
  printf '%s\n' "$run_id" > "$run_dir/run-id.txt"
  printf '%s\n' "$skus" > "$run_dir/skus.txt"
  printf '%s\n' "$duration_seconds" > "$run_dir/duration-seconds.txt"
  # dc logs app 은 모든 replica의 로그를 합친다. APP_REPLICAS>1 이면 app.log 한 파일에 인스턴스 로그가 섞인다.
  dc logs --no-color app > "$run_dir/app.log" 2>&1 || true
grep -ciE 'ERROR|Exception' "$run_dir/app.log" > "$run_dir/app-error-lines.txt" || true
  [[ "$keep_stack" == "1" ]] || dc down -v --remove-orphans >/dev/null 2>&1
  printf '%s %s\n' "$(date +%s)" "$(uptime | sed 's/.*averages*: //')" > "$run_dir/load-after.txt"
  [[ "$keep_stack" == "1" ]] || docker stats --no-stream --format '{{.Name}} {{.CPUPerc}}' > "$run_dir/other-containers-after.txt" 2>/dev/null || true
done

release_run_lock
python3 "$repo_root/load-tests/hot-sku-coordinator-report.py" "$out" "$stock"
printf 'results=%s\n' "$out"
