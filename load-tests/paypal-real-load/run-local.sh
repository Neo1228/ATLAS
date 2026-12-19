#!/bin/bash
# 로컬 전용: 호스트 ATLAS + 앱 PostgreSQL + Mailpit + 실제 PayPal Sandbox 로 order 생성, 구매자 승인, capture, 환불을
# 여러 건 돌리고(load-flow.mjs) process manager 3종과 환불 outbox 의 수렴을 DB 와 PayPal 직접 조회로 확인한다.
# stub, MockWebServer, fake provider 는 없다. 구매자 승인은 Sandbox 구매자 계정으로 headless Chromium 이 수행한다.
# 필수: REAL_SANDBOX_OPT_IN=YES, git 제외 .env.local(Sandbox 자격 증명과 구매자 계정), Docker, JDK 25, node.
# 선택:
#   PHASES="load,dbpause,crash"   실행할 단계(load-flow.mjs 머리말 참고, 기본 load)
#   N_ORDERS, CONCURRENCY, REFUND_EVERY, DB_PAUSE_SECONDS   단계 매개변수(load-flow.mjs 가 읽는다)
#   EVIDENCE=1   Prometheus, postgres-exporter, Grafana, image renderer 를 같은 project 에 띄우고 패널 PNG 를 $RESULTS_DIR/evidence 에 쓴다
#   JFR=1        앱 JVM 에 JFR(profile 설정)을 켜고 끝에 jcmd 로 $RESULTS_DIR/app.jfr 로 덤프한다(kill -9 단계와 함께 쓰지 않는다)
#   SKIP_BUILD=1 이미 빌드한 jar 사용, ATLAS_APP_JAR=<jar>  다른 release jar 로 실행(rollback 실험)
#   KAFKA=1      broker(compose profile kafka)를 띄우고 환불 command outbox, 환불 결과 event outbox, 비동기 결과 반영 flag 를 켠다(EXP-234).
#                환불 topic 4개(DLQ 포함)를 만들고 broker 컨테이너 이름을 KAFKA_CONTAINER 로 load-flow.mjs 에 넘긴다. PHASES 에 kafka 를 쓴다.
#   KAFKA_BROKERS=3  KAFKA=1 과 함께 KRaft broker 3개(compose profile kafka3, 복제 계수 3, min.insync.replicas 2)를 쓴다(EXP-237).
#                호스트 포트는 KAFKA_PORT, KAFKA_PORT+1, KAFKA_PORT+2 이다. 장애 wave 에서 KAFKA_STOP_COUNT(기본 1)개 컨테이너를 stop/start 하고,
#                KAFKA_STOP_CONTROLLER=1 이면 실행 전 조회한 활성 controller broker 를 정지 집합에 먼저 넣는다. KAFKA_KILL=1 이면 stop 대신 kill -9 로 정지한다. KAFKA_NETWORK_ISOLATE=1 이면 stop 대신 docker network disconnect 로 격리하고 지정 시간 뒤 reconnect 한다. 남는 컨테이너를 KAFKA_ADMIN_CONTAINER 로 넘긴다(EXP-240).
#   KAFKA_DEFAULT_FLAGS=1  KAFKA=1 과 함께 broker 와 topic 만 준비하고 outbox, async, scanner 환경 변수를 앱에 넣지 않는다(기본값 경로 검증, EXP-240).
#                앱 기본 bootstrap(localhost:9092)과 맞도록 KAFKA_PORT=9092 와 KAFKA_BROKERS=1 이 필요하다.
#   PHASES 에 dbpartition 이 있으면 toxiproxy(profile dbpartition)를 띄우고 앱 DB 주소를 proxy 호스트 포트(TOXI_DB_PORT)로 보낸다(EXP-237).
#   APP_EXTRA_ENV_ADD="NAME=value ..."  비밀이 아닌 환경 변수를 앱에 더한다(예: 이전 release jar 의 payment-process flag 를 false 로)
#   INITIAL_STOCK  SKU 초기 재고(기본 2000, saturation 단계는 20000)
#   FLAG_OFF=1   load-flow.mjs 에 전달: payment-process flag 를 끈 이전 release 경로라 checkout, refund process 행이 없는 것을 정상으로 본다
#   REDEPLOY_KILL_AT_MS=1500  redeploy 단계에서 이전 jar 를 띄운 뒤 그 ms 뒤에 기동 중 JVM 을 kill -9 하고 다시 띄운다
#   REDEPLOY_UNDO_SQL=<path>  redeploy 단계에서 이전 jar 기동 전에 DB에 실행할 rollback SQL
#   ORDERPAY_EXPIRE_NATURAL=1  orderpay 만료를 시각 이동 없이 PT10M checkout-window 만료로 관찰한다
#   RESULTS_DIR  결과 위치(기본 $ATLAS_LOCAL/out/exp233/<시각>)
# 호스트 전체 잠금(measure-lock.sh)은 빌드보다 먼저 잡고 정리할 때 푼다. MEASURE_LOCK_HELD=1 이면 호출자가 잡은 잠금을 그대로 쓴다.
source "$(dirname "${BASH_SOURCE[0]}")/../lib/atlas-local.sh"
set -euo pipefail
umask 077
root=$(cd "$(dirname "$0")/../.." && pwd)
harness="$root/load-tests/paypal-real-load"
real="$root/load-tests/paypal-real-fault"
mkdir -p "$ATLAS_LOCAL/tmp"
private=$(mktemp -d "$ATLAS_LOCAL/tmp/real-load.XXXXXXXX")
chmod 700 "$private"
project="atlas-real-load-$$-$RANDOM"
export ATLAS_EXP_TAG=${ATLAS_EXP_TAG:-paypal-real-load}
lock_tag="paypal-real-load-$$"
lock_held=0
app_pid=''
cleanup_done=0
export DB_PASSWORD=${DB_PASSWORD:-atlas-real-local}
export KAFKA_PORT=${KAFKA_PORT:-19892}
export KAFKA_PORT2=${KAFKA_PORT2:-$((KAFKA_PORT + 1))}
export KAFKA_PORT3=${KAFKA_PORT3:-$((KAFKA_PORT + 2))}
export KAFKA_BROKERS=${KAFKA_BROKERS:-1}
export KAFKA_STOP_COUNT=${KAFKA_STOP_COUNT:-1}
export TOXI_API_PORT=${TOXI_API_PORT:-19880}
export TOXI_DB_PORT=${TOXI_DB_PORT:-19844}
export TOXI_API_URL="http://127.0.0.1:$TOXI_API_PORT"
export TOXI_DB_PROXY=app-postgres
export PROMETHEUS_CONFIG="$private/prometheus.yml"
compose=(docker compose --project-name "$project" -f "$harness/compose.yaml")

