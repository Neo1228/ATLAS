#!/usr/bin/env bash
# End-to-end harness: one buyer pays a success-only PayPal stub while the
# buyer-side PostgreSQL is stopped at a selected fence, then restarted; the
# script waits for recovery and audits the invariants in README.md and
# docs/03-experiments/EXP-136-payment-failover-buyer-db-stop.md.
#
#   ./run.sh                                  # point=authorized (cheapest, no DDL fence)
#   ./run.sh capture-before-ledger            # stop inside settlement insert
#   ./run.sh claim-before-commit              # stop after location CLAIMED, before buyer commit
#
# Preconditions (checked, never built here; no Gradle is run):
#   * atlas-application/build/libs/atlas-application.jar
#   * atlas-inventory-location/build/libs/atlas-inventory-location.jar
#   * JDK 25 (bootJar toolchain) and python3
#   * docker with postgres:18.6 and axllent/mailpit:v1.34.0 already pulled
#
# The arm budget is <=5 minutes including stack start and cleanup. Results are
# written to a fresh temporary directory that is printed at startup. No Gradle
# build is performed here.
set -euo pipefail
set -o pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="${REPO:-$(cd "$HERE/../.." && pwd)}"
POINT="${1:-authorized}"
case "$POINT" in
  authorized|capture-before-ledger|claim-before-commit) ;;
  *) echo "usage: $0 [authorized|capture-before-ledger|claim-before-commit]" >&2; exit 2 ;;
esac

APP_JAR="${APP_JAR:-$REPO/atlas-application/build/libs/atlas-application.jar}"
LOCATION_JAR="${LOCATION_JAR:-$REPO/atlas-inventory-location/build/libs/atlas-inventory-location.jar}"
[[ -f "$APP_JAR" ]] || { echo "missing $APP_JAR (build once: ./gradlew :atlas-application:bootJar)" >&2; exit 2; }
[[ -f "$LOCATION_JAR" ]] || { echo "missing $LOCATION_JAR (build once: ./gradlew :atlas-inventory-location:bootJar)" >&2; exit 2; }

command -v docker >/dev/null || { echo "docker is required" >&2; exit 2; }
command -v python3 >/dev/null || { echo "python3 is required" >&2; exit 2; }
command -v curl >/dev/null || { echo "curl is required" >&2; exit 2; }

JAVA_BIN=""
JAVA_HOME_25="$(/usr/libexec/java_home -v 25 2>/dev/null || true)"
for candidate in "${JAVA_HOME:-}" "$JAVA_HOME_25" "$(command -v java || true)"; do
  [[ -n "$candidate" ]] || continue
  bin="$candidate"
  [[ "$bin" == */bin/java ]] || bin="$candidate/bin/java"
  [[ -x "$bin" ]] || continue
  if "$bin" -version 2>&1 | head -1 | grep -q '"25\.'; then
    JAVA_BIN="$bin"
    break
  fi
done
[[ -n "$JAVA_BIN" ]] || { echo "JDK 25 is required (set JAVA_HOME to a JDK 25 home)" >&2; exit 2; }

APP_PORT="${APP_PORT:-28190}"
LOC_PORT="${LOC_PORT:-28090}"
STUB_PORT="${STUB_PORT:-28099}"
MAILPIT_HTTP_PORT="${MAILPIT_HTTP_PORT:-28025}"
MAILPIT_SMTP_PORT="${MAILPIT_SMTP_PORT:-11025}"
ORDER_PG_PORT="${ORDER_PG_PORT:-25440}"
LOCATION_PG_PORT="${LOCATION_PG_PORT:-25441}"
LOCATION_ID="00000000-0000-0000-0000-000000000001"

for port in "$APP_PORT" "$LOC_PORT" "$STUB_PORT" "$MAILPIT_HTTP_PORT" "$MAILPIT_SMTP_PORT" \
            "$ORDER_PG_PORT" "$LOCATION_PG_PORT"; do
  if python3 - "$port" <<'PY'
import socket, sys
port = int(sys.argv[1])
sock = socket.socket()
try:
    sock.bind(("127.0.0.1", port))
