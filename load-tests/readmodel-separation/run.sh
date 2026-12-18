#!/bin/bash
# 검색 read model과 정산 조회 투영을 별도 JVM과 별도 PostgreSQL로 띄우고, 쓰기 흐름 도중 정지와 시작을 반복해
# 수렴, 유실, 중복, 원본 앱의 계속 동작을 잰다(flow-readmodel.mjs, EXP-235).
# 구성: 원본 앱(호스트 JVM, 변경 이벤트 relay와 정산 항목 relay 켬) + 원본 PostgreSQL + 단일 Kafka broker +
#       검색 read model JVM과 전용 PostgreSQL + 정산 투영 JVM과 전용 PostgreSQL. stub, MockWebServer, fake provider 는 없다.
#       checkout 은 실제 PayPal Sandbox 로 PAID 까지 가고 구매자 승인은 headless Chromium 이 수행한다.
# 필수: REAL_SANDBOX_OPT_IN=YES, git 제외 .env.local(Sandbox 자격 증명), Docker(infra 만), JDK 25, node.
# 선택:
#   PHASES="catalog,settlement,rollback"  실행할 단계(flow-readmodel.mjs 머리말 참고, 기본 catalog,settlement)
#   EVIDENCE=1   Prometheus, postgres-exporter 3개, Grafana, image renderer 를 같은 project 에 띄우고 패널 PNG 를 $RESULTS_DIR/evidence 에 쓴다
#   SKIP_BUILD=1 이미 빌드한 jar 사용, ATLAS_APP_JAR=<jar>
#   PRE_PRODUCTS, STREAM_RATE, DOWN_S, SETTLE_RATE  단계 매개변수(flow-readmodel.mjs 가 읽는다)
#   RESULTS_DIR  결과 위치(기본 $ATLAS_LOCAL/out/exp235/<시각>)
# 호스트 전체 잠금(measure-lock.sh)은 측정 전에 잡고 정리할 때 푼다. MEASURE_LOCK_HELD=1 이면 호출자가 잡은 잠금을 쓴다.
source "$(dirname "${BASH_SOURCE[0]}")/../lib/atlas-local.sh"
set -euo pipefail
umask 077
root=$(cd "$(dirname "$0")/../.." && pwd)
harness="$root/load-tests/readmodel-separation"
real="$root/load-tests/paypal-real-fault"
mkdir -p "$ATLAS_LOCAL/tmp"
private=$(mktemp -d "$ATLAS_LOCAL/tmp/readmodel-sep.XXXXXXXX")
chmod 700 "$private"
project="atlas-rm-sep-$$-$RANDOM"
export ATLAS_EXP_TAG=${ATLAS_EXP_TAG:-readmodel-separation}
lock_tag="readmodel-separation-$$"
lock_held=0
app_pid=''
cleanup_done=0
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
    # flow-readmodel.mjs 가 띄운 역할 JVM 과 재기동한 앱의 PID 파일들.
    for pid_file in "$private"/*.pid; do
        [[ -r $pid_file ]] || continue
        role_pid=$(cat "$pid_file")
        [[ $role_pid =~ ^[0-9]+$ ]] && kill -TERM "$role_pid" 2>/dev/null || :
    done
    for port in "${ROLE_PORT_CATALOG:-0}" "${ROLE_PORT_SETTLEMENT:-0}"; do
        listener=$(lsof -ti "tcp:$port" -sTCP:LISTEN 2>/dev/null | head -1 || :)
        [[ -n $listener ]] && kill -TERM "$listener" 2>/dev/null || :
    done
    if [[ -n $app_pid ]]; then
        kill -TERM "$app_pid" 2>/dev/null || :
        for _ in {1..40}; do kill -0 "$app_pid" 2>/dev/null || break; sleep 0.25; done
        kill -KILL "$app_pid" 2>/dev/null || :
        wait "$app_pid" 2>/dev/null || :
    fi
    "${compose[@]}" --profile evidence down --volumes --remove-orphans >/dev/null 2>&1 || cleanup_failed=1
    remaining=$("${compose[@]}" --profile evidence ps -aq 2>/dev/null) || cleanup_failed=1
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
for command in docker java node openssl curl nc lsof; do
    command -v "$command" >/dev/null || fail "필수 실행 파일이 없다: $command"
done
if [[ -z ${JAVA_HOME:-} && -d /opt/homebrew/opt/openjdk@25 ]]; then export JAVA_HOME=/opt/homebrew/opt/openjdk@25; fi
[[ -n ${JAVA_HOME:-} ]] && export PATH="$JAVA_HOME/bin:$PATH"
[[ $(java -version 2>&1 | head -1) == *'"25'* ]] || fail 'JDK 25 가 필요하다(JAVA_HOME).'

export APP_PORT=${APP_PORT:-19581}
export ROLE_PORT_CATALOG=${ROLE_PORT_CATALOG:-19582}
export ROLE_PORT_SETTLEMENT=${ROLE_PORT_SETTLEMENT:-19583}
export APP_PG_PORT=${APP_PG_PORT:-19543}
export SEARCH_PG_PORT=${SEARCH_PG_PORT:-19544}
export PROJECTION_PG_PORT=${PROJECTION_PG_PORT:-19545}
export KAFKA_PORT=${KAFKA_PORT:-19592}
export MAIL_SMTP_PORT=${MAIL_SMTP_PORT:-19526}
export MAIL_API_PORT=${MAIL_API_PORT:-19525}
export PROM_PORT=${PROM_PORT:-19590}
export GRAFANA_PORT=${GRAFANA_PORT:-13213}
for port in "$APP_PORT" "$ROLE_PORT_CATALOG" "$ROLE_PORT_SETTLEMENT" "$APP_PG_PORT" "$SEARCH_PG_PORT" "$PROJECTION_PG_PORT" \
        "$KAFKA_PORT" "$MAIL_SMTP_PORT" "$MAIL_API_PORT"; do
    if nc -z 127.0.0.1 "$port" 2>/dev/null; then fail "포트 $port 를 다른 프로세스가 사용 중이다."; fi
done

# 임시 비밀은 권한 600/700 파일과 이 프로세스의 환경에만 두고 종료 시 제거한다.
openssl rand -base64 48 | tr -d '\n' > "$private/jwt"
printf 'Pw-%s\n' "$(openssl rand -hex 16)" > "$private/acctpw"
openssl rand -hex 24 | tr -d '\n' > "$private/db-password"
openssl rand -hex 24 | tr -d '\n' > "$private/role-token"
export DB_PASSWORD
DB_PASSWORD=$(cat "$private/db-password")
export GRAFANA_PASSWORD=${GRAFANA_PASSWORD:-$(openssl rand -hex 12)}

if [[ ! -d $real/node_modules/playwright ]]; then (cd "$real" && npm ci --no-audit --no-fund); fi
if ! (cd "$real" && node --input-type=module -e \
        'import { chromium } from "playwright"; import { existsSync } from "node:fs"; process.exit(existsSync(chromium.executablePath()) ? 0 : 1)'); then
    (cd "$real" && npx playwright install chromium)
fi

if [[ ${MEASURE_LOCK_HELD:-} == 1 ]]; then
    printf '호스트 잠금은 호출자가 이미 잡고 있다(MEASURE_LOCK_HELD=1).\n' >&2
else
    bash "$root/.omp/scripts/measure-lock.sh" acquire "$lock_tag" 60 >&2
    lock_held=1
fi
bash "$root/.omp/scripts/measure-lock.sh" status >&2 || :

# 잠금은 측정끼리의 순서만 지킨다. 다른 프로젝트의 CPU 부하는 막지 못하므로 시작 전에 load1 이 내려가기를 기다린다.
load1() { sysctl -n vm.loadavg | tr -d '{}' | awk '{print $1}'; }
wait_deadline=$(( $(date +%s) + ${LOAD_WAIT_SECONDS:-900} ))
while awk -v l="$(load1)" -v max="${LOAD1_START_MAX:-8}" 'BEGIN { exit !(l >= max) }'; do
    if (( $(date +%s) > wait_deadline )); then printf '시작 시점 load1 이 %s 미만으로 내려오지 않았다(현재 %s). 그대로 시작한다.\n' "${LOAD1_START_MAX:-8}" "$(load1)" >&2; break; fi
    printf 'load1=%s 이 높아 대기\n' "$(load1)" >&2
    sleep 15
done
export START_LOAD1
START_LOAD1=$(load1)
printf '측정 시작 load1=%s\n' "$START_LOAD1" >&2
if [[ -z ${ATLAS_APP_JAR:-} && ${SKIP_BUILD:-} != 1 ]]; then
    if ! (cd "$root" && ./gradlew --no-daemon :Atlas-application:bootJar) > "$private/build.log" 2>&1; then
        tail -40 "$private/build.log" >&2
        fail 'bootJar 빌드가 실패했다.'
    fi
fi
jar=${ATLAS_APP_JAR:-$root/Atlas-application/build/libs/Atlas-application.jar}
[[ -f $jar ]] || fail "jar 가 없다: $jar"
export ATLAS_APP_JAR="$jar"

cat > "$PROMETHEUS_CONFIG" <<E
global:
  scrape_interval: 2s
scrape_configs:
  - job_name: atlas-app
    metrics_path: /actuator/prometheus
    static_configs:
      - targets: ["host.docker.internal:$APP_PORT"]
  - job_name: catalog-search-jvm
    metrics_path: /actuator/prometheus
    static_configs:
      - targets: ["host.docker.internal:$ROLE_PORT_CATALOG"]
  - job_name: settlement-projection-jvm
    metrics_path: /actuator/prometheus
    static_configs:
      - targets: ["host.docker.internal:$ROLE_PORT_SETTLEMENT"]
  - job_name: app-pg
    static_configs:
      - targets: ["app-postgres-exporter:9187"]
  - job_name: search-pg
    static_configs:
      - targets: ["search-postgres-exporter:9187"]
  - job_name: projection-pg
    static_configs:
      - targets: ["projection-postgres-exporter:9187"]
E
chmod 644 "$PROMETHEUS_CONFIG"

profile_args=()
if [[ ${EVIDENCE:-} == 1 ]]; then profile_args=(--profile evidence); fi
"${compose[@]}" ${profile_args[@]+"${profile_args[@]}"} up -d --wait
app_pg=$("${compose[@]}" ps -q app-postgres)
search_pg=$("${compose[@]}" ps -q search-postgres)
projection_pg=$("${compose[@]}" ps -q projection-postgres)
kafka=$("${compose[@]}" ps -q kafka)
[[ -n $app_pg && -n $search_pg && -n $projection_pg && -n $kafka ]] || fail '격리 컨테이너를 찾지 못했다.'
# topic 은 broker 안에서 만든다(호스트 JVM 용 advertised listener 가 loopback 이라 다른 컨테이너에서는 접속할 수 없다).
for topic in atlas.catalog.product-changes atlas.catalog.product-changes.dlq atlas.settlement.ledger-entries atlas.settlement.ledger-entries.dlq; do
    docker exec "$kafka" /opt/kafka/bin/kafka-topics.sh --bootstrap-server "localhost:$KAFKA_PORT" --create --if-not-exists \
        --topic "$topic" --partitions 3 --replication-factor 1 >/dev/null
done

export PRIVATE_DIR="$private" BASE_URL="http://127.0.0.1:$APP_PORT" MAIL_API_URL="http://127.0.0.1:$MAIL_API_PORT"
export DB_PORT="$APP_PG_PORT" DIRECT_PAYPAL=YES
export ATLAS_PAYMENT_RECOVERY_WORKER_ENABLED=true
# 원본 앱: 두 relay 를 켠다(기본 꺼짐). 인증 origin 한도는 단일 origin 반복 가입 때문에만 올린다.
export APP_EXTRA_ENV="ATLAS_AUTH_THROTTLE_ORIGIN_LIMIT=100000 ATLAS_CATALOG_CHANGE_EVENT_RELAY_ENABLED=true ATLAS_CATALOG_CHANGE_EVENT_RELAY_BOOTSTRAP_SERVERS=127.0.0.1:$KAFKA_PORT ATLAS_SETTLEMENT_ENTRY_EVENT_RELAY_ENABLED=true ATLAS_SETTLEMENT_ENTRY_EVENT_RELAY_BOOTSTRAP_SERVERS=127.0.0.1:$KAFKA_PORT"
export APP_EXTRA_JAVA_OPTS="-Xms256m -Xmx1g"
bash "$real/start-app.sh" > "$private/application.log" 2>&1 &
app_pid=$!
for _ in $(seq 1 180); do
    if curl --noproxy '*' -fsS "$BASE_URL/actuator/health" >/dev/null 2>&1; then break; fi
    if ! kill -0 "$app_pid" 2>/dev/null; then
        tail -40 "$private/application.log" >&2
        fail 'ATLAS 시작 실패. 비공개 임시 로그는 프로세스 종료 시 제거한다.'
    fi
    sleep 1
done
curl --noproxy '*' -fsS "$BASE_URL/actuator/health" >/dev/null || fail 'ATLAS 가 180초 안에 healthy 상태가 되지 않았다.'

export PG_CONTAINER="$app_pg" SEARCH_PG_CONTAINER="$search_pg" PROJECTION_PG_CONTAINER="$projection_pg" KAFKA_CONTAINER="$kafka"
export APP_PID=$app_pid
export RESULTS_DIR=${RESULTS_DIR:-$ATLAS_LOCAL/out/exp235/$(date +%Y%m%d-%H%M%S)}
mkdir -p "$RESULTS_DIR"
export REAL_SANDBOX_OPT_IN=YES
if [[ ${EVIDENCE:-} == 1 ]]; then
    export EVIDENCE GRAFANA_URL="http://127.0.0.1:$GRAFANA_PORT"
    for _ in $(seq 1 90); do
        if curl --noproxy '*' -fsS "$GRAFANA_URL/api/health" >/dev/null 2>&1; then break; fi
        sleep 1
    done
    curl --noproxy '*' -fsS "$GRAFANA_URL/api/health" >/dev/null || fail 'Grafana 가 90초 안에 준비되지 않았다.'
fi
shasum -a 256 "$jar" | cut -d' ' -f1 > "$RESULTS_DIR/jar.sha256"
git -C "$root" rev-parse HEAD > "$RESULTS_DIR/commit.txt"
python3 "$root/scripts/coupling-audit.py" tx-static > "$RESULTS_DIR/tx-static-before.md" 2>&1 || :

flow_status=0
node "$harness/flow-readmodel.mjs" || flow_status=$?
python3 "$root/scripts/coupling-audit.py" tx-static > "$RESULTS_DIR/tx-static-after.md" 2>&1 || :
if [[ ${EVIDENCE:-} == 1 ]]; then
    curl --noproxy '*' -fsS "http://127.0.0.1:$PROM_PORT/api/v1/targets" 2>/dev/null \
        | python3 -c 'import json,sys; [print(t["labels"].get("job"), t["health"], (t.get("lastError") or "")[:120]) for t in json.load(sys.stdin)["data"]["activeTargets"]]' \
        > "$RESULTS_DIR/prometheus-targets.txt" 2>&1 || :
fi
printf '실험 결과(비밀 없음): %s\n' "$RESULTS_DIR" >&2
exit "$flow_status"
