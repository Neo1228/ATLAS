#!/usr/bin/env bash
# RETIRED: PayPal stub removed. Use the real PayPal sandbox; this stub-based harness is intentionally disabled.
# Start, stop and restart the two-instance chaos stack.
#
#   ./stack.sh prepare                 build both bootJars (not a measurement; no lock needed)
#   ./stack.sh up                      infra containers + stub + 2 locations + 2 apps
#   ./stack.sh down                    stop host JVMs and remove the compose project
#   ./stack.sh status                  ports, PIDs, health
#   ./stack.sh restart-app a|b         rolling restart of one application JVM
#   ./stack.sh stop-service <name>     docker compose stop (order-postgres, redis, ...)
#   ./stack.sh start-service <name>    docker compose start
#
# Host processes are used because PayPalProperties only accepts a loopback base
# URL. Secrets are generated per invocation into $CHAOS_WORK/state.env (mode 600)
# and never written into the repository.
source "$(dirname "${BASH_SOURCE[0]}")/../lib/atlas-local.sh"
echo "RETIRED: PayPal stub removed; rerun against the real PayPal sandbox with PAYPAL_BASE_URL. See load-tests/REAL_PROVIDER.md." >&2
exit 2
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=${ATLAS_REPO:-$(cd "$HERE/../.." && pwd)}
WORK=${CHAOS_WORK:-$ATLAS_LOCAL/cache/chaos}
PROJECT=${CHAOS_PROJECT:-atlas-chaos}
export CHAOS_TAG=${CHAOS_TAG:-$PROJECT}
STATE="$WORK/state.env"
LOGS="$WORK/logs"
JARS="$WORK/jars"
PROMETHEUS_CONFIG=${PROMETHEUS_CONFIG:-$WORK/prometheus/prometheus.yml}
export PROMETHEUS_CONFIG
ACTION=${1:-}

APP_A_PORT=${APP_A_PORT:-18881}
APP_B_PORT=${APP_B_PORT:-18882}
APP_A_MGMT=${APP_A_MGMT:-18891}
APP_B_MGMT=${APP_B_MGMT:-18892}
LOC_A_PORT=${LOC_A_PORT:-18690}
LOC_B_PORT=${LOC_B_PORT:-18691}
STUB_PORT=${STUB_PORT:-18799}
ORDER_PG_PORT=${ORDER_PG_PORT:-18732}
LOC_A_PG_PORT=${LOC_A_PG_PORT:-18733}
LOC_B_PG_PORT=${LOC_B_PG_PORT:-18734}
REDIS_PORT=${REDIS_PORT:-18739}
MAIL_HTTP_PORT=${MAIL_HTTP_PORT:-18725}
MAIL_SMTP_PORT=${MAIL_SMTP_PORT:-18726}
PROMETHEUS_PORT=${PROMETHEUS_PORT:-18790}
LOCATION_A_ID=${LOCATION_A_ID:-00000000-0000-0000-0000-000000000001}
LOCATION_B_ID=${LOCATION_B_ID:-00000000-0000-0000-0000-000000000002}
APP_JAR=${APP_JAR:-$ROOT/Atlas-application/build/libs/Atlas-application.jar}
LOCATION_JAR=${LOCATION_JAR:-$ROOT/Atlas-inventory-location/build/libs/Atlas-inventory-location.jar}
# JDK 25 selection: explicit JDK25_HOME, then a 25 JAVA_HOME (CI), then the
# macOS java_home registry, then a Homebrew prefix. No machine path is hardcoded.
if [[ -n ${JDK25_HOME:-} ]]; then
  JDK25=$JDK25_HOME
elif [[ -n ${JAVA_HOME:-} ]] && "$JAVA_HOME/bin/java" -version 2>&1 | grep -q 'version "25'; then
  JDK25=$JAVA_HOME
elif JDK25=$(/usr/libexec/java_home -v 25 2>/dev/null); then
  :