except OSError:
    sys.exit(1)
finally:
    sock.close()
PY
  then :; else echo "port 127.0.0.1:$port is already in use (override the matching env var)" >&2; exit 2; fi
done

RUN_ID="${RUN_ID:-pf-$(date +%H%M%S)-$$}"
PROJECT="atlas-payfail-${POINT//[^a-z0-9]/}-$$"
OUT_DIR="${OUT_DIR:-$(mktemp -d)}"
mkdir -p "$OUT_DIR"
COMPOSE="$HERE/compose.yaml"
{
  echo "load1_before_stack=$(uptime | sed 's/.*load averages*: //')"
  if [[ -x "$REPO/.omp/scripts/measure-lock.sh" ]]; then
    "$REPO/.omp/scripts/measure-lock.sh" status 2>&1 || true
  fi
} > "$OUT_DIR/load.txt"

DB_PASSWORD="${DB_PASSWORD:-$(python3 -c 'import secrets;print(secrets.token_hex(16))')}"
LOCATION_DB_PASSWORD="${LOCATION_DB_PASSWORD:-$(python3 -c 'import secrets;print(secrets.token_hex(16))')}"
INVENTORY_LOCATION_SERVICE_TOKEN="${INVENTORY_LOCATION_SERVICE_TOKEN:-$(python3 -c 'import secrets;print(secrets.token_hex(32))')}"
ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN="${ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN:-$(python3 -c 'import secrets;print(secrets.token_hex(32))')}"
ATLAS_JWT_SIGNING_SECRET="${ATLAS_JWT_SIGNING_SECRET:-$(python3 -c 'import secrets;print(secrets.token_hex(32))')}"
ACCOUNT_PASSWORD="${ACCOUNT_PASSWORD:-$(python3 -c 'import secrets;print("Pf-" + secrets.token_urlsafe(18))')}"

export PAYFAIL_TAG="${PAYFAIL_TAG:-payfail}"
export ORDER_DB_PASSWORD="$DB_PASSWORD"
export LOCATION_DB_PASSWORD
export ORDER_PG_PORT LOCATION_PG_PORT MAILPIT_HTTP_PORT MAILPIT_SMTP_PORT

PIDS=()
cleanup() {
  local status=$?
  trap - EXIT INT TERM
  for pid in "${PIDS[@]:-}"; do
    [[ -n "$pid" ]] || continue
    kill -TERM "$pid" 2>/dev/null || true
  done
  for pid in "${PIDS[@]:-}"; do
    [[ -n "$pid" ]] || continue
    for _ in $(seq 1 40); do kill -0 "$pid" 2>/dev/null || break; sleep 0.1; done
    kill -KILL "$pid" 2>/dev/null || true
    wait "$pid" 2>/dev/null || true
  done
  echo "load1_after_teardown=$(uptime | sed 's/.*load averages*: //')" >> "$OUT_DIR/load.txt" 2>/dev/null || true
  if [[ "${KEEP_STACK:-0}" == "1" ]]; then
    echo "[keep] docker project $PROJECT left running; remove with: docker compose -p $PROJECT -f $COMPOSE down -v" >&2
  else
    docker compose -p "$PROJECT" -f "$COMPOSE" down -v --remove-orphans >/dev/null 2>&1 || true
  fi
  exit "$status"
}
trap cleanup EXIT INT TERM

echo "[stack] project=$PROJECT point=$POINT out=$OUT_DIR"
docker compose -p "$PROJECT" -f "$COMPOSE" up -d >/dev/null

pg_ready() {
  local service=$1 user=$2 db=$3
  for _ in $(seq 1 90); do
    if docker compose -p "$PROJECT" -f "$COMPOSE" exec -T "$service" \
         pg_isready -U "$user" -d "$db" >/dev/null 2>&1; then
      return 0
    fi
    sleep 1
  done
  echo "$service did not become ready" >&2
  return 1
}
pg_ready order-postgres atlas atlas_order
pg_ready location-postgres atlas_inventory atlas_inventory

