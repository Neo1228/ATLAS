#!/usr/bin/env bash
# Evidence stack: compose.yaml + compose.evidence.yaml as project atlas-ev-<tag>, with the app jar of a commit.
# Dashboards and provisioning come from this checkout; only the application image comes from <commit>.
#
#   stack.sh image <commit>              build atlas-application:ev-<sha12> from <commit> (cached), print it
#   stack.sh up <tag> <commit>           image + start the observability profile (+ EV_PROFILES); wait ready
#   stack.sh k6 <tag> <script.js> [args] docker compose run k6 (in the stack network; scripts under load-tests/)
#   stack.sh psql <tag> [psql args]      psql -XAt as atlas inside the postgres container (stdin passes through)
#   stack.sh compose <tag> <args...>     any docker compose command on the same project and files
#   stack.sh ps <tag> | down <tag>       list | stop and delete containers and volumes of the project
#
# Env: JAVA_HOME (JDK 25 for the build); ports EV_APP_PORT 28180, EV_MGMT_PORT 28181, EV_GRAFANA_PORT 23000,
#      EV_PROM_PORT 29090, EV_PG_PORT 25432, EV_JAEGER_PORT 26686, EV_TOXI_PORT 28474, EV_WIREMOCK_PORT 28091
#      (change them to run two stacks at once); EV_PROFILES opt-in tools: "trace" (Jaeger + OTel Java agent),
#      "fault" (Toxiproxy), "stub" (WireMock GUI); EV_OTEL_METHODS (methods.include list for "trace");
#      EV_JAVA_OPTS_EXTRA more JVM flags for the app (e.g. -XX:StartFlightRecording=filename=/ev-out/app.jfr);
#      EV_COMPOSE_FILES extra overlays, ':'-separated, applied last (scenario-specific wiring);
#      ENV_FILE optional --env-file (e.g. .env.local; never printed). Use the same env for every subcommand.
source "$(dirname "${BASH_SOURCE[0]}")/../lib/atlas-local.sh"
set -euo pipefail
source "$(dirname "$0")/lib.sh"
ev_need docker git curl

OTEL_AGENT_VERSION=2.34.0
OTEL_AGENT_SHA256=da44154cea128257779c8a782b9651fd7c0c6aa177cd3810f9a867ac8509555d
cache="${ATLAS_EVIDENCE_CACHE:-$ATLAS_LOCAL/cache/evidence}"
export EV_AGENT_DIR="$cache/agents"
mkdir -p "$EV_AGENT_DIR"
# Methods traced as internal spans when "trace" is on (SMTP send, LLM call, assistant tool call); classes that do
# not exist at the chosen commit are ignored by the agent.
: "${EV_OTEL_METHODS:=org.springframework.mail.javamail.JavaMailSenderImpl[send];com.atlas.ai.service.impl.ChatCompletionServiceImpl[complete];com.atlas.ai.service.impl.ShoppingTools[execute]}"
read -r -a profiles <<<"${EV_PROFILES:-}"

cmd="${1:-}"
[[ -n "$cmd" ]] || ev_die "usage: stack.sh image|up|k6|psql|compose|ps|down ..."
shift

has_profile() {
  local p
  for p in ${profiles[@]+"${profiles[@]}"}; do [[ "$p" == "$1" ]] && return 0; done
  return 1
}

