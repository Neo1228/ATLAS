#!/usr/bin/env bash
# RETIRED: PayPal stub removed. Use the real PayPal sandbox; this stub-based harness is intentionally disabled.
# Two real JVM processes, one PostgreSQL, one counting PayPal stub.
#
#   ./run.sh prepare        build both bootJars (not under the measure lock)
#   ./run.sh before         main with #798's production change reverted
#   ./run.sh after          main (claim active)
#
# BEFORE is built from `git archive HEAD` plus the reverse of #798's production
# diff (atlas-payment + atlas-application/src/main, which includes V22). No
# worktree and no repository file is touched; the build tree lives in /tmp.
#
# Everything is local: docker only runs postgres:18.6 and mailpit. No PayPal
# Sandbox, no external network, no k6.
echo "RETIRED: PayPal stub removed; rerun against the real PayPal sandbox with PAYPAL_BASE_URL. See load-tests/REAL_PROVIDER.md." >&2
exit 2
set -euo pipefail

ARM="${1:-}"
case "$ARM" in
  before|after|prepare) ;;
  *) echo "usage: $0 before|after|prepare" >&2; exit 2 ;;
esac

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=${ATLAS_REPO:-$(cd "$HERE/../.." && pwd)}
JDK25=${JDK25_HOME:-$(/usr/libexec/java_home -v 25 2>/dev/null || true)}
[[ -n $JDK25 ]] || { echo "JDK 25 required: set JDK25_HOME" >&2; exit 2; }
export JAVA_HOME="$JDK25"
export PATH="$JAVA_HOME/bin:$PATH"

CLAIM_COMMIT=${CLAIM_COMMIT:-8a592d24}
APP_A=18681
APP_B=18682
STUB_PORT=18699
DB_PORT=18632
MAIL_API=18625
MAIL_SMTP=18626
PROJECT=atlas-c2j
N=${N:-100}
SETTLE_MS=${SETTLE_MS:-5000}
STUB_AUTHORIZE_MS=${STUB_AUTHORIZE_MS:-50}
STUB_CAPTURE_MS=${STUB_CAPTURE_MS:-80}
DIAG=${DIAG:-0}

LOG="$HERE/logs"
PRIVATE="$HERE/private"
JARS="$HERE/jars"
mkdir -p "$LOG" "$PRIVATE" "$JARS"
chmod 700 "$PRIVATE"

if [[ -z ${DOCKER_HOST:-} && -S "$HOME/.colima/default/docker.sock" ]]; then
  export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock"
fi

compose() { docker compose -p "$PROJECT" -f "$HERE/compose.yml" "$@"; }
die() { echo "$1" >&2; exit 1; }

# ---------------------------------------------------------------- build ----
build_arm() {
  local arm=$1 tree="$HERE/build-$1" jar="$JARS/atlas-$1.jar"
  if [[ -f $jar && ${REBUILD:-0} != 1 ]]; then
    echo "$jar"
    return
  fi
  rm -rf "$tree"
  mkdir -p "$tree"
  git -C "$ROOT" archive HEAD | tar -x -C "$tree"
  if [[ $arm == before ]]; then
    git -C "$ROOT" diff "$CLAIM_COMMIT^" "$CLAIM_COMMIT" -- \
      atlas-payment atlas-application/src/main \
      atlas-application/src/test/java/com/atlas/payment > "$HERE/claim-prod.patch"
    ( cd "$tree" && git apply -R "$HERE/claim-prod.patch" )
    if grep -q providerCallClaim \
        "$tree/atlas-payment/src/main/java/com/atlas/payment/service/impl/PaymentServiceImpl.java"; then
      die "BEFORE tree still contains the #798 claim code"
    fi
  fi
  echo "building jar for $arm from $(git -C "$ROOT" rev-parse --short HEAD) ..." >&2
  ( cd "$tree" && ./gradlew --no-daemon -q :atlas-application:bootJar -x test ) >&2
  cp "$tree/atlas-application/build/libs/atlas-application.jar" "$jar"
  echo "$jar"
}

if [[ $ARM == prepare ]]; then
  build_arm after >/dev/null
  build_arm before >/dev/null
  echo "jars: $JARS/atlas-after.jar $JARS/atlas-before.jar"
  exit 0
