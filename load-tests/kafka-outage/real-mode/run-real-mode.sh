#!/usr/bin/env bash
# EXP-143 harness (docs/03-experiments/EXP-143-kafka-real-mode-repro.md): run the EXP-091 "real" mode — the operating publisher classes themselves
# (ReservationEventBrokerPublisher + ReservationEventConfiguration producer settings) over an
# in-memory event log with the relay's lease loop. No PostgreSQL, no application JVM.
#
# The arm is chosen by the classpath, not by a flag:
#   after   classes from the current checkout's :Atlas-application:bootJar (main, fix #660 applied)
#   before  the same class names compiled from the parent of the fix commit (no chunked send,
#           linger.ms 5, default batch.size)
# The driver prints the loaded class identity (CHUNK_BYTES field and producer batch.size/linger.ms)
# so a run can be checked against its arm.
#
# Usage (needs Docker, JDK 25 for the Gradle build, kafka-clients from the built jar):
#   ARM=after  ROUND=r1 load-tests/kafka-outage/real-mode/run-real-mode.sh
#   ARM=before ROUND=r1 load-tests/kafka-outage/real-mode/run-real-mode.sh
#   ARM=before TRIALS=6 PHASES=3 ROUND=r2 load-tests/kafka-outage/real-mode/run-real-mode.sh
#
# Variables: ARM (after), ROUND (r1) label for output files, TRIALS (12) topics started per round,
#   PHASES (3) broker pauses each trial takes, BATCH (500) relay batch, REPLICAS (2),
#   RATE (20) workflows/s, LOAD_SECONDS (50), PAUSE_AFTER_S (10), PAUSE_S (20), DRAIN_S (90),
#   PORT (19093), FIX_COMMIT (d6b4d4ed, the #660 fix whose parent is the before arm),
#   WORK ($ATLAS_LOCAL/out/exp143/build) extracted classes, OUT ($ATLAS_LOCAL/out/exp143/<arm>-<round>).
# The broker container is named atlasexp-real143 and labelled atlasexp=real143; it is removed on exit.
# DOCKER_HOST must point at the Docker socket (Colima does not set it for you).
source "$(dirname "${BASH_SOURCE[0]}")/../../lib/atlas-local.sh"
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
here="$repo_root/load-tests/kafka-outage/real-mode"
arm="${ARM:-after}"
round="${ROUND:-r1}"
trials="${TRIALS:-12}"
phases="${PHASES:-3}"
batch="${BATCH:-500}"
replicas="${REPLICAS:-2}"
rate="${RATE:-20}"
load_seconds="${LOAD_SECONDS:-50}"
pause_after="${PAUSE_AFTER_S:-10}"
pause_seconds="${PAUSE_S:-20}"
pause_schedule="${PAUSE_SCHEDULE:-}"
fault_mode="${FAULT_MODE:-pause}"
batch_mode="${BATCH_MODE:-poll}"
claim_latency="${CLAIM_LATENCY_MS:-}"
claim_fixed="${CLAIM_FIXED_MS:-}"
cpu_stress="${CPU_STRESS:-0}"
kafka_clients_jar="${KAFKA_CLIENTS_JAR:-}"
run_id="${RUN_ID:-}"
drain="${DRAIN_S:-90}"
port="${PORT:-19093}"
container="atlasexp-real143"
fix_commit="${FIX_COMMIT:-d6b4d4ed}"
work="${WORK:-$ATLAS_LOCAL/out/exp143/build}"
out="${OUT:-$ATLAS_LOCAL/out/exp143/$arm-$round}"
java_bin="${JAVA_HOME:+$JAVA_HOME/bin/}java"
javac_bin="${JAVA_HOME:+$JAVA_HOME/bin/}javac"

app_rel="Atlas-application/src/main/java/com/atlas/application"
jar="$repo_root/Atlas-application/build/libs/Atlas-application.jar"

if [ ! -f "$jar" ]; then
  echo "building $jar (JDK 25 toolchain required)" >&2
  (cd "$repo_root" && ./gradlew :Atlas-application:bootJar -x test --console=plain -q)
fi