image_for() {
  local commit="$1" sha img wt
  sha="$(git -C "$EV_REPO_ROOT" rev-parse --verify "$commit^{commit}")" || ev_die "unknown commit: $commit"
  img="atlas-application:ev-${sha:0:12}"
  if docker image inspect "$img" >/dev/null 2>&1; then echo "$img"; return; fi
  wt="$(mktemp -d "${TMPDIR:-/tmp}/atlas-ev-build.XXXXXX")"
  git -C "$EV_REPO_ROOT" worktree add -q --detach "$wt" "$sha"
  (
    trap 'git -C "$EV_REPO_ROOT" worktree remove --force "$wt" >/dev/null 2>&1 || rm -rf "$wt"' EXIT
    cd "$wt"
    ./gradlew --no-daemon -q :atlas-application:bootJar -x test >&2
    jar=""
    for f in atlas-application/build/libs/*.jar; do
      [[ "$f" == *-plain.jar || ! -f "$f" ]] || { jar="$f"; break; }
    done
    [[ -n "$jar" ]] || ev_die "no boot jar built at $sha"
    [[ "$jar" == atlas-application/build/libs/atlas-application.jar ]] \
      || cp "$jar" atlas-application/build/libs/atlas-application.jar
    dockerfile="atlas-application/Dockerfile"
    [[ -f "$dockerfile" ]] || dockerfile="$EV_REPO_ROOT/atlas-application/Dockerfile"
    docker build -q -t "$img" --label "atlas.commit=$sha" -f "$dockerfile" atlas-application >&2
  ) || ev_die "image build failed for $sha"
  echo "$img"
}

otel_agent() {
  local jar="$EV_AGENT_DIR/opentelemetry-javaagent-$OTEL_AGENT_VERSION.jar"
  if [[ ! -f "$jar" ]]; then
    curl -fsSL --max-time 300 -o "$jar.part" \
      "https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v$OTEL_AGENT_VERSION/opentelemetry-javaagent.jar" \
      || ev_die "cannot download the OpenTelemetry Java agent"
    [[ "$(shasum -a 256 "$jar.part" | cut -d' ' -f1)" == "$OTEL_AGENT_SHA256" ]] \
      || { rm -f "$jar.part"; ev_die "OpenTelemetry agent checksum mismatch"; }
    mv "$jar.part" "$jar"
  fi
  # Traces only; metrics stay on Micrometer/Prometheus so dashboards do not change when tracing is on.
  # jdbc-datasource adds DataSource#getConnection spans, i.e. the Hikari wait inside a request.
  echo "-javaagent:/ev-agents/$(basename "$jar") -Dotel.service.name=atlas-application" \
    "-Dotel.exporter.otlp.endpoint=http://jaeger:4318 -Dotel.exporter.otlp.protocol=http/protobuf" \
    "-Dotel.metrics.exporter=none -Dotel.logs.exporter=none" \
    "-Dotel.instrumentation.jdbc-datasource.enabled=true" \
    "-Dotel.instrumentation.methods.include=$EV_OTEL_METHODS"
}

compose() {
  local tag="$1"; shift
  [[ "$tag" =~ ^[a-z0-9][a-z0-9_-]{0,30}$ ]] || ev_die "tag must match [a-z0-9][a-z0-9_-]{0,30}: $tag"
  local args=(-p "atlas-ev-$tag" --project-directory "$EV_REPO_ROOT"
              -f "$EV_REPO_ROOT/compose.yaml" -f "$EV_DIR/compose.evidence.yaml") f p
  if [[ -n "${EV_COMPOSE_FILES:-}" ]]; then
    IFS=':' read -r -a extra <<<"$EV_COMPOSE_FILES"
    for f in "${extra[@]}"; do [[ -f "$f" ]] || ev_die "no such overlay: $f"; args+=(-f "$f"); done
  fi
  [[ -n "${ENV_FILE:-}" ]] && args+=(--env-file "$ENV_FILE")
  args+=(--profile observability)
  for p in ${profiles[@]+"${profiles[@]}"}; do args+=(--profile "$p"); done
  EV_OUT_DIR="$cache/out/$tag"
  mkdir -p "$EV_OUT_DIR"
  EV_TAG="$tag" EV_OUT_DIR="$EV_OUT_DIR" ATLAS_APP_IMAGE="${ATLAS_APP_IMAGE:-atlas-application:local}" docker compose "${args[@]}" "$@"
}

wait_http() {
  local url="$1" what="$2" _
  for _ in $(seq 1 180); do
    curl -fsS -o /dev/null --max-time 2 "$url" 2>/dev/null && return 0
    sleep 2
  done
  ev_die "$what not ready at $url after 360 s"
}

case "$cmd" in
  image)
    [[ $# -eq 1 ]] || ev_die "usage: stack.sh image <commit>"
    image_for "$1"
    ;;
  up)
    [[ $# -eq 2 ]] || ev_die "usage: stack.sh up <tag> <commit>"
    # Colima shares only the home directory with its VM, so bind mounts (grafana/, observability/) from a
    # checkout elsewhere (for example a worktree under /tmp) fail with "not a directory".
    if [[ "${DOCKER_HOST:-}" == *colima* && "$EV_REPO_ROOT" != "$HOME"/* ]]; then
      ev_die "run from a checkout under \$HOME with Colima (this one is outside it)"
    fi
    ATLAS_APP_IMAGE="$(image_for "$2")"
    export ATLAS_APP_IMAGE
    EV_JAVA_TOOL_OPTIONS="${EV_JAVA_OPTS_EXTRA:-}"
    if has_profile trace; then EV_JAVA_TOOL_OPTIONS="$(otel_agent) $EV_JAVA_TOOL_OPTIONS"; fi
    export EV_JAVA_TOOL_OPTIONS
    compose "$1" up -d --no-build >&2
    # Proxies first: when the app reaches SMTP/DB through Toxiproxy, its health stays DOWN until they exist.
    if has_profile fault; then
      wait_http "http://127.0.0.1:${EV_TOXI_PORT:-28474}/version" "toxiproxy"
      TOXI_API_URL="http://127.0.0.1:${EV_TOXI_PORT:-28474}" "$EV_REPO_ROOT/load-tests/toxiproxy/configure-proxies.sh" >&2
    fi
    wait_http "http://127.0.0.1:${EV_MGMT_PORT:-28181}/actuator/health" "application"
    wait_http "$GRAFANA_URL/api/health" "grafana"
    echo "image      $ATLAS_APP_IMAGE"
    echo "api        http://127.0.0.1:${EV_APP_PORT:-28180}"
    echo "actuator   http://127.0.0.1:${EV_MGMT_PORT:-28181}/actuator/prometheus"
    echo "prometheus http://127.0.0.1:${EV_PROM_PORT:-29090}"
    echo "grafana    $GRAFANA_URL/d/atlas-incident-local"
    if has_profile trace; then echo "jaeger     http://127.0.0.1:${EV_JAEGER_PORT:-26686}"; fi
    if has_profile fault; then echo "toxiproxy  http://127.0.0.1:${EV_TOXI_PORT:-28474}"; fi
    if has_profile stub; then echo "wiremock   http://127.0.0.1:${EV_WIREMOCK_PORT:-28091}/__admin/webapp"; fi
    echo "out dir    $cache/out/$1 (container /ev-out)"
    ;;
  k6)
    [[ $# -ge 2 ]] || ev_die "usage: stack.sh k6 <tag> <script.js> [k6 run args]"
    tag="$1" script="$2"; shift 2
    case "$script" in load-tests/*) script="${script#load-tests/}" ;; esac
    [[ -f "$EV_REPO_ROOT/load-tests/$script" ]] || ev_die "no such script under load-tests/: $script"
    compose "$tag" --profile loadtest run --rm --no-deps k6 run "$@" "/scripts/$script"
    ;;
  psql)
    [[ $# -ge 1 ]] || ev_die "usage: stack.sh psql <tag> [psql args]"
    tag="$1"; shift
    compose "$tag" exec -T postgres psql -XAt -v ON_ERROR_STOP=1 -U atlas -d atlas "$@"
    ;;
  compose)
    [[ $# -ge 2 ]] || ev_die "usage: stack.sh compose <tag> <docker compose args...>"
    tag="$1"; shift
    compose "$tag" "$@"
    ;;
  ps)
    [[ $# -eq 1 ]] || ev_die "usage: stack.sh ps <tag>"
    compose "$1" ps
    ;;
  down)
    [[ $# -eq 1 ]] || ev_die "usage: stack.sh down <tag>"
    compose "$1" --profile loadtest down -v --remove-orphans
    ;;
  *) ev_die "unknown command: $cmd" ;;
esac
