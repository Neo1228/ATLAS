# EXP-190 실행 환경. `source load-tests/event-platform/b-catalog-read-model/env.sh <stack-tag>` (checkout 은 $HOME 아래여야 한다: Colima 마운트)
R="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@25}"
export DOCKER_HOST="${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}"
export EV_COMPOSE_FILES="$R/load-tests/event-platform/compose.kafka.yaml:$R/load-tests/event-platform/b-catalog-read-model/compose.b.yaml"
export EV_JAVA_OPTS_EXTRA="-Xms256m -Xmx768m"
export EV_JAVA_TOOL_OPTIONS="$EV_JAVA_OPTS_EXTRA"
export K6_TEST_ACCOUNT_PASSWORD="${K6_TEST_ACCOUNT_PASSWORD:-exp190-local-only-pass}"
export EVB_TAG="${1:-evb}"
S() { bash "$R/load-tests/evidence/stack.sh" "$@"; }