elif command -v brew >/dev/null && [[ -d $(brew --prefix openjdk@25 2>/dev/null)/libexec ]]; then
  JDK25=$(brew --prefix openjdk@25)/libexec/openjdk.jdk/Contents/Home
else
  JDK25=""
fi

if [[ -z ${DOCKER_HOST:-} && -S "$HOME/.colima/default/docker.sock" ]]; then
  export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock"
fi

mkdir -p "$WORK" "$LOGS" "$JARS"
chmod 700 "$WORK"

compose() { docker compose -p "$PROJECT" -f "$HERE/compose.yaml" "$@"; }
die() { echo "$1" >&2; exit 2; }
log() { echo "[stack] $*" >&2; }

load_state() {
  [[ -f $STATE ]] || die "no state at $STATE; run: $0 up"
  set -a
  # shellcheck disable=SC1090
  . "$STATE"
  set +a
}

write_state() {
  umask 077
  {
    echo "CHAOS_PROJECT=$PROJECT"
    echo "CHAOS_WORK=$WORK"
    echo "APP_A_PORT=$APP_A_PORT"
    echo "APP_B_PORT=$APP_B_PORT"
    echo "APP_A_MGMT=$APP_A_MGMT"
    echo "APP_B_MGMT=$APP_B_MGMT"
    echo "APP_A_URL=http://127.0.0.1:$APP_A_PORT"
    echo "APP_B_URL=http://127.0.0.1:$APP_B_PORT"
    echo "APP_A_MGMT_URL=http://127.0.0.1:$APP_A_MGMT"
    echo "APP_B_MGMT_URL=http://127.0.0.1:$APP_B_MGMT"
    echo "LOC_A_PORT=$LOC_A_PORT"
    echo "LOC_B_PORT=$LOC_B_PORT"
    echo "LOC_A_URL=http://127.0.0.1:$LOC_A_PORT"
    echo "LOC_B_URL=http://127.0.0.1:$LOC_B_PORT"
    echo "STUB_URL=http://127.0.0.1:$STUB_PORT"
    echo "MAIL_URL=http://127.0.0.1:$MAIL_HTTP_PORT"
    echo "PROMETHEUS_URL=http://127.0.0.1:$PROMETHEUS_PORT"
    echo "ORDER_PG_PORT=$ORDER_PG_PORT"
    echo "LOC_A_PG_PORT=$LOC_A_PG_PORT"
    echo "LOC_B_PG_PORT=$LOC_B_PG_PORT"
    echo "ORDER_DB_PASSWORD=$ORDER_DB_PASSWORD"
    echo "LOCATION_DB_PASSWORD=$LOCATION_DB_PASSWORD"
    echo "JWT_SECRET=$JWT_SECRET"
    echo "LOCATION_TOKEN=$LOCATION_TOKEN"
    echo "ACCOUNT_PASSWORD=$ACCOUNT_PASSWORD"
    echo "LOCATION_A_ID=$LOCATION_A_ID"
    echo "LOCATION_B_ID=$LOCATION_B_ID"
    echo "APP_JAR=$APP_JAR"
    echo "LOCATION_JAR=$LOCATION_JAR"
  } > "$STATE"
  chmod 600 "$STATE"
}

pid_file() { echo "$WORK/$1.pid"; }

is_running() {
  local file
  file=$(pid_file "$1")
  [[ -f $file ]] && kill -0 "$(cat "$file")" 2>/dev/null
}

stop_pid() {
  local name=$1 file
  file=$(pid_file "$name")
  if is_running "$name"; then
    kill -TERM "$(cat "$file")" 2>/dev/null || true
    for _ in $(seq 1 20); do kill -0 "$(cat "$file")" 2>/dev/null || break; sleep 0.5; done
    kill -KILL "$(cat "$file")" 2>/dev/null || true
  fi
  rm -f "$file"
}

