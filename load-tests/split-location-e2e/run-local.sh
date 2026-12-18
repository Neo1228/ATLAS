#!/bin/bash
# 로컬 전용: location runtime 2개(별도 PostgreSQL) + 호스트 ATLAS + 실제 PayPal Sandbox로
# split allocation 결제, ADR-0158 location별 출고 전 취소(flow.mjs), ADR-0061 출고 이후 반품 재입고(flow-return.mjs)를
# 검증한다. stub, MockWebServer, fake provider 는 없다.
# 구매자 승인은 Sandbox 구매자 계정으로 headless Chromium 이 실제 PayPal 화면에서 수행한다.
# 필수: REAL_SANDBOX_OPT_IN=YES, git 제외 .env.local(Sandbox 자격 증명), Docker(infra 만), JDK 25, node.
# 선택: EVIDENCE=1(Prometheus/Grafana/image renderer 기동), KEEP_STACK=1(끝난 뒤 스택 유지, 직접 정리),
#       SKIP_BUILD=1(이미 빌드한 jar 사용), STOCK_A/STOCK_B/BUY_QTY/CANCEL_B_QTY(시나리오 수량),
#       FLOWS="flow.mjs flow-return.mjs"(같은 스택에서 순서대로 실행할 시나리오, 기본 flow.mjs).
#       CRASH_FLOW=1: crash-flow.mjs(EXP-186) 전용 구성. Toxiproxy 를 띄워 PayPal capture 호출과 location A 호출을 proxy 로 보내고,
#       응답을 붙잡은 채 앱 JVM 을 kill -9 한 뒤 재기동한다. 이 모드는 FLOWS 를 crash-flow.mjs 로 고정한다.
#       PARTITION_FLOW=1: flow-location-partition.mjs(EXP-235) 전용 구성. 앱의 location B 호출만 Toxiproxy(location-b)를 거치게 해서
#       hang(timeout toxic), refuse(proxy disable), latency 단절을 만든다. 기본 FLOWS 는 flow-location-partition.mjs 이고
#       FAULTS, PARTITION_SCENARIOS, HANG_S, LATENCY_MS, SLOW_MS 는 그 흐름이 읽는다. CRASH_FLOW 와 함께 쓰지 않는다.
source "$(dirname "${BASH_SOURCE[0]}")/../lib/atlas-local.sh"
set -euo pipefail
umask 077
root=$(cd "$(dirname "$0")/../.." && pwd)
harness="$root/load-tests/split-location-e2e"
real="$root/load-tests/paypal-real-fault"
mkdir -p "$ATLAS_LOCAL/tmp"
private=$(mktemp -d "$ATLAS_LOCAL/tmp/split-e2e.XXXXXXXX")
chmod 700 "$private"
project="atlas-split-e2e-$$-$RANDOM"
export ATLAS_EXP_TAG=${ATLAS_EXP_TAG:-split-location-e2e}
lock_tag="split-location-e2e-$$"
lock_held=0
app_pid=''
cleanup_done=0
compose=(docker compose --project-name "$project" -f "$harness/compose.yaml")
# EXTRA_COMPOSE: ':'로 구분한 overlay compose 파일을 뒤에 겹친다(예: Jaeger와 OTel agent를 붙이는 compose.trace.yaml).
if [[ -n ${EXTRA_COMPOSE:-} ]]; then
    IFS=: read -r -a extra_compose_files <<<"$EXTRA_COMPOSE"
    for extra_file in "${extra_compose_files[@]}"; do compose+=(-f "$extra_file"); done
fi
# compose 파일이 필수로 요구하는 토큰. cleanup 이 어느 단계에서든 compose 를 부를 수 있도록 맨 처음 만든다.
export INVENTORY_LOCATION_SERVICE_TOKEN
INVENTORY_LOCATION_SERVICE_TOKEN=$(openssl rand -hex 32)

fail() { printf '%s\n' "$1" >&2; exit 1; }