# ---- PayPal stub -----------------------------------------------------------------
python3 "$HERE/paypal_stub.py" --port "$STUB_PORT" >>"$OUT_DIR/paypal-stub.log" 2>&1 &
PIDS+=("$!")
for _ in $(seq 1 60); do
  curl -fsS "http://127.0.0.1:$STUB_PORT/health" >/dev/null 2>&1 && break
  sleep 0.5
done
curl -fsS "http://127.0.0.1:$STUB_PORT/health" >/dev/null || { echo "PayPal stub did not start" >&2; exit 1; }

# ---- inventory-location service ---------------------------------------------------
env \
  INVENTORY_LOCATION_PORT="$LOC_PORT" \
  INVENTORY_LOCATION_DB_URL="jdbc:postgresql://127.0.0.1:$LOCATION_PG_PORT/atlas_inventory" \
  INVENTORY_LOCATION_DB_USER=atlas_inventory \
  INVENTORY_LOCATION_DB_PASSWORD="$LOCATION_DB_PASSWORD" \
  INVENTORY_LOCATION_SERVICE_TOKEN="$INVENTORY_LOCATION_SERVICE_TOKEN" \
  FULFILLMENT_LOCATION_ID="$LOCATION_ID" \
  INVENTORY_RESERVATION_TTL=PT5M \
  "$JAVA_BIN" -XX:MaxRAMPercentage=50 -jar "$LOCATION_JAR" \
  --inventory.reservation-ttl=PT5M \
  >>"$OUT_DIR/location.log" 2>&1 &
PIDS+=("$!")
for _ in $(seq 1 180); do
  curl -fsS "http://127.0.0.1:$LOC_PORT/actuator/health" >/dev/null 2>&1 && break
  sleep 1
done
curl -fsS "http://127.0.0.1:$LOC_PORT/actuator/health" >/dev/null || { echo "location service did not start" >&2; exit 1; }

# ---- application -----------------------------------------------------------------
# PayPal timeouts are left at production defaults: claim lease =
# 3*(connect 2s + read 10s) + 5s = 41s (ADR-0120). The arm budget covers that
# wait. Recovery worker leases/polls are shortened only to bound total time.
# Reservation lease PT8S satisfies half-lease > connect+read+1s.
env \
  ATLAS_SERVER_ADDRESS=127.0.0.1 \
  ATLAS_SERVER_PORT="$APP_PORT" \
  ATLAS_PUBLIC_BASE_URL="http://127.0.0.1:$APP_PORT" \
  ATLAS_DB_URL="jdbc:postgresql://127.0.0.1:$ORDER_PG_PORT/atlas_order" \
  ATLAS_DB_USER=atlas \
  ATLAS_DB_PASSWORD="$DB_PASSWORD" \
  ATLAS_DB_CONNECTION_TIMEOUT_MS=500 \
  ATLAS_JWT_SIGNING_SECRET="$ATLAS_JWT_SIGNING_SECRET" \
  ATLAS_JWT_ALLOW_EPHEMERAL_KEY=false \
  SPRING_MAIL_HOST=127.0.0.1 \
  SPRING_MAIL_PORT="$MAILPIT_SMTP_PORT" \
  MANAGEMENT_HEALTH_MAIL_ENABLED=false \
  ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS=1 \
  ATLAS_PAYMENT_PROVIDER=paypal \
  ATLAS_PAYPAL_WEBHOOK_RETRY_ENABLED=false \
  PAYPAL_BASE_URL="http://127.0.0.1:$STUB_PORT" \
  PAYPAL_CLIENT_ID=stub-client \
  PAYPAL_CLIENT_SECRET=stub-secret \
  ATLAS_PAYPAL_LOCAL_PROXY_ENABLED=true \
  ATLAS_EXCHANGE_RATE_PROVIDER=bok-ecos \
  ATLAS_PAYMENT_BOK_ECOS_BASE_URL="http://127.0.0.1:$STUB_PORT" \
  BOK_ECOS_API_KEY=stub-key \
  ATLAS_PAYMENT_PAYPAL_CONNECT_TIMEOUT=PT2S \
  ATLAS_PAYMENT_PAYPAL_READ_TIMEOUT=PT10S \
  ATLAS_PAYMENT_RECOVERY_WORKER_ENABLED=true \
  ATLAS_PAYMENT_RECOVERY_INITIAL_DELAY=PT1S \
  ATLAS_PAYMENT_RECOVERY_INITIAL_POLL_DELAY=PT1S \
  ATLAS_PAYMENT_RECOVERY_POLL_INTERVAL=PT0.5S \
  ATLAS_PAYMENT_RECOVERY_LEASE_DURATION=PT10S \
  ATLAS_PAYMENT_RECOVERY_BASE_BACKOFF=PT0.5S \
  ATLAS_PAYMENT_RECOVERY_MAX_BACKOFF=PT2S \
  ATLAS_ORDER_INVENTORY_RESERVATION_ENABLED=true \
  INVENTORY_LOCATION_SERVICE_TOKEN="$INVENTORY_LOCATION_SERVICE_TOKEN" \
  ATLAS_ORDER_INVENTORY_RESERVATION_SERVICE_TOKEN="$INVENTORY_LOCATION_SERVICE_TOKEN" \
  ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN="$ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN" \
  ATLAS_ORDER_INVENTORY_RESERVATION_LOCATION_ENDPOINTS="$LOCATION_ID=http://127.0.0.1:$LOC_PORT" \
  ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_WORKER_ENABLED=true \
  ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_LEASE_DURATION=PT8S \
  ATLAS_ORDER_INVENTORY_RESERVATION_RECOVERY_POLL_INTERVAL=PT0.5S \
  ATLAS_ORDER_INVENTORY_RESERVATION_CONNECT_TIMEOUT=250ms \
  ATLAS_ORDER_INVENTORY_RESERVATION_READ_TIMEOUT=PT2S \
  "$JAVA_BIN" -XX:MaxRAMPercentage=55 \
  "-Datlas.payment.bok-ecos.base-url=http://127.0.0.1:$STUB_PORT" \
  -jar "$APP_JAR" \
  --atlas.order-inventory-reservation.enabled=true \
  --atlas.order-inventory-reservation.location-endpoints="$LOCATION_ID=http://127.0.0.1:$LOC_PORT" \
  >>"$OUT_DIR/app.log" 2>&1 &