wait_http() {
  local url=$1 label=$2 tries=${3:-240}
  for _ in $(seq 1 "$tries"); do
    if curl -fsS -o /dev/null --max-time 2 "$url" 2>/dev/null; then return 0; fi
    sleep 1
  done
  die "$label not ready at $url"
}

port_free() {
  local port=$1
  ! nc -z 127.0.0.1 "$port" 2>/dev/null
}

check_ports() {
  local port
  for port in "$APP_A_PORT" "$APP_B_PORT" "$APP_A_MGMT" "$APP_B_MGMT" \
              "$LOC_A_PORT" "$LOC_B_PORT" "$STUB_PORT" "$ORDER_PG_PORT" \
              "$LOC_A_PG_PORT" "$LOC_B_PG_PORT" "$REDIS_PORT" "$MAIL_HTTP_PORT" \
              "$MAIL_SMTP_PORT" "$PROMETHEUS_PORT" 18791 18792 18793 18794; do
    port_free "$port" || die "port $port is already in use; refusing a contaminated stack"
  done
}

prepare() {
  [[ -n ${JDK25:-} && -x $JDK25/bin/java ]] || die "JDK 25 required: set JDK25_HOME"
  log "building bootJars with $JDK25 (not under the measure lock)"
  ( cd "$ROOT" && JAVA_HOME="$JDK25" ./gradlew --no-daemon -q \
      :Atlas-application:bootJar :Atlas-inventory-location:bootJar -x test )
  log "jars: $APP_JAR $LOCATION_JAR"
}

# PayPal stub removed; use the real sandbox for provider calls.
start_stub() { :; }

start_location() {
  local name=$1 port=$2 db_port=$3 location_id=$4
  env \
    INVENTORY_LOCATION_PORT="$port" \
    INVENTORY_LOCATION_DB_URL="jdbc:postgresql://127.0.0.1:$db_port/atlas_inventory" \
    INVENTORY_LOCATION_DB_USER=atlas_inventory \
    INVENTORY_LOCATION_DB_PASSWORD="$LOCATION_DB_PASSWORD" \
    INVENTORY_LOCATION_SERVICE_TOKEN="$LOCATION_TOKEN" \
    FULFILLMENT_LOCATION_ID="$location_id" \
    "$JDK25/bin/java" -Xmx256m -jar "$LOCATION_JAR" \
    > "$LOGS/location-$name.log" 2>&1 &
  echo $! > "$(pid_file "location-$name")"
}

