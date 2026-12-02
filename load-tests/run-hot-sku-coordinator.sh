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
# Results: .local/hot-sku-coordinator/<timestamp>/ (git-ignored). No secret is ever printed or written there.
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
compose_file="$repo_root/load-tests/compose-hot-sku-coordinator.yaml"
rates="${RATES:-100 300 500 1000 2000}"
duration="${DURATION:-20s}"
stock="${STOCK:-100}"
warmup_rate=100
warmup_duration=10s
idle_seconds=10
settle_timeout=60
# GATE=redis adds a Redis admission gate (redis:7.4-alpine) in front of the PostgreSQL workflow; default off.
# GATE=precheck uses the Redis-free availability pre-check gate (one location read per request, no order-DB write
# before admission, no redis service). redis and precheck are mutually exclusive.
gate="${GATE:-off}"
# REDIS_KILL_AFTER=<seconds>: stop the redis container that many seconds after the measured k6 run starts.
redis_kill_after="${REDIS_KILL_AFTER:-}"
# JFR=1: 앱 JVM 에 60초 창을 덮는 비행 기록을 걸고, 산출물을 run 디렉터리로 옮긴다(profile 설정, ~1-2% 오버헤드).
jfr="${JFR:-0}"
# KEEP_STACK=1: 끝나도 스택을 남긴다. 기록 파일을 호스트에서 확인한 뒤 손으로 내릴 때 쓴다.
keep_stack="${KEEP_STACK:-0}"
# Redis gate의 command timeout과 breaker cooldown은 애플리케이션이 읽는 변수 이름 그대로 넘긴다.
# 설정하지 않으면 애플리케이션 기본값을 쓴다.
#   ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_COMMAND_TIMEOUT=PT0.05S
#   ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_BREAKER_COOLDOWN=PT10S
case "$gate" in
  off|redis|precheck) ;;
  *) echo "GATE must be off, redis or precheck" >&2; exit 2 ;;
esac
if [[ -n "$redis_kill_after" && ! "$redis_kill_after" =~ ^[0-9]+$ ]]; then
  echo 'REDIS_KILL_AFTER must be an integer number of seconds' >&2; exit 2
fi
if [[ -n "$redis_kill_after" && "$gate" != "redis" ]]; then
  echo 'REDIS_KILL_AFTER requires GATE=redis' >&2; exit 2
fi

[[ "$duration" =~ ^([0-9]+)s$ ]] || { echo 'DURATION must look like 20s' >&2; exit 2; }
duration_seconds="${BASH_REMATCH[1]}"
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
gate_profile=()
services=(order-postgres order-mailpit location-postgres location app)
if [[ "$gate" == "redis" ]]; then
  ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_ENABLED=true
  gate_profile=(--profile gate)
  services=(redis "${services[@]}")
fi
if [[ "$gate" == "precheck" ]]; then
  ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_PRECHECK_ENABLED=true
fi
export ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_ENABLED ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_PRECHECK_ENABLED
if [[ "$jfr" == "1" ]]; then
  # 부팅 38초 뒤 시작해 측정 창(웜업 10초 + 유휴 10초 뒤)과 그 뒤 정착을 덮는다.
  APP_JAVA_TOOL_OPTIONS="${APP_JAVA_TOOL_OPTIONS:--XX:StartFlightRecording=name=hot,settings=profile,delay=25s,duration=100s,filename=/results/hot.jfr}"
  export APP_JAVA_TOOL_OPTIONS
fi
dc() { docker compose -p "$project" -f "$compose_file" --profile load ${gate_profile[@]+"${gate_profile[@]}"} "$@"; }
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
  for _ in $(seq 1 180); do
    if curl -fsS --max-time 2 "$mgmt_url/actuator/health" 2>/dev/null | grep -q '"UP"'; then return 0; fi
    if curl -fsS --max-time 2 "$app_url/actuator/health" 2>/dev/null | grep -q '"UP"'; then return 0; fi
    sleep 1
  done
  return 1
}

# Snapshot of the order DB: transactions, WAL, per-table tuple counters, exact row counts of the workflow tables.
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
    curl -fsS --max-time 2 "$mgmt_url/actuator/prometheus" 2>/dev/null \
      | awk '/^hikaricp_connections_timeout_total/ {print "hikari_timeout_total|" $NF}
             /^atlas_order_admission_gate_total/ { r = $0; sub(/.*result="/, "", r); sub(/".*/, "", r); print "gate|" r "|" $NF }'
  } > "$file"
  echo "snapshot $label ok" >/dev/null
}

run_k6() {
  local run_id="$1" rate="$2" length="$3" summary="$4" log="$5" name="$6"
  dc run --no-deps -T --name "$name" \
    -e RUN_ID="$run_id" -e RATE="$rate" -e DURATION="$length" \
    -e STOCK="$stock" -e SUMMARY_FILE="/results/$summary" \
    k6 run /scenario.js >"$log" 2>&1 || true
  # k6가 요약 없이 끝날 때 원인을 남긴다. OOM으로 죽으면 OOMKilled=true, ExitCode=137이다.
  docker inspect --format 'OOMKilled={{.State.OOMKilled}} ExitCode={{.State.ExitCode}}' "$name" \
    >> "$(dirname "$log")/k6-container.txt" 2>/dev/null || true
}