fail() { printf '%s\n' "$1" >&2; exit 1; }

cleanup() {
    local original_status=$?
    trap - EXIT
    trap '' INT TERM
    (( cleanup_done )) && return "$original_status"
    cleanup_done=1
    local cleanup_failed=0 remaining=''
    # load-flow.mjs 가 kill -9 뒤에 다시 띄운 앱의 PID 를 이 파일에 적는다.
    if [[ -r $private/app.pid ]]; then
        restarted_pid=$(cat "$private/app.pid")
        if [[ $restarted_pid =~ ^[0-9]+$ ]]; then kill -TERM "$restarted_pid" 2>/dev/null || :; fi
    fi
    if [[ -n $app_pid ]]; then
        kill -TERM "$app_pid" 2>/dev/null || :
        for _ in {1..40}; do kill -0 "$app_pid" 2>/dev/null || break; sleep 0.25; done
        kill -KILL "$app_pid" 2>/dev/null || :
        wait "$app_pid" 2>/dev/null || :
    fi
    docker unpause "$("${compose[@]}" ps -q app-postgres 2>/dev/null)" >/dev/null 2>&1 || :
    "${compose[@]}" --profile evidence --profile kafka --profile kafka3 --profile dbpartition down --volumes --remove-orphans >/dev/null 2>&1 || cleanup_failed=1
    remaining=$("${compose[@]}" --profile evidence --profile kafka --profile kafka3 --profile dbpartition ps -aq 2>/dev/null) || cleanup_failed=1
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
[[ $(java -version 2>&1 | head -1) == *'"25'* ]] || fail 'JDK 25 가 필요하다(JAVA_HOME).'

export APP_PORT=${APP_PORT:-19881}
export APP_PG_PORT=${APP_PG_PORT:-19843}
export MAIL_SMTP_PORT=${MAIL_SMTP_PORT:-19826}
export MAIL_API_PORT=${MAIL_API_PORT:-19825}
export PROM_PORT=${PROM_PORT:-19890}
export GRAFANA_PORT=${GRAFANA_PORT:-13113}
ports_to_check=("$APP_PORT" "$APP_PG_PORT" "$MAIL_SMTP_PORT" "$MAIL_API_PORT")
if [[ ${PHASES:-load} == *dbpartition* ]]; then ports_to_check+=("$TOXI_API_PORT" "$TOXI_DB_PORT"); fi
if [[ ${KAFKA:-} == 1 ]]; then
    ports_to_check+=("$KAFKA_PORT")
    if [[ $KAFKA_BROKERS == 3 ]]; then ports_to_check+=("$KAFKA_PORT2" "$KAFKA_PORT3"); fi
fi
for port in "${ports_to_check[@]}"; do
    if nc -z 127.0.0.1 "$port" 2>/dev/null; then fail "포트 $port 를 다른 프로세스가 사용 중이다."; fi
done

# 임시 비밀은 권한 600/700 파일에만 두고 종료 시 제거한다.
openssl rand -base64 48 | tr -d '\n' > "$private/jwt"
printf 'Local-%s\n' "$(openssl rand -hex 16)" > "$private/acctpw"

if [[ ! -d $real/node_modules/playwright ]]; then (cd "$real" && npm ci --no-audit --no-fund); fi
if ! (cd "$real" && node --input-type=module -e \
        'import { chromium } from "playwright"; import { existsSync } from "node:fs"; process.exit(existsSync(chromium.executablePath()) ? 0 : 1)'); then
    (cd "$real" && npx playwright install chromium)
fi

if [[ ${MEASURE_LOCK_HELD:-} == 1 ]]; then
    printf '호스트 잠금은 호출자가 이미 잡고 있다(MEASURE_LOCK_HELD=1).\n' >&2
else
    bash "$root/.omp/scripts/measure-lock.sh" acquire "$lock_tag" 45 >&2
    lock_held=1
fi
bash "$root/.omp/scripts/measure-lock.sh" status >&2 || :

# 잠금은 측정끼리의 순서만 지킨다. 다른 프로젝트의 CPU 부하는 막지 못하므로 시작 전에 load1 이 내려가기를 기다린다(EXP-231 과 같은 기준 8).
load1() { sysctl -n vm.loadavg | tr -d '{}' | awk '{print $1}'; }
wait_deadline=$(( $(date +%s) + ${LOAD_WAIT_SECONDS:-1500} ))
while awk -v l="$(load1)" -v max="${LOAD1_START_MAX:-8}" 'BEGIN { exit !(l >= max) }'; do
    if (( $(date +%s) > wait_deadline )); then printf '시작 시점 load1 이 %s 미만으로 내려오지 않았다(현재 %s). 그대로 시작한다.\n' "${LOAD1_START_MAX:-8}" "$(load1)" >&2; break; fi
    printf 'load1=%s 이 높아 대기\n' "$(load1)" >&2
    sleep 15
done
printf '측정 시작 load1=%s\n' "$(load1)" >&2
if [[ -z ${ATLAS_APP_JAR:-} && ${SKIP_BUILD:-} != 1 ]]; then
    if ! (cd "$root" && ./gradlew --no-daemon :Atlas-application:bootJar) > "$private/build.log" 2>&1; then
        tail -40 "$private/build.log" >&2
        fail 'bootJar 빌드가 실패했다.'
    fi
fi
jar=${ATLAS_APP_JAR:-$root/Atlas-application/build/libs/Atlas-application.jar}
[[ -f $jar ]] || fail "jar 가 없다: $jar"
export ATLAS_APP_JAR="$jar"

# Prometheus 는 호스트의 앱을 2초 간격으로 수집한다(설정 파일은 환경 변수를 치환하지 못하므로 포트를 넣어 만든다).
cat > "$PROMETHEUS_CONFIG" <<E
global:
  scrape_interval: 2s
scrape_configs:
  - job_name: Atlas-application
    metrics_path: /actuator/prometheus
    static_configs:
      - targets: ["host.docker.internal:$APP_PORT"]
  - job_name: app-db-queues
    scrape_interval: 2s
    static_configs:
      - targets: ["app-postgres-exporter:9187"]
E
chmod 644 "$PROMETHEUS_CONFIG"

profile_args=()
if [[ ${EVIDENCE:-} == 1 ]]; then profile_args+=(--profile evidence); fi
if [[ ${KAFKA:-} == 1 ]]; then
    [[ ${KAFKA_KILL:-0} == 1 && $KAFKA_BROKERS != 3 ]] && fail 'KAFKA_KILL=1 은 KAFKA_BROKERS=3 이 필요하다.'
    [[ ${KAFKA_NETWORK_ISOLATE:-0} == 1 && $KAFKA_BROKERS != 3 ]] && fail 'KAFKA_NETWORK_ISOLATE=1 은 KAFKA_BROKERS=3 이 필요하다.'
    [[ ${KAFKA_NETWORK_ISOLATE:-0} == 1 && ${KAFKA_KILL:-0} == 1 ]] && fail 'KAFKA_NETWORK_ISOLATE=1 과 KAFKA_KILL=1 은 함께 쓸 수 없다.'
    if [[ $KAFKA_BROKERS == 3 ]]; then profile_args+=(--profile kafka3); else profile_args+=(--profile kafka); fi
fi
if [[ ${PHASES:-load} == *dbpartition* ]]; then profile_args+=(--profile dbpartition); fi
"${compose[@]}" ${profile_args[@]+"${profile_args[@]}"} up -d --wait
app_pg=$("${compose[@]}" ps -q app-postgres)
[[ -n $app_pg ]] || fail '격리 PostgreSQL 컨테이너를 찾지 못했다.'
if [[ ${PHASES:-load} == *dbpartition* ]]; then
    # Toxiproxy API 가 준비되면 앱 DB proxy 를 만든다. 앱은 proxy 주소로만 DB 에 붙고, psql 검증은 컨테이너에 직접 붙는다.
    toxi_ready=0
    for _ in $(seq 1 30); do
        if curl --noproxy '*' -fsS "$TOXI_API_URL/version" >/dev/null 2>&1; then toxi_ready=1; break; fi
        sleep 1
    done
    (( toxi_ready )) || fail 'Toxiproxy API 가 30초 안에 준비되지 않았다.'
    curl --noproxy '*' -sS -X DELETE "$TOXI_API_URL/proxies/$TOXI_DB_PROXY" >/dev/null 2>&1 || :
    curl --noproxy '*' -fsS -X POST "$TOXI_API_URL/proxies" -H 'Content-Type: application/json' \
        -d "{\"name\":\"$TOXI_DB_PROXY\",\"listen\":\"0.0.0.0:18443\",\"upstream\":\"app-postgres:5432\",\"enabled\":true}" >/dev/null \
        || fail 'Toxiproxy DB proxy 를 만들지 못했다.'
fi
kafka_env=''
if [[ ${KAFKA:-} == 1 ]]; then
    [[ ${KAFKA_KILL:-0} == 1 && $KAFKA_BROKERS != 3 ]] && fail 'KAFKA_KILL=1 은 KAFKA_BROKERS=3 이 필요하다.'
    [[ ${KAFKA_NETWORK_ISOLATE:-0} == 1 && $KAFKA_BROKERS != 3 ]] && fail 'KAFKA_NETWORK_ISOLATE=1 은 KAFKA_BROKERS=3 이 필요하다.'
    [[ ${KAFKA_NETWORK_ISOLATE:-0} == 1 && ${KAFKA_KILL:-0} == 1 ]] && fail 'KAFKA_NETWORK_ISOLATE=1 과 KAFKA_KILL=1 은 함께 쓸 수 없다.'
    if [[ $KAFKA_BROKERS == 3 ]]; then
        kafka_container=$("${compose[@]}" --profile kafka3 ps -q kafka1)
        kafka2_id=$("${compose[@]}" --profile kafka3 ps -q kafka2)
        kafka3_id=$("${compose[@]}" --profile kafka3 ps -q kafka3)
        [[ -n $kafka_container && -n $kafka2_id && -n $kafka3_id ]] || fail 'Kafka 컨테이너를 찾지 못했다.'
        [[ $KAFKA_STOP_COUNT =~ ^[1-2]$ ]] || fail 'KAFKA_STOP_COUNT 는 1 또는 2 여야 한다.'
        # 활성 KRaft controller 를 조회해 KAFKA_STOP_CONTROLLER=1 이면 그 broker 를 정지 집합에 넣는다.
        active_controller_node=$(docker exec "$kafka_container" /opt/kafka/bin/kafka-metadata-quorum.sh --bootstrap-server localhost:9092 describe --status 2>/dev/null \
            | awk '/^LeaderId:/ {print $2; exit}') || active_controller_node=''
        [[ $active_controller_node =~ ^[1-3]$ ]] || fail "활성 Kafka controller 를 조회하지 못했다: $active_controller_node"
        export KAFKA_ACTIVE_CONTROLLER_NODE="$active_controller_node"
        case $active_controller_node in
            1) controller_id=$kafka_container ;;
            2) controller_id=$kafka2_id ;;
            3) controller_id=$kafka3_id ;;
        esac
        stop_ids=()
        if [[ ${KAFKA_STOP_CONTROLLER:-} == 1 ]]; then stop_ids+=("$controller_id"); fi
        if (( ${#stop_ids[@]} < KAFKA_STOP_COUNT )); then stop_ids+=("$kafka2_id"); fi
        if (( ${#stop_ids[@]} < KAFKA_STOP_COUNT )); then stop_ids+=("$kafka3_id"); fi
        kafka_stop_containers=$(IFS=,; echo "${stop_ids[*]}")
        export KAFKA_STOP_CONTAINERS="$kafka_stop_containers"
        admin_id=''
        for id in "$kafka_container" "$kafka2_id" "$kafka3_id"; do
            if [[ ",$kafka_stop_containers," != *",$id,"* ]]; then admin_id=$id; break; fi
        done
        [[ -n $admin_id ]] || fail 'Kafka admin 용 생존 컨테이너를 찾지 못했다.'
        export KAFKA_ADMIN_CONTAINER="$admin_id"
        replay_factor=3
        topic_isr=2
    else
        kafka_container=$("${compose[@]}" --profile kafka ps -q kafka)
        export KAFKA_ADMIN_CONTAINER="$kafka_container"
        replay_factor=1
        topic_isr=1
    fi
    [[ -n $kafka_container ]] || fail 'Kafka 컨테이너를 찾지 못했다.'
    # topic 은 partition 3. 단일 broker 는 replication 1, 3 broker 는 replication 3 과 min.insync.replicas 2.
    # DLQ 는 consumer 오류 처리가 "<topic>.dlq" 로 보낸다(NotificationEventConfiguration).
    for topic in atlas.refund.events atlas.refund.events.dlq atlas.payment.events atlas.payment.events.dlq; do
        docker exec "$kafka_container" /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 \
            --create --if-not-exists --topic "$topic" --partitions 3 --replication-factor "$replay_factor" \
            --config "min.insync.replicas=$topic_isr" >/dev/null
    done
    export KAFKA_CONTAINER="$kafka_container"
    if [[ $KAFKA_BROKERS == 3 ]]; then
        bootstrap="127.0.0.1:$KAFKA_PORT,127.0.0.1:$KAFKA_PORT2,127.0.0.1:$KAFKA_PORT3"
    else
        bootstrap="127.0.0.1:$KAFKA_PORT"
    fi
    if [[ ${KAFKA_DEFAULT_FLAGS:-} == 1 ]]; then
        # 앱 기본값 경로 검증: flag 와 bootstrap 을 하나도 넣지 않는다. 기본 bootstrap 은 localhost:9092 다.
        [[ $KAFKA_BROKERS == 1 && $KAFKA_PORT == 9092 ]] || fail 'KAFKA_DEFAULT_FLAGS=1 은 KAFKA_BROKERS=1 과 KAFKA_PORT=9092 가 필요하다.'
        kafka_env=''
    else
        # 환불 command outbox(order 쪽 기록, relay, consumer)와 환불 결과 event outbox(payment 쪽 기록, relay, consumer), 결과의 비동기 반영.
        kafka_env="ATLAS_REFUND_OUTBOX_ENABLED=true ATLAS_REFUND_OUTBOX_RELAY_ENABLED=true ATLAS_REFUND_OUTBOX_CONSUMER_ENABLED=true ATLAS_REFUND_OUTBOX_BOOTSTRAP_SERVERS=$bootstrap"
        kafka_env="$kafka_env ATLAS_PAYMENT_OUTBOX_ENABLED=true ATLAS_PAYMENT_OUTBOX_RELAY_ENABLED=true ATLAS_PAYMENT_OUTBOX_CONSUMER_ENABLED=true ATLAS_PAYMENT_OUTBOX_BOOTSTRAP_SERVERS=$bootstrap"
        kafka_env="$kafka_env ATLAS_REFUND_RESULT_EVENT_ASYNC_DELIVERY=true"
        # shadow 대사 scanner(ADR-0214)를 5초 간격으로 켜서 환불 결과 event 의 미전달, 주문 불일치 finding 을 단계 안에서 확인한다(기본 5분 주기, 기본 stale 기준 5분은 그대로).
        kafka_env="$kafka_env ATLAS_RECONCILIATION_SCANNER_ENABLED=true ATLAS_RECONCILIATION_SCANNER_INITIAL_DELAY=PT10S ATLAS_RECONCILIATION_SCANNER_POLL_INTERVAL=PT5S"
    fi
fi
# saturation 단계는 구매자 한 명이 열린 checkout 을 계속 만들므로 구매자별 열린 checkout 과 예약 수량 한도를 올린다(ADR-0127 의 기본값 1, 50 은 그대로 둔 채 이 시험에서만).
saturation_env=''
if [[ ,${PHASES:-load}, == *,saturation,* ]]; then
    saturation_env="ATLAS_CHECKOUT_BUYER_LIMIT_OPEN_CHECKOUTS=100000 ATLAS_CHECKOUT_BUYER_LIMIT_RESERVED_UNITS=100000"
    export INITIAL_STOCK=${INITIAL_STOCK:-20000}
fi

export PRIVATE_DIR="$private" BASE_URL="http://127.0.0.1:$APP_PORT" MAIL_API_URL="http://127.0.0.1:$MAIL_API_PORT"
if [[ ${PHASES:-load} == *dbpartition* ]]; then export DB_PORT="$TOXI_DB_PORT"; else export DB_PORT="$APP_PG_PORT"; fi
export DIRECT_PAYPAL=YES
export KAFKA_STOP_CONTAINERS="${KAFKA_STOP_CONTAINERS:-}"
export KAFKA_ADMIN_CONTAINER="${KAFKA_ADMIN_CONTAINER:-}"
export KAFKA_ACTIVE_CONTROLLER_NODE="${KAFKA_ACTIVE_CONTROLLER_NODE:-}"
export TOXI_API_URL TOXI_DB_PROXY
export ATLAS_PAYMENT_RECOVERY_WORKER_ENABLED=true
# 부하 하네스가 한 origin(127.0.0.1)에서 가입과 로그인을 반복하므로 인증 origin 한도만 올린다(EXP-231 과 같은 값).
export APP_EXTRA_ENV="ATLAS_AUTH_THROTTLE_ORIGIN_LIMIT=100000 $kafka_env $saturation_env ${APP_EXTRA_ENV_ADD:-}"
if [[ ${KAFKA:-} == 1 ]]; then
    printf 'KAFKA env(앱 추가): %s\n' "${kafka_env:-<없음>}" >&2
fi
if [[ ${JFR:-} == 1 ]]; then
    export APP_EXTRA_JAVA_OPTS="-XX:StartFlightRecording=settings=profile,name=exp233"
fi
bash "$real/start-app.sh" > "$private/application.log" 2>&1 &
app_pid=$!
# start-app.sh 는 exec 로 JVM 이 되므로 이 PID 가 곧 JVM 이다. load-flow.mjs 가 kill -9 대상으로 쓴다.
export APP_PID=$app_pid
for _ in $(seq 1 180); do
    if curl --noproxy '*' -fsS "$BASE_URL/actuator/health" >/dev/null 2>&1; then break; fi
    if ! kill -0 "$app_pid" 2>/dev/null; then
        tail -40 "$private/application.log" >&2
        fail 'ATLAS 시작 실패. 비공개 임시 로그는 프로세스 종료 시 제거한다.'
    fi
    sleep 1
done
curl --noproxy '*' -fsS "$BASE_URL/actuator/health" >/dev/null || fail 'ATLAS 가 180초 안에 healthy 상태가 되지 않았다.'

export PG_CONTAINER="$app_pg"
export RESULTS_DIR=${RESULTS_DIR:-$ATLAS_LOCAL/out/exp233/$(date +%Y%m%d-%H%M%S)}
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
shasum -a 256 "$jar" | cut -d' ' -f1 > "$RESULTS_DIR/jar.sha256"

flow_status=0
node "$harness/load-flow.mjs" || flow_status=$?
if [[ ${JFR:-} == 1 ]]; then
    # $! 는 이 셸 안의 가상 PID 일 수 있으므로 앱 포트를 listen 하는 실제 JVM 을 찾는다.
    live_pid=$(lsof -ti "tcp:$APP_PORT" -sTCP:LISTEN | head -1)
    jcmd "$live_pid" JFR.dump name=exp233 filename="$RESULTS_DIR/app.jfr" >&2 || printf 'JFR 덤프 실패\n' >&2
fi
if [[ ${EVIDENCE:-} == 1 ]]; then
    # 캡처가 비었을 때 원인을 구분하려고 Prometheus 수집 대상 상태를 남긴다(주소, 오류 문자열만).
    curl --noproxy '*' -fsS "http://127.0.0.1:$PROM_PORT/api/v1/targets" 2>/dev/null \
        | python3 -c 'import json,sys; [print(t["labels"].get("job"), t["health"], (t.get("lastError") or "")[:120]) for t in json.load(sys.stdin)["data"]["activeTargets"]]' \
        > "$RESULTS_DIR/prometheus-targets.txt" 2>&1 || :
fi
printf '실험 결과(비밀 없음): %s\n' "$RESULTS_DIR" >&2
exit "$flow_status"