start_app() {
  local name=$1
  local port=$2
  local mgmt=$3
  local log="$LOGS/app-$name.log"
  env \
    ATLAS_SERVER_ADDRESS=127.0.0.1 ATLAS_SERVER_PORT="$port" \
    ATLAS_PUBLIC_BASE_URL="http://127.0.0.1:$port" \
    SPRING_PROFILES_ACTIVE=observability \
    MANAGEMENT_SERVER_ADDRESS=127.0.0.1 MANAGEMENT_SERVER_PORT="$mgmt" \
    ATLAS_DB_URL="jdbc:postgresql://127.0.0.1:$ORDER_PG_PORT/atlas_order" \
    ATLAS_DB_USER=atlas ATLAS_DB_PASSWORD="$ORDER_DB_PASSWORD" \
    ATLAS_JWT_SIGNING_SECRET="$JWT_SECRET" ATLAS_JWT_ALLOW_EPHEMERAL_KEY=false \
    SPRING_MAIL_HOST=127.0.0.1 SPRING_MAIL_PORT="$MAIL_SMTP_PORT" \
    ATLAS_PAYMENT_PROVIDER=paypal \
    PAYPAL_BASE_URL="http://127.0.0.1:$STUB_PORT" \
    PAYPAL_CLIENT_ID=local-stub PAYPAL_CLIENT_SECRET=local-stub \
    ATLAS_PAYPAL_LOCAL_PROXY_ENABLED=true \
    ATLAS_PAYPAL_WEBHOOK_RETRY_ENABLED=false \
    ATLAS_PAYMENT_RECOVERY_WORKER_ENABLED=true \
    ATLAS_PAYMENT_RECOVERY_INITIAL_DELAY=PT3S \
    ATLAS_PAYMENT_RECOVERY_POLL_INTERVAL=PT1S \
    ATLAS_PAYMENT_RECOVERY_LEASE_DURATION=PT10S \
    ATLAS_EXCHANGE_RATE_PROVIDER=bok-ecos BOK_ECOS_API_KEY=local-stub \
    ATLAS_PAYMENT_BOK_ECOS_BASE_URL="http://127.0.0.1:$STUB_PORT" \
    ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS=500 \
    ATLAS_CHECKOUT_BUYER_LIMIT_RESERVED_UNITS=100000 \
    ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET=PT24H \
    ATLAS_CHECKOUT_BUYER_LIMIT_CANCELLED_HOLD_BUDGET=PT1M \
    ATLAS_ORDER_INVENTORY_RESERVATION_ENABLED=true \
    ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN="$LOCATION_TOKEN" \
    INVENTORY_LOCATION_SERVICE_TOKEN="$LOCATION_TOKEN" \
    ATLAS_ORDER_INVENTORY_RESERVATION_LOCATION_ENDPOINTS="$LOCATION_A_ID=http://127.0.0.1:$LOC_A_PORT;$LOCATION_B_ID=http://127.0.0.1:$LOC_B_PORT" \
    ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_WORKER_ENABLED=true \
    ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_POLL_INTERVAL=PT1S \
    ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_LEASE_DURATION=PT10S \
    ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_ENABLED=true \
    ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_REDIS_URI="redis://127.0.0.1:$REDIS_PORT" \
    ATLAS_ORDERS_EXPIRY_POLL_INTERVAL=PT1S \
    "$JDK25/bin/java" -Xmx640m -jar "$APP_JAR" \
    > "$log" 2>&1 &
  echo $! > "$(pid_file "app-$name")"
}

up() {
  [[ -f $APP_JAR && -f $LOCATION_JAR ]] || die "missing jars; run: $0 prepare"
  [[ -x $JDK25/bin/java ]] || die "JDK 25 required: set JDK25_HOME"
  check_ports
  umask 077
  ORDER_DB_PASSWORD=${ORDER_DB_PASSWORD:-$(openssl rand -base64 18 | tr -d '\n')}
  LOCATION_DB_PASSWORD=${LOCATION_DB_PASSWORD:-$(openssl rand -base64 18 | tr -d '\n')}
  JWT_SECRET=${JWT_SECRET:-$(openssl rand -base64 48 | tr -d '\n')}
  LOCATION_TOKEN=${LOCATION_TOKEN:-$(openssl rand -base64 36 | tr -d '\n')}
  ACCOUNT_PASSWORD=${ACCOUNT_PASSWORD:-$(openssl rand -base64 18 | tr -d '\n')}
  umask 022
  export ORDER_DB_PASSWORD LOCATION_DB_PASSWORD

  log "starting infra containers"
  mkdir -p "$(dirname "$PROMETHEUS_CONFIG")"
  cp "$HERE/prometheus/prometheus.yml" "$PROMETHEUS_CONFIG"
  compose up -d --remove-orphans

  log "waiting for PostgreSQL and Redis"
  for _ in $(seq 1 90); do
    if compose exec -T order-postgres pg_isready -U atlas -d atlas_order >/dev/null 2>&1 \
       && compose exec -T redis redis-cli ping >/dev/null 2>&1; then break; fi
    sleep 1
  done
  compose exec -T order-postgres pg_isready -U atlas -d atlas_order >/dev/null \
    || die "order postgres not ready"
  compose exec -T redis redis-cli ping >/dev/null || die "redis not ready"
  wait_http "http://127.0.0.1:$MAIL_HTTP_PORT/api/v1/info" "mailpit" 60
  wait_http "http://127.0.0.1:$PROMETHEUS_PORT/-/ready" "prometheus" 90

  write_state
  log "starting PayPal stub and inventory-location JVMs"
  start_stub
  start_location a "$LOC_A_PORT" "$LOC_A_PG_PORT" "$LOCATION_A_ID"
  start_location b "$LOC_B_PORT" "$LOC_B_PG_PORT" "$LOCATION_B_ID"
  wait_http "http://127.0.0.1:$LOC_A_PORT/actuator/health" "location A" 120
  wait_http "http://127.0.0.1:$LOC_B_PORT/actuator/health" "location B" 120

  log "starting application JVMs"
  start_app a "$APP_A_PORT" "$APP_A_MGMT"
  wait_http "http://127.0.0.1:$APP_A_MGMT/actuator/health" "app A" 240
  start_app b "$APP_B_PORT" "$APP_B_MGMT"
  wait_http "http://127.0.0.1:$APP_B_MGMT/actuator/health" "app B" 240
  log "stack ready (project $PROJECT, state $STATE)"
}