# Classes and dependency jars of the application as the running app sees them.
if [ ! -d "$work/after/cls" ]; then
  mkdir -p "$work/after"
  (cd "$work/after" && unzip -q -o "$jar" 'BOOT-INF/classes/*' 'BOOT-INF/lib/*' && mv BOOT-INF/classes cls)
fi
classpath="$work/after/cls:$work/after/BOOT-INF/lib/*"

# Before arm: the publisher and producer configuration as they were before the fix commit.
if [ "$arm" = "before" ]; then
  overlay="$work/before"
  mkdir -p "$overlay/src" "$overlay/cls"
  for file in service/impl/ReservationEventBrokerPublisher.java config/ReservationEventConfiguration.java; do
    mkdir -p "$overlay/src/com/atlas/application/$(dirname "$file")"
    git -C "$repo_root" show "$fix_commit^:$app_rel/$file" > "$overlay/src/com/atlas/application/$file"
  done
  "$javac_bin" -nowarn -cp "$classpath" -d "$overlay/cls" \
    "$overlay/src/com/atlas/application/service/impl/ReservationEventBrokerPublisher.java" \
    "$overlay/src/com/atlas/application/config/ReservationEventConfiguration.java"
  classpath="$overlay/cls:$classpath"
fi

if [ -n "$kafka_clients_jar" ]; then
  [ -f "$kafka_clients_jar" ] || { echo "KAFKA_CLIENTS_JAR not found: $kafka_clients_jar" >&2; exit 2; }
  classpath="$kafka_clients_jar:$classpath"
fi

mkdir -p "$work/driver" "$out"
"$javac_bin" -nowarn -cp "$classpath" -d "$work/driver" "$here/RealPublisherRepro.java"

stress_pids=()
cleanup() {
  for pid in "${stress_pids[@]:-}"; do
    [ -n "$pid" ] && kill "$pid" 2>/dev/null || true
  done
  docker rm -f "$container" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker rm -f "$container" >/dev/null 2>&1 || true
docker run -d --name "$container" --label atlasexp=real143 -p "$port:19093" \
  -e KAFKA_NODE_ID=1 -e KAFKA_PROCESS_ROLES=broker,controller \
  -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER \
  -e KAFKA_LISTENERS=PLAINTEXT://:19093,CONTROLLER://:9093 \
  -e KAFKA_ADVERTISED_LISTENERS=PLAINTEXT://localhost:"$port" \
  -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT \
  -e KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093 \
  -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1 \
  -e KAFKA_AUTO_CREATE_TOPICS_ENABLE=false \
  apache/kafka:3.9.1 >/dev/null

for _ in $(seq 1 60); do
  if docker exec "$container" /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:19093 --list \
      >/dev/null 2>&1; then break; fi
  sleep 1
done

if [ "$cpu_stress" -gt 0 ]; then
  for _ in $(seq 1 "$cpu_stress"); do
    yes > /dev/null &
    stress_pids+=("$!")
  done
  echo "cpu stress: $cpu_stress processes (host load1 before: $(sysctl -n vm.loadavg))"
fi

echo "arm=$arm round=$round port=$port trials=$trials phases=$phases load1=$(sysctl -n vm.loadavg)"

ARM="$arm" ROUND="$round" TRIALS="$trials" PHASES="$phases" BATCH="$batch" REPLICAS="$replicas" RATE="$rate" \
  LOAD_SECONDS="$load_seconds" PAUSE_AFTER_S="$pause_after" PAUSE_S="$pause_seconds" \
  PAUSE_SCHEDULE="$pause_schedule" FAULT_MODE="$fault_mode" BATCH_MODE="$batch_mode" RUN_ID="$run_id" \
  CLAIM_LATENCY_MS="$claim_latency" CLAIM_FIXED_MS="$claim_fixed" DRAIN_S="$drain" \
  BOOTSTRAP="localhost:$port" KAFKA_CONTAINER="$container" OUT="$out" \
  "$java_bin" -cp "$work/driver:$classpath" RealPublisherRepro | tee "$out/stdout-$arm-$round.log"

echo "results: $out"