PIDS+=("$!")
for _ in $(seq 1 240); do
  if curl -fsS "http://127.0.0.1:$APP_PORT/actuator/health" >/dev/null 2>&1; then break; fi
  sleep 1
done
curl -fsS "http://127.0.0.1:$APP_PORT/actuator/health" >/dev/null || {
  echo "application did not become healthy; see $OUT_DIR/app.log" >&2
  tail -40 "$OUT_DIR/app.log" >&2 || true
  exit 1
}

{
  echo "run_id=$RUN_ID"
  echo "point=$POINT"
  echo "started_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "commit=$(git -C "$REPO" rev-parse HEAD 2>/dev/null || echo unknown)"
  echo "app_jar=$APP_JAR"
  echo "app_jar_sha256=$(shasum -a 256 "$APP_JAR" | cut -d' ' -f1)"
  echo "location_jar=$LOCATION_JAR"
  echo "location_jar_sha256=$(shasum -a 256 "$LOCATION_JAR" | cut -d' ' -f1)"
  echo "java=$("$JAVA_BIN" -version 2>&1 | head -1)"
} >"$OUT_DIR/meta.txt"

python3 "$HERE/harness.py" \
  --point "$POINT" \
  --project "$PROJECT" \
  --compose-file "$COMPOSE" \
  --app-url "http://127.0.0.1:$APP_PORT" \
  --location-url "http://127.0.0.1:$LOC_PORT" \
  --stub-url "http://127.0.0.1:$STUB_PORT" \
  --mailpit-url "http://127.0.0.1:$MAILPIT_HTTP_PORT" \
  --location-token "$INVENTORY_LOCATION_SERVICE_TOKEN" \
  --password "$ACCOUNT_PASSWORD" \
  --run-id "$RUN_ID" \
  --out-dir "$OUT_DIR" \
  --converge-timeout "${CONVERGE_TIMEOUT:-120}"