down() {
  set +e
  if [[ -f $STATE ]]; then load_state; fi
  # `down -v` does not authenticate; the compose file still requires the
  # variables to be set for interpolation.
  export ORDER_DB_PASSWORD=${ORDER_DB_PASSWORD:-unused}
  export LOCATION_DB_PASSWORD=${LOCATION_DB_PASSWORD:-unused}
  local name
  for name in app-a app-b location-a location-b paypal-stub; do stop_pid "$name"; done
  if [[ ${KEEP_INFRA:-0} == 1 ]]; then
    log "KEEP_INFRA=1: compose project left running"
  else
    compose down -v --remove-orphans >/dev/null 2>&1
  fi
  log "stack stopped"
}

restart_app() {
  local which=${1:-}
  load_state
  [[ $which == a || $which == b ]] || die "restart-app needs a or b"
  local port mgmt
  if [[ $which == a ]]; then port=$APP_A_PORT; mgmt=$APP_A_MGMT; else port=$APP_B_PORT; mgmt=$APP_B_MGMT; fi
  log "stopping app $which (port $port)"
  stop_pid "app-$which"
  for _ in $(seq 1 30); do port_free "$port" && break; sleep 0.2; done
  start_app "$which" "$port" "$mgmt"
  wait_http "http://127.0.0.1:$mgmt/actuator/health" "app $which after restart" 240
  log "app $which restarted"
}

status() {
  load_state
  echo "project      $CHAOS_PROJECT"
  echo "state        $STATE"
  for name in app-a app-b location-a location-b paypal-stub; do
    if is_running "$name"; then echo "$name pid $(cat "$(pid_file "$name")")"; else echo "$name down"; fi
  done
  for pair in "app-a $APP_A_MGMT" "app-b $APP_B_MGMT" "location-a $LOC_A_PORT" "location-b $LOC_B_PORT"; do
    set -- $pair
    printf '%s health   %s\n' "$1" "$(curl -fsS --max-time 2 "http://127.0.0.1:$2/actuator/health" 2>/dev/null || echo DOWN)"
  done
  printf 'stub health  %s\n' "$(curl -fsS --max-time 2 "$STUB_URL/health" 2>/dev/null || echo DOWN)"
  compose ps --format '{{.Service}} {{.State}}' 2>/dev/null || true
}

case "$ACTION" in
  prepare) prepare ;;
  up) up ;;
  down) down ;;
  restart-app) restart_app "${2:-}" ;;
  stop-service) load_state; compose stop -t 2 "${2:?service name}" ;;
  start-service) load_state; compose start "${2:?service name}" ;;
  status) status ;;
  *) echo "usage: $0 prepare|up|down|status|restart-app a|b|stop-service <name>|start-service <name>" >&2; exit 2 ;;
esac