cleanup() {
    local original_status=$?
    trap - EXIT
    trap '' INT TERM
    (( cleanup_done )) && return "$original_status"
    cleanup_done=1
    if [[ ${KEEP_STACK:-} == 1 ]]; then
        printf 'KEEP_STACK=1: 스택 유지. project=%s app_pid=%s private=%s\n' "$project" "$app_pid" "$private" >&2
        printf '정리: kill %s; docker compose -p %s -f %s --profile evidence down -v --remove-orphans; measure-lock release %s\n' \
            "$app_pid" "$project" "$harness/compose.yaml" "$lock_tag" >&2
        return "$original_status"
    fi
    local cleanup_failed=0 remaining=''
    # crash-flow.mjs 가 kill -9 뒤에 다시 띄운 앱의 PID 를 이 파일에 적는다.
    if [[ -r $private/app.pid ]]; then
        restarted_pid=$(cat "$private/app.pid")
        [[ $restarted_pid =~ ^[0-9]+$ ]] && kill -KILL "$restarted_pid" 2>/dev/null || :
    fi
    if [[ -n $app_pid ]]; then
        kill -TERM "$app_pid" 2>/dev/null || :
        for _ in {1..20}; do kill -0 "$app_pid" 2>/dev/null || break; sleep 0.25; done
        kill -KILL "$app_pid" 2>/dev/null || :
        wait "$app_pid" 2>/dev/null || :
    fi
    "${compose[@]}" --profile evidence --profile crash --profile partition --profile obs down --volumes --remove-orphans >/dev/null 2>&1 || cleanup_failed=1
    remaining=$("${compose[@]}" --profile evidence --profile crash --profile partition --profile obs ps -aq 2>/dev/null) || cleanup_failed=1
    [[ -z $remaining ]] || cleanup_failed=1
    rm -rf "$private" || cleanup_failed=1
    if (( lock_held )); then bash "$root/.omp/scripts/measure-lock.sh" release "$lock_tag" >/dev/null 2>&1 || :; fi
    if (( cleanup_failed )); then
        printf '%s\n' '격리 테스트 자원 정리에 실패했다.' >&2
        (( original_status != 0 )) || original_status=1
    fi
    return "$original_status"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

[[ ${REAL_SANDBOX_OPT_IN:-} == YES ]] || fail '실제 Sandbox 사용 확인을 위해 REAL_SANDBOX_OPT_IN=YES 를 지정해야 한다.'
[[ -r "$root/.env.local" ]] || fail 'PayPal Sandbox 자격 증명이 든 git 제외 .env.local 이 필요하다.'
grep -q '^PAYPAL_BASE_URL=https://api-m.sandbox.paypal.com$' "$root/.env.local" || fail '.env.local 은 실제 Sandbox URL 이어야 한다.'
for command in docker java node openssl curl nc; do
    command -v "$command" >/dev/null || fail "필수 실행 파일이 없다: $command"
done
if [[ -z ${JAVA_HOME:-} && -d /opt/homebrew/opt/openjdk@25 ]]; then export JAVA_HOME=/opt/homebrew/opt/openjdk@25; fi
[[ -n ${JAVA_HOME:-} ]] && export PATH="$JAVA_HOME/bin:$PATH"
java_version=$(java -version 2>&1 | head -1)
[[ $java_version == *'"25'* ]] || fail 'JDK 25 가 필요하다(JAVA_HOME).'

# 호스트 포트. 다른 스택과 겹치지 않도록 모두 바꿀 수 있다.
export APP_PORT=${APP_PORT:-19981}
export APP_PG_PORT=${APP_PG_PORT:-19443}
export MAIL_SMTP_PORT=${MAIL_SMTP_PORT:-19126}
export MAIL_API_PORT=${MAIL_API_PORT:-19125}
export INVENTORY_LOCATION_PG_A_PORT=${INVENTORY_LOCATION_PG_A_PORT:-19451}
export INVENTORY_LOCATION_PG_B_PORT=${INVENTORY_LOCATION_PG_B_PORT:-19452}
export INVENTORY_LOCATION_A_PORT=${INVENTORY_LOCATION_A_PORT:-19461}
export INVENTORY_LOCATION_B_PORT=${INVENTORY_LOCATION_B_PORT:-19462}
export PROM_PORT=${PROM_PORT:-19990}
export GRAFANA_PORT=${GRAFANA_PORT:-13013}
for port in "$APP_PORT" "$APP_PG_PORT" "$MAIL_SMTP_PORT" "$MAIL_API_PORT" "$INVENTORY_LOCATION_PG_A_PORT" \
        "$INVENTORY_LOCATION_PG_B_PORT" "$INVENTORY_LOCATION_A_PORT" "$INVENTORY_LOCATION_B_PORT"; do
    if nc -z 127.0.0.1 "$port" 2>/dev/null; then fail "포트 $port 를 다른 프로세스가 사용 중이다."; fi
done

# 임시 비밀은 권한 600/700 파일과 이 프로세스의 환경에만 두고 종료 시 제거한다.
openssl rand -base64 48 | tr -d '\n' > "$private/jwt"
printf 'Local-%s\n' "$(openssl rand -hex 16)" > "$private/acctpw"
reservation_api_token=$(openssl rand -hex 32)
export DB_PASSWORD=${DB_PASSWORD:-atlas-real-local}
location_a=00000000-0000-0000-0000-000000000001
location_b=00000000-0000-0000-0000-000000000002

if [[ ! -d $real/node_modules/playwright ]]; then (cd "$real" && npm ci --no-audit --no-fund); fi
if ! (cd "$real" && node --input-type=module -e \
        'import { chromium } from "playwright"; import { existsSync } from "node:fs"; process.exit(existsSync(chromium.executablePath()) ? 0 : 1)'); then
    (cd "$real" && npx playwright install chromium)
fi

# 호스트 전체 잠금은 빌드(Gradle)보다 먼저 잡는다. 다른 측정이 도는 동안 빌드가 CPU 를 쓰면 그쪽 결과를 오염시킨다.
bash "$root/.omp/scripts/measure-lock.sh" acquire "$lock_tag" 30 >&2
lock_held=1
bash "$root/.omp/scripts/measure-lock.sh" status >&2 || :

if [[ ${SKIP_BUILD:-} != 1 ]]; then
    if ! (cd "$root" && ./gradlew --no-daemon :Atlas-application:bootJar :Atlas-inventory-location:bootJar) > "$private/build.log" 2>&1; then
        tail -40 "$private/build.log" >&2
        fail 'bootJar 빌드가 실패했다.'
    fi
fi
[[ -f $root/Atlas-application/build/libs/Atlas-application.jar && -f $root/Atlas-inventory-location/build/libs/Atlas-inventory-location.jar ]] \
    || fail 'bootJar 산출물이 없다(SKIP_BUILD 를 쓰려면 먼저 빌드한다).'


profile_args=()
if [[ ${EVIDENCE:-} == 1 ]]; then profile_args=(--profile evidence); fi
crash_flow=${CRASH_FLOW:-0}
if [[ $crash_flow == 1 ]]; then profile_args+=(--profile crash); fi
partition_flow=${PARTITION_FLOW:-0}
if [[ $partition_flow == 1 ]]; then
    [[ $crash_flow != 1 ]] || fail 'CRASH_FLOW 와 PARTITION_FLOW 는 함께 쓸 수 없다.'
    profile_args+=(--profile partition)
fi
# OBS_EXTRA=1(crash-flow 보조 관측): Loki(앱 로그 뷰)와 Jaeger(복구 worker trace). EVIDENCE=1 과 함께 쓴다.
obs_extra=${OBS_EXTRA:-0}
if [[ $obs_extra == 1 ]]; then profile_args+=(--profile obs); fi
"${compose[@]}" ${profile_args[@]+"${profile_args[@]}"} up -d --wait
app_pg=$("${compose[@]}" ps -q app-postgres)
pg_a=$("${compose[@]}" ps -q inventory-postgres-a)
pg_b=$("${compose[@]}" ps -q inventory-postgres-b)
[[ -n $app_pg && -n $pg_a && -n $pg_b ]] || fail '격리 PostgreSQL 컨테이너를 찾지 못했다.'

# location runtime 은 compose healthcheck 가 없어 `up --wait` 가 끝나도 아직 부팅 중일 수 있다(호스트 load 가 높으면 30초 이상).
# 토큰 없는 요청에 401 이 돌아오면 HTTP 서버가 뜬 것이다.
for port in "$INVENTORY_LOCATION_A_PORT" "$INVENTORY_LOCATION_B_PORT"; do
    for _ in $(seq 1 240); do
        code=$(curl --noproxy '*' -s -o /dev/null -w '%{http_code}' --max-time 2 "http://127.0.0.1:$port/internal/v1/fulfillment-locations/$location_a/stock/x/y" || true)
        [[ $code == 401 ]] && break
        sleep 1
    done
    [[ $code == 401 ]] || fail "location runtime 포트 $port 가 240초 안에 준비되지 않았다."
done

export PRIVATE_DIR="$private" BASE_URL="http://127.0.0.1:$APP_PORT" MAIL_API_URL="http://127.0.0.1:$MAIL_API_PORT"
export DB_PORT="$APP_PG_PORT" DIRECT_PAYPAL=YES
location_a_url="http://127.0.0.1:$INVENTORY_LOCATION_A_PORT"
location_b_url="http://127.0.0.1:$INVENTORY_LOCATION_B_PORT"
extra_args="--atlas.order-inventory-reservation.enabled=true --atlas.order-inventory-reservation.split-allocation-enabled=true"
if [[ $crash_flow == 1 ]]; then
    # PayPal 은 JVM hosts 파일로 loopback Toxiproxy 에 고정한다(TLS SNI·인증서 검증은 실제 Sandbox 호스트명 그대로).
    # capture 만 따로 붙잡으려고 capture 전용 base URL 을 쓴다. location A 호출도 Toxiproxy 를 거친다.
    export TOXI_API_PORT=${TOXI_API_PORT:-19480} TOXI_PAYPAL_PORT=${TOXI_PAYPAL_PORT:-19481}
    export CAPTURE_RELAY_PORT=${CAPTURE_RELAY_PORT:-19484} TOXI_LOCATION_A_PORT=${TOXI_LOCATION_A_PORT:-19483}
    printf '127.0.0.1 api-m.sandbox.paypal.com\n' > "$private/hosts"
    export DIRECT_PAYPAL=NO TOXI_PROXY_PORT="$TOXI_PAYPAL_PORT"
    # capture는 TLS passthrough relay(crash-flow.mjs)를 거친다. handshake는 통과시키고 응답만 붙잡으려면 proxy toxic으로는 안 된다.
    export ATLAS_PAYPAL_CAPTURE_BASE_URL="https://api-m.sandbox.paypal.com:$CAPTURE_RELAY_PORT"
    export TOXI_API_URL="http://127.0.0.1:$TOXI_API_PORT"
    location_a_url="http://127.0.0.1:$TOXI_LOCATION_A_PORT"
    # 응답을 붙잡는 동안 앱이 읽기 timeout 으로 먼저 포기하지 않게 location 읽기 제한을 늘린다.
    # PayPal 읽기 제한도 늘린다(provider claim TTL = 3×(connect+read)+5초이므로 재기동 뒤 복구는 그 TTL 이 지나야 같은 호출을 다시 한다).
    extra_args="$extra_args --atlas.order-inventory-reservation.read-timeout=PT30S --atlas.order-inventory-reservation.recovery.lease-duration=PT90S --atlas.payment.paypal.read-timeout=PT20S"
    FLOWS=crash-flow.mjs
fi
if [[ $partition_flow == 1 ]]; then
    # 앱의 location B 호출만 Toxiproxy 를 거친다(PayPal 은 실제 Sandbox 로 직접, 하네스의 재고 조회는 B 에 직접).
    # 읽기 제한 등 timeout 은 앱 기본값 그대로 둔다(그 값이 단절을 끊는 시간이다).
    export TOXI_API_PORT=${TOXI_API_PORT:-19480} TOXI_LOCATION_B_PORT=${TOXI_LOCATION_B_PORT:-19485}
    export TOXI_API_URL="http://127.0.0.1:$TOXI_API_PORT"
    location_b_url="http://127.0.0.1:$TOXI_LOCATION_B_PORT"
    FLOWS=${FLOWS:-flow-location-partition.mjs}
fi
export APP_EXTRA_ENV="ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN=$reservation_api_token INVENTORY_LOCATION_SERVICE_TOKEN=$INVENTORY_LOCATION_SERVICE_TOKEN ATLAS_ORDER_INVENTORY_RESERVATION_LOCATION_ENDPOINTS=$location_a=$location_a_url;$location_b=$location_b_url"
export APP_EXTRA_ARGS="$extra_args"
export JAEGER_PORT=${JAEGER_PORT:-19686} JAEGER_OTLP_PORT=${JAEGER_OTLP_PORT:-19318} LOKI_PORT=${LOKI_PORT:-19100}
if [[ $obs_extra == 1 ]]; then
    otel_jar=${ATLAS_OTEL_AGENT:-$ATLAS_LOCAL/cache/evidence/agents/opentelemetry-javaagent-2.34.0.jar}
    [[ -f $otel_jar ]] || fail "OpenTelemetry agent 가 없다: $otel_jar (load-tests/evidence/stack.sh 가 내려받는다)"
    # 트레이스만 보낸다. 지표는 Micrometer/Prometheus 그대로. kill -9 로 죽는 앱이라 span 을 0.5초마다 내보낸다.
    export APP_EXTRA_JAVA_OPTS="-javaagent:$otel_jar -Dotel.service.name=Atlas-application -Dotel.exporter.otlp.endpoint=http://127.0.0.1:$JAEGER_OTLP_PORT -Dotel.exporter.otlp.protocol=http/protobuf -Dotel.metrics.exporter=none -Dotel.logs.exporter=none -Dotel.bsp.schedule.delay=500 -Dotel.instrumentation.methods.include=com.atlas.application.service.LocationRestockScheduler[poll];com.atlas.application.service.PaymentRecoveryScheduler[poll]"
    export LOKI_URL="http://127.0.0.1:$LOKI_PORT" JAEGER_URL="http://127.0.0.1:$JAEGER_PORT"
fi
export ATLAS_PAYMENT_RECOVERY_WORKER_ENABLED=true
if [[ $crash_flow == 1 || $partition_flow == 1 ]]; then
    for _ in $(seq 1 30); do curl --noproxy '*' -fsS "$TOXI_API_URL/version" >/dev/null 2>&1 && break; sleep 1; done
    curl --noproxy '*' -fsS "$TOXI_API_URL/version" >/dev/null || fail 'Toxiproxy API 가 시작되지 않았다.'
    create_proxy() {
        curl --noproxy '*' -fsS -X POST "$TOXI_API_URL/proxies" -H 'Content-Type: application/json' \
            -d "{\"name\":\"$1\",\"listen\":\"0.0.0.0:$2\",\"upstream\":\"$3\",\"enabled\":true}" >/dev/null
    }
    if [[ $partition_flow == 1 ]]; then create_proxy location-b 18485 inventory-location-b:8090; fi
    if [[ $crash_flow == 1 ]]; then
        # Colima VM 의 DNS 조회는 4초 걸린다(2026-12-10 측정 time_namelookup=4.00s). Toxiproxy 가 upstream 호스트명을 풀면 앱의
        # PayPal connect timeout(2초)을 넘겨 결제 제출이 UNKNOWN 으로 끝난다. 호스트에서 한 번 풀어 IP 로 지정한다
        # (TLS SNI·인증서 검증은 앱이 호스트명으로 하므로 영향 없음).
        paypal_ip=$(python3 -c 'import socket; print(socket.gethostbyname("api-m.sandbox.paypal.com"))')
        [[ $paypal_ip =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]] || fail 'api-m.sandbox.paypal.com 의 IP 를 풀지 못했다.'
        create_proxy paypal-sandbox 18481 "$paypal_ip:443"
        create_proxy location-a 18483 inventory-location-a:8090
    fi
fi
bash "$real/start-app.sh" > "$private/application.log" 2>&1 &
app_pid=$!
# start-app.sh 는 exec 로 JVM 이 되므로 이 PID 가 곧 JVM 이다. crash-flow.mjs 가 kill -9 대상으로 쓴다.
export APP_PID=$app_pid
for _ in $(seq 1 150); do
    if curl --noproxy '*' -fsS "$BASE_URL/actuator/health" >/dev/null 2>&1; then break; fi
    if ! kill -0 "$app_pid" 2>/dev/null; then
        tail -40 "$private/application.log" >&2
        fail 'ATLAS 시작 실패. 비공개 임시 로그는 프로세스 종료 시 제거한다.'
    fi
    sleep 1
done
curl --noproxy '*' -fsS "$BASE_URL/actuator/health" >/dev/null || fail 'ATLAS 가 150초 안에 healthy 상태가 되지 않았다.'

export PG_CONTAINER="$app_pg" LOCATION_PG_A_CONTAINER="$pg_a" LOCATION_PG_B_CONTAINER="$pg_b"
export LOCATION_A_ID="$location_a" LOCATION_B_ID="$location_b"
export LOCATION_A_URL="http://127.0.0.1:$INVENTORY_LOCATION_A_PORT" LOCATION_B_URL="http://127.0.0.1:$INVENTORY_LOCATION_B_PORT"
export RESULTS_DIR=${RESULTS_DIR:-$ATLAS_LOCAL/out/split-e2e/$(date +%Y%m%d-%H%M%S)}
mkdir -p "$RESULTS_DIR"
export REAL_SANDBOX_OPT_IN=YES
if [[ ${EVIDENCE:-} == 1 ]]; then
    export EVIDENCE GRAFANA_URL="http://127.0.0.1:$GRAFANA_PORT" GRAFANA_PASSWORD=${GRAFANA_PASSWORD:-local-only-change-me}
    for _ in $(seq 1 90); do
        if curl --noproxy '*' -fsS "$GRAFANA_URL/api/health" >/dev/null 2>&1; then break; fi
        sleep 1
    done
    curl --noproxy '*' -fsS "$GRAFANA_URL/api/health" >/dev/null || fail 'Grafana 가 90초 안에 준비되지 않았다.'
fi
# FLOWS: 같은 스택에서 순서대로 실행할 시나리오(기본 flow.mjs=출고 전 취소 EXP-177, flow-return.mjs=출고 이후 반품).
# 시나리오마다 RESULTS_DIR 아래 하위 디렉터리에 summary.json 과 증거 PNG 를 남긴다. 하나라도 실패하면 이후 시나리오도
# 끝까지 돌리고 마지막에 실패로 끝난다.
flows_status=0
for flow in ${FLOWS:-flow.mjs}; do
    [[ -f $harness/$flow ]] || fail "시나리오 파일이 없다: $flow"
    flow_results="$RESULTS_DIR/${flow%.mjs}"
    mkdir -p "$flow_results"
    printf '시나리오 실행: %s\n' "$flow" >&2
    RESULTS_DIR="$flow_results" node "$harness/$flow" || flows_status=1
    printf '실험 결과(비밀 없음): %s\n' "$flow_results" >&2
    # EVIDENCE=1: 패널 캡처는 시나리오가 단계별로 이미 만들었다(표 패널은 그 시점 DB 값, 시계열은 시나리오 구간).
    if [[ ${EVIDENCE:-} == 1 && -d $flow_results/evidence ]]; then
        (cd "$flow_results/evidence" && shasum -a 256 ./*.png) >&2
    fi
done
exit "$flows_status"