fi

git -C "$ROOT" merge-base --is-ancestor "$CLAIM_COMMIT" HEAD \
  || die "HEAD does not contain $CLAIM_COMMIT (#798); refusing to label arms"
JAR=$(build_arm "$ARM")
[[ -f $JAR ]] || die "missing jar: $JAR"

# --------------------------------------------------------------- ports ----
for port in "$APP_A" "$APP_B" "$STUB_PORT" "$DB_PORT" "$MAIL_API" "$MAIL_SMTP"; do
  if nc -z 127.0.0.1 "$port" 2>/dev/null; then
    die "port $port is already in use; refusing to start a contaminated stack"
  fi
done

# ------------------------------------------------------------- cleanup ----
APP_PID_A=""
APP_PID_B=""
STUB_PID=""
cleanup() {
  local status=$?
  trap - EXIT INT TERM
  set +e
  if [[ -n $APP_PID_A ]]; then kill -TERM "$APP_PID_A" 2>/dev/null; fi
  if [[ -n $APP_PID_B ]]; then kill -TERM "$APP_PID_B" 2>/dev/null; fi
  sleep 1
  if [[ -n $APP_PID_A ]]; then kill -KILL "$APP_PID_A" 2>/dev/null; wait "$APP_PID_A" 2>/dev/null; fi
  if [[ -n $APP_PID_B ]]; then kill -KILL "$APP_PID_B" 2>/dev/null; wait "$APP_PID_B" 2>/dev/null; fi
  if [[ -n $STUB_PID ]]; then kill -KILL "$STUB_PID" 2>/dev/null; wait "$STUB_PID" 2>/dev/null; fi
  if [[ ${KEEP_STACK:-0} != 1 ]]; then
    compose down -v --remove-orphans >/dev/null 2>&1
  fi
  exit $status
}
trap cleanup EXIT INT TERM

wait_http() {
  local url=$1 label=$2 tries=${3:-180}
  for _ in $(seq 1 "$tries"); do
    if curl -fsS -o /dev/null --max-time 2 "$url" 2>/dev/null; then return 0; fi
    sleep 1
  done
  die "$label not ready at $url"
}

# ------------------------------------------------------------------ run ----
START=$(date +%s)
LOAD_BEFORE=$(sysctl -n vm.loadavg 2>/dev/null || uptime)

compose down -v --remove-orphans >/dev/null 2>&1 || true
compose up -d postgres mailpit >/dev/null
for _ in $(seq 1 60); do
  if compose exec -T postgres pg_isready -U atlas -d atlas >/dev/null 2>&1; then break; fi
  sleep 1
done
compose exec -T postgres pg_isready -U atlas -d atlas >/dev/null || die "postgres not ready"
wait_http "http://127.0.0.1:$MAIL_API/api/v1/info" "mailpit" 60

# PayPal stub removed; use the real sandbox for provider calls.

umask 077
[[ -f $PRIVATE/jwt ]] || openssl rand -base64 48 | tr -d '\n' > "$PRIVATE/jwt"
[[ -f $PRIVATE/account-password ]] || openssl rand -base64 24 | tr -d '\n' > "$PRIVATE/account-password"
JWT_SECRET=$(cat "$PRIVATE/jwt")
ACCOUNT_PASSWORD=$(cat "$PRIVATE/account-password")
umask 022

APP_DIAG_ARGS=()
if [[ $DIAG == 1 ]]; then
  APP_DIAG_ARGS+=(--spring.mvc.log-resolved-exception=true
                  --logging.level.org.springframework.web.servlet.DispatcherServlet=DEBUG)
fi

