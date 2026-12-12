# EXP-190 실행 환경. `source load-tests/event-platform/b-catalog-read-model/env.sh <stack-tag>` (checkout 은 $HOME 아래여야 한다: Colima 마운트)
R="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@25}"
export DOCKER_HOST="${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}"
export EV_COMPOSE_FILES="$R/load-tests/event-platform/compose.kafka.yaml:$R/load-tests/event-platform/b-catalog-read-model/compose.b.yaml"
# 앱 JVM 힙(-Xms256m -Xmx768m)과 컨테이너 한도는 compose.b.yaml 이 소유한다(#1255 교정). 여기서는 JFR 같은 추가 옵션만 받는다.
export EV_JAVA_OPTS_EXTRA="${EV_JAVA_OPTS_EXTRA:-}"
export EV_JAVA_TOOL_OPTIONS="$EV_JAVA_OPTS_EXTRA"
# 측정 잠금 tag(기본은 스택 tag). rerun-lib.sh 의 wait_clean, stack_up 이 run-gate.sh 에 넘긴다.
export EVB_LOCK_TAG="${EVB_LOCK_TAG:-${1:-evb}}"
export K6_TEST_ACCOUNT_PASSWORD="${K6_TEST_ACCOUNT_PASSWORD:-exp190-local-only-pass}"
export EVB_TAG="${1:-evb}"
S() { bash "$R/load-tests/evidence/stack.sh" "$@"; }