sample_loop() {
  local flag="$1" dir="$2" ts
  while [[ -e "$flag" ]]; do
    ts="$(python3 -c 'import time; print(int(time.time()))')"
    curl -fsS --max-time 2 "$mgmt_url/actuator/prometheus" 2>/dev/null \
      | awk -v ts="$ts" '/^(hikaricp_connections_(pending|active|max|idle|timeout_total)|process_cpu_usage|system_cpu_usage|tomcat_threads_busy_threads|jvm_threads_live_threads)[ {]/ {print ts, $0}' \
      >> "$dir/actuator.log" || true
    # shellcheck disable=SC2046
    docker stats --no-stream --format '{{.Name}} {{.CPUPerc}} {{.MemUsage}}' \
      $(docker ps -q --filter "label=com.docker.compose.project=$project") 2>/dev/null \
      | sed "s/^/$ts /" >> "$dir/docker-stats.log" || true
    sleep 1
  done
}

# Every 2 s: wait events and ungranted locks of both DBs, one psql exec per DB.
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
    sleep 2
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
  echo "=== rate=$rate stock=$stock duration=$duration project=$project"
  # 이 팔의 호스트 공변량. 시작/끝 load1과 같은 시간 다른 실험 스택의 라벨을 남긴다.
  printf '%s %s\n' "$(date +%s)" "$(uptime | sed 's/.*averages*: //')" > "$run_dir/load-before.txt"
  docker ps --format '{{.Label "atlasexp"}}' | grep -v '^$' | sort | uniq -c > "$run_dir/other-stacks.txt" || true
  dc up -d "${services[@]}" >"$run_dir/compose-up.log" 2>&1
  app_url="http://127.0.0.1:$(dc port app 8080 | awk -F: '{print $NF}')"
  mgmt_url="http://127.0.0.1:$(dc port app 8081 | awk -F: '{print $NF}')"
  stack_ready || { echo "stack did not become healthy; see $run_dir/app.log" >&2; dc logs --no-color app >"$run_dir/app.log" 2>&1 || true; exit 1; }

  # Warm-up on a different SKU: JIT, connection pools, Hibernate/JDBC caches.
  warm_id="$(uuidgen | tr 'A-Z' 'a-z')"
  run_k6 "$warm_id" "$warmup_rate" "$warmup_duration" "rate-$rate/warmup.json" "$run_dir/k6-warmup.log" \
    "$project-k6-warm-$rate"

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
  killer_pid=""
  if [[ -n "$redis_kill_after" ]]; then
    ( sleep "$redis_kill_after"; python3 -c 'import time; print(time.time())' > "$run_dir/redis-stop-epoch.txt"; dc stop -t 1 redis >/dev/null 2>&1 ) &
    killer_pid=$!
  fi
  run_k6 "$run_id" "$rate" "$duration" "rate-$rate/summary.json" "$run_dir/k6.log" \
    "$project-k6-run-$rate"
  if [[ -n "$killer_pid" ]]; then wait "$killer_pid" 2>/dev/null || true; fi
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
  explain_hot_update "$run_dir" "$rate"
  if [[ "$jfr" == "1" ]]; then
    # 녹화는 정착 구간에 끝난다. 파일이 생길 때까지 잠깐 기다린 뒤 run 디렉터리로 옮긴다.
    for _ in $(seq 1 40); do [[ -s "$out/hot.jfr" ]] && break; sleep 1; done
    [[ -s "$out/hot.jfr" ]] && mv "$out/hot.jfr" "$run_dir/app.jfr"
  fi
  order_psql "SELECT workflow_state || '|' || count(*) FROM order_inventory_reservation_workflow WHERE idempotency_key LIKE '${run_id}-%' GROUP BY workflow_state ORDER BY workflow_state" > "$run_dir/workflow-states.txt"
  printf '%s\n' "$nonterminal" > "$run_dir/nonterminal.txt"
  printf '%s %s\n' "$gate" "${redis_kill_after:-none}" > "$run_dir/gate-mode.txt"
  printf 'command_timeout=%s breaker_cooldown=%s k6_cpus=%s\n' "${ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_COMMAND_TIMEOUT:-app-default}" "${ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_BREAKER_COOLDOWN:-app-default}" "${K6_CPUS:-1}" > "$run_dir/gate-config.txt"
  printf '%s %s\n' "$k6_start" "$k6_end" > "$run_dir/k6-window.txt"
  printf '%s\n' "$run_id" > "$run_dir/run-id.txt"
  printf '%s\n' "$duration_seconds" > "$run_dir/duration-seconds.txt"
  dc logs --no-color app > "$run_dir/app.log" 2>&1 || true
grep -ciE 'ERROR|Exception' "$run_dir/app.log" > "$run_dir/app-error-lines.txt" || true
  [[ "$keep_stack" == "1" ]] || dc down -v --remove-orphans >/dev/null 2>&1
  printf '%s %s\n' "$(date +%s)" "$(uptime | sed 's/.*averages*: //')" > "$run_dir/load-after.txt"
done

release_run_lock
python3 "$repo_root/load-tests/hot-sku-coordinator-report.py" "$out" "$stock"
printf 'results=%s\n' "$out"