start_app() {
  local port=$1 log=$2
  local extra=()
  local arg
  for arg in ${APP_DIAG_ARGS[@]+"${APP_DIAG_ARGS[@]}"}; do extra+=("$arg"); done
  if [[ $DIAG == 1 ]]; then
    mkdir -p "$LOG/access-$port"
    extra+=(--server.tomcat.accesslog.enabled=true
            --server.tomcat.accesslog.directory="$LOG/access-$port"
            --server.tomcat.accesslog.pattern='%t %r %s')
  fi
  env \
    ATLAS_SERVER_ADDRESS=127.0.0.1 ATLAS_SERVER_PORT="$port" \
    ATLAS_PUBLIC_BASE_URL="http://127.0.0.1:$port" \
    ATLAS_DB_URL="jdbc:postgresql://127.0.0.1:$DB_PORT/atlas" \
    ATLAS_DB_USER=atlas ATLAS_DB_PASSWORD=atlas-local-only \
    ATLAS_JWT_SIGNING_SECRET="$JWT_SECRET" ATLAS_JWT_ALLOW_EPHEMERAL_KEY=false \
    SPRING_MAIL_HOST=127.0.0.1 SPRING_MAIL_PORT="$MAIL_SMTP" \
    ATLAS_PAYMENT_PROVIDER=paypal \
    PAYPAL_BASE_URL="http://127.0.0.1:$STUB_PORT" \
    PAYPAL_CLIENT_ID=local-stub PAYPAL_CLIENT_SECRET=local-stub \
    ATLAS_PAYPAL_LOCAL_PROXY_ENABLED=true \
    ATLAS_PAYPAL_WEBHOOK_RETRY_ENABLED=false \
    ATLAS_PAYMENT_RECOVERY_WORKER_ENABLED=true \
    ATLAS_PAYMENT_RECOVERY_INITIAL_DELAY=PT5S \
    ATLAS_PAYMENT_RECOVERY_POLL_INTERVAL=PT1S \
    ATLAS_EXCHANGE_RATE_PROVIDER=bok-ecos \
    BOK_ECOS_API_KEY=local-stub \
    ATLAS_PAYMENT_BOK_ECOS_BASE_URL="http://127.0.0.1:$STUB_PORT" \
    ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS=200 \
    ATLAS_CHECKOUT_BUYER_LIMIT_RESERVED_UNITS=10000 \
    ATLAS_CHECKOUT_BUYER_LIMIT_SKU_HOLD_BUDGET=PT24H \
    ATLAS_CHECKOUT_BUYER_LIMIT_CANCELLED_HOLD_BUDGET=PT1M \
    "$JAVA_HOME/bin/java" -Xmx512m -jar "$JAR" \
    --management.endpoints.web.exposure.include=health,prometheus \
    ${extra[@]+"${extra[@]}"} \
    > "$log" 2>&1 &
  echo $!
}

echo "starting instance A :$APP_A" >&2
APP_PID_A=$(start_app "$APP_A" "$LOG/app-a-$ARM.log")
wait_http "http://127.0.0.1:$APP_A/actuator/health" "instance A" 180
echo "starting instance B :$APP_B" >&2
APP_PID_B=$(start_app "$APP_B" "$LOG/app-b-$ARM.log")
wait_http "http://127.0.0.1:$APP_B/actuator/health" "instance B" 180

RUN_ID="c2j-$(date +%s)-$ARM"
python3 "$HERE/driver.py" \
  --a "http://127.0.0.1:$APP_A" --b "http://127.0.0.1:$APP_B" \
  --stub "http://127.0.0.1:$STUB_PORT" --mail "http://127.0.0.1:$MAIL_API" \
  --n "$N" --settle-ms "$SETTLE_MS" \
  --password "$ACCOUNT_PASSWORD" --run-id "$RUN_ID" \
  --out "$HERE/results-$ARM.json" | tee "$LOG/driver-$ARM.txt"

ELAPSED=$(( $(date +%s) - START ))
LOAD_AFTER=$(sysctl -n vm.loadavg 2>/dev/null || uptime)
{
  echo
  echo "arm            $ARM"
  echo "jar            $JAR"
  echo "instance A     pid $APP_PID_A  :$APP_A"
  echo "instance B     pid $APP_PID_B  :$APP_B"
  echo "elapsed        ${ELAPSED}s (budget 360s)"
  echo "load before    $LOAD_BEFORE"
  echo "load after     $LOAD_AFTER"
  echo "results        $HERE/results-$ARM.json"
} | tee "$LOG/run-$ARM.txt"

if (( ELAPSED > 360 )); then
  echo "WARNING: arm exceeded the 6-minute measurement budget" >&2
fi
