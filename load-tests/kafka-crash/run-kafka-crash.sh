#!/usr/bin/env bash
# Runnable harness for the resume item "Kafka consumer exits right after DB commit".
#
# Question: a consumer writes a business effect and commits it, then dies before committing the
# Kafka offset. On restart the same group rereads the uncommitted records. Does that produce a
# duplicate effect?
#
# The repository has no product consumer. The only consumer is the test-only reference
# implementation at ATLAS-application/src/test/java/com/atlas/order/ReservationEventReferenceConsumer.java.
# This script therefore runs KafkaCrashProbe.java, a faithful port of that consumer's apply
# transaction, as an external process so SIGKILL is possible. The observable orchestration
# (publish N, apply K and stop, kill -9, restart, count) is what this script does; the probe is
# the stand-in for the missing process-level consumer entry point. The canonical test version
# would launch ReservationEventReferenceConsumer from a test-source main and kill that process.
#
# Arms (ARMS="dedupe nodedupe" by default):
#   dedupe    the reference contract: dedupe marker + state + effect in one DB transaction,
#             offset committed separately. Expected duplicate effects = 0.
#   nodedupe  negative control: no marker and no monotonic guard. Expected duplicate effects = K.
#             It proves the counter observes duplicates and that the kill landed after the effect
#             commit (otherwise neither arm could show duplicates).
#
# Usage (from the repo root):
#   load-tests/kafka-crash/run-kafka-crash.sh
#   ARMS=dedupe N=20 K=5 load-tests/kafka-crash/run-kafka-crash.sh
#   KEEP=1 load-tests/kafka-crash/run-kafka-crash.sh   # leave the stack and containers for debugging
#
# Environment:
#   REPO_ROOT   default: git toplevel of the current directory
#   N           events to publish (default 20)
#   K           effects to commit before the kill (default 5)
#   OUT         result directory (default: ignored local workspace under the repo)
#   DOCKER_HOST default: unix://$HOME/.colima/default/docker.sock when /var/run/docker.sock is absent
#
# Budget: one repetition per arm, no sustained rate, 20-30 s active window per arm.
# Expected wall time 60-120 s with local images; hard stop well under 5 min per arm.
#
# Cleanup: trap removes every container labelled atlasexp=$tag and runs
# `docker compose -p $project ... down -v --remove-orphans`. No raw data is written outside OUT.
# No password is printed; DB_PASSWORD is generated per run and passed by env.

source "$(dirname "${BASH_SOURCE[0]}")/../lib/atlas-local.sh"
set -Eeuo pipefail

workdir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
repo_root=${REPO_ROOT:-$(cd "$workdir/../.." && pwd)}
if [[ ! -f "$repo_root/load-tests/kafka-outage/compose.yaml" ]]; then
    echo "cannot find the ATLAS repo; set REPO_ROOT" >&2
    exit 2
fi
compose_file="$repo_root/load-tests/kafka-outage/compose.yaml"
probe_src="$workdir/KafkaCrashProbe.java"
N=${N:-20}
K=${K:-5}
ARMS=${ARMS:-"dedupe nodedupe"}
run_id="$(date +%s)-$$"
project="atlas-kafka-crash-$run_id"
tag="kafka-crash-$run_id"
topic="atlas.kafka-crash.$run_id"
out=${OUT:-"$repo_root/.local/kafka-crash/$run_id"}
stage="$ATLAS_LOCAL/cache/kafka-crash/$run_id"
stage_out="$stage/out"
lib="$stage/lib"
classes="$stage/classes"
summary_md="$out/summary.md"
image="eclipse-temurin:25-jre"

[[ "$N" =~ ^[0-9]+$ && "$K" =~ ^[0-9]+$ ]] || { echo "N and K must be integers" >&2; exit 2; }
(( N > 0 && K > 0 && K < N )) || { echo "require 0 < K < N (got N=$N K=$K)" >&2; exit 2; }

if [[ -z "${DOCKER_HOST:-}" && ! -S /var/run/docker.sock && -S "$HOME/.colima/default/docker.sock" ]]; then
    export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock"
fi
dc() { docker compose -p "$project" -f "$compose_file" "$@"; }

mkdir -p "$out" "$lib" "$classes" "$stage_out"
chmod 777 "$stage_out"

load1() { uptime | sed -E 's/.*load averages?: //' | awk '{print $1}'; }
other_stacks() {
    docker ps --filter label=atlasexp --format '{{.Label "atlasexp"}}' 2>/dev/null \
        | awk -v own="$tag" 'NF && $0 != own' | sort -u | tr '\n' ',' | sed 's/,$//'
}
{
    echo "# Kafka consumer crash: duplicate-effect harness"
    echo
    echo "- run_id: $run_id"
    echo "- topic: $topic"
    echo "- N (events): $N, K (effects committed before kill): $K"
    echo "- arms: $ARMS"
    echo "- date: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo
    echo "| arm | events N | K applied before kill | effects at kill | effects after restart | unique events | duplicate effects | max copies | restart read | dedupe skipped | offset at kill (sum) | offset after (sum) | c1 exit | verdict |"
    echo "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"
} > "$summary_md"

cleanup() {
    local status=$?
    set +e
    if [[ "${KEEP:-0}" == "1" ]]; then
        echo "KEEP=1: left project $project and containers labelled atlasexp=$tag" >&2
        exit "$status"
    fi
    docker ps -aq --filter "label=atlasexp=$tag" | while read -r id; do
        [[ -n "$id" ]] && docker rm -f "$id" >/dev/null 2>&1
    done
    [[ -n "${stage:-}" ]] && rm -rf "$stage"
    dc down -v --remove-orphans >/dev/null 2>&1
    exit "$status"
}
trap cleanup EXIT INT TERM

die() { echo "ERROR: $*" >&2; exit 2; }
is_running() { [[ "$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null)" == "true" ]]; }
jget() {
    python3 -c 'import json,sys
d=json.load(open(sys.argv[1]))
v=d.get(sys.argv[2])
print("" if v is None else v)' "$1" "$2"
}
psql_exec() { docker exec -i "$pg" psql -X -q -v ON_ERROR_STOP=1 -U atlas -d atlas_order "$@"; }
psql_scalar() { docker exec -i "$pg" psql -X -q -A -t -v ON_ERROR_STOP=1 -U atlas -d atlas_order -c "$1"; }
psql_row() { docker exec -i "$pg" psql -X -q -A -t -F '|' -v ON_ERROR_STOP=1 -U atlas -d atlas_order -c "$1"; }
psql_stats() {
    psql_row "SELECT
        (SELECT count(*) FROM reservation_event_effect),
        (SELECT count(*) FROM (SELECT DISTINCT workflow_id, aggregate_version FROM reservation_event_effect) d),
        (SELECT count(*) FROM reservation_event_effect)
          - (SELECT count(*) FROM (SELECT DISTINCT workflow_id, aggregate_version FROM reservation_event_effect) d),
        (SELECT coalesce(max(c), 0) FROM
            (SELECT count(*) c FROM reservation_event_effect GROUP BY workflow_id, aggregate_version) g);"
}

find_jar() {
    find "$HOME/.gradle/caches/modules-2/files-2.1/$1" -name "$2" \
        ! -name '*-sources.jar' ! -name '*-test.jar' 2>/dev/null | sort -V | tail -1
}

compile_probe() {
    local kafka slf4j postgres
    kafka=$(find_jar org.apache.kafka/kafka-clients 'kafka-clients-*.jar')
    slf4j=$(find_jar org.slf4j/slf4j-api 'slf4j-api-*.jar')
    postgres=$(find_jar org.postgresql/postgresql 'postgresql-*.jar')
    [[ -n "$kafka" && -n "$slf4j" && -n "$postgres" ]] \
        || die "kafka-clients / slf4j-api / postgresql jars not found in ~/.gradle/caches"
    rm -f "$lib"/*.jar
    rm -rf "$classes"
    mkdir -p "$lib" "$classes"
    cp -f "$kafka" "$slf4j" "$postgres" "$lib/"
    javac -cp "$lib/*" -d "$classes" "$probe_src" || die "probe compilation failed"
}

wait_for_host_path() { # wait_for_host_path <host-file> <container> <seconds>
    local file=$1 container=$2 seconds=$3 i
    for ((i = 0; i < seconds * 10; i++)); do
        if [[ -s "$file" ]]; then
            return 0
        fi
        if ((i % 10 == 0)) && ! is_running "$container"; then
            return 1
        fi
        sleep 0.1
    done
    return 1
}

create_probe_container() { # create_probe_container <name> <subcommand> <args...>
    local name=$1
    shift
    docker rm -f "$name" >/dev/null 2>&1 || true
    docker create --name "$name" --network "$net" --label "atlasexp=$tag" -e DB_PASSWORD \
        -v "$classes:/work/classes:ro" -v "$lib:/jars:ro" -v "$container_out:/work/out" \
        "$image" java -cp "/work/classes:/jars/*" KafkaCrashProbe "$@" >/dev/null || return 1
}

probe_offsets() { # probe_offsets <group> <errfile>
    local group=$1 errfile=$2 value i
    for i in 1 2 3; do
        value=$(docker exec "$tool" java -cp "/work/classes:/jars/*" KafkaCrashProbe offsets \
            --bootstrap kafka:9092 --group "$group" 2> "$errfile" | tail -1)
        if [[ "$value" == \{* && "$value" != *'"error"'* ]]; then
            echo "$value"
            return 0
        fi
        sleep 0.5
    done
    echo "$value"
}

arm_fail() {
    local message=$1
    [[ -n "${c1:-}" ]] && docker rm -f "$c1" >/dev/null 2>&1 || true
    [[ -n "${c2:-}" ]] && docker rm -f "$c2" >/dev/null 2>&1 || true
    echo "ARM $arm FAILED: $message" >&2
    python3 - "$adir/result.json" "$arm" "$message" <<'PYJSON'
import json, sys
with open(sys.argv[1], "w", encoding="utf-8") as handle:
    json.dump({"arm": sys.argv[2], "error": sys.argv[3]}, handle, ensure_ascii=False)
    handle.write("\n")
PYJSON
    printf '| %s | %s | %s | - | - | - | - | - | - | - | - | - | - | HARNESS_ERROR: %s |\n' \
        "$arm" "$N" "$K" "${message//|//}" >> "$summary_md"
    return 1
}

run_arm() ( # run_arm <arm> <dedupe on|off>
    set +e
    arm=$1
    dedupe=$2
    adir="$out/$arm"
    mkdir -p "$adir"
    container_out="$stage_out/$arm"
    mkdir -p "$container_out"
    chmod 777 "$container_out"
    group="crash-$run_id-$arm"
    local load_start load_end stacks_start stacks_end
    load_start=$(load1)
    stacks_start=$(other_stacks)
    local c1="atlas-crash-$run_id-$arm-c1"
    local c2="atlas-crash-$run_id-$arm-c2"

    psql_exec -c "TRUNCATE reservation_event_applied, reservation_event_effect, reservation_event_state"
    if [[ $(psql_scalar "SELECT count(*) FROM reservation_event_effect") != "0" ]]; then
        arm_fail "sink was not truncated"; return 1
    fi

    echo "== arm $arm: apply $K effects, kill -9 before offset commit =="
    if ! create_probe_container "$c1" consume \
        --bootstrap kafka:9092 --topic "$topic" --group "$group" \
        --jdbc "jdbc:postgresql://order-postgres:5432/atlas_order" --user atlas \
        --apply-before-kill "$K" --dedupe "$dedupe" --max-poll-records "$K" \
        --marker /work/out/applied.marker --summary /work/out/first.summary.json \
        --max-seconds 20; then
        arm_fail "could not create the first consumer container"; return 1
    fi
    docker start "$c1" >/dev/null
    if ! wait_for_host_path "$container_out/applied.marker" "$c1" 30; then
        docker logs "$c1" > "$adir/c1.log" 2>&1
        arm_fail "consumer did not write the applied marker"; return 1
    fi
    cp "$container_out/applied.marker" "$adir/applied.marker" || { arm_fail "could not copy the applied marker"; return 1; }
    if grep -q '"error"' "$adir/applied.marker"; then
        arm_fail "consumer error: $(cat "$adir/applied.marker")"; return 1
    fi

    local pre_kill
    pre_kill=$(psql_scalar "SELECT count(*) FROM reservation_event_effect")
    if [[ "$pre_kill" != "$K" ]]; then
        arm_fail "effects at kill were $pre_kill, expected $K"; return 1
    fi

    docker kill --signal=KILL "$c1" >/dev/null 2>&1
    local c1_exit
    c1_exit=$(timeout 20 docker wait "$c1" || echo "wait-timeout")
    docker logs "$c1" > "$adir/c1.log" 2>&1
    local at_kill_effects
    at_kill_effects=$(psql_scalar "SELECT count(*) FROM reservation_event_effect")
    if [[ "$at_kill_effects" != "$K" ]]; then
        arm_fail "effects after kill were $at_kill_effects, expected $K"; return 1
    fi
    pre_kill=$at_kill_effects

    local at_kill
    at_kill=$(probe_offsets "$group" "$adir/offsets-at-kill.err")
    echo "$at_kill" > "$adir/committed-at-kill.json"
    if [[ "$c1_exit" != "137" ]]; then
        arm_fail "kill exit code was $c1_exit, expected 137 (SIGKILL)"; return 1
    fi

    echo "   kill point: effects committed=$pre_kill, committed offsets=$at_kill, exit=$c1_exit"
    echo "   restarting the same group $group"

    if ! create_probe_container "$c2" consume \
        --bootstrap kafka:9092 --topic "$topic" --group "$group" \
        --jdbc "jdbc:postgresql://order-postgres:5432/atlas_order" --user atlas \
        --apply-before-kill 0 --dedupe "$dedupe" --max-poll-records 5 \
        --marker /work/out/unused.marker --summary /work/out/restart.summary.json \
        --max-seconds 40; then
        arm_fail "could not create the restart consumer container"; return 1
    fi
    docker start "$c2" >/dev/null
    if ! wait_for_host_path "$container_out/restart.summary.json" "$c2" 60; then
        docker logs "$c2" > "$adir/c2.log" 2>&1
        arm_fail "restart consumer did not finish"; return 1
    fi
    cp "$container_out/restart.summary.json" "$adir/restart.summary.json" || { arm_fail "could not copy the restart summary"; return 1; }
    local c2_exit
    c2_exit=$(timeout 20 docker wait "$c2" || echo "wait-exit")
    docker logs "$c2" > "$adir/c2.log" 2>&1
    if grep -q '"error"' "$adir/restart.summary.json"; then
        arm_fail "restart consumer error: $(cat "$adir/restart.summary.json")"; return 1
    fi

    local after
    after=$(probe_offsets "$group" "$adir/offsets-after.err")
    echo "$after" > "$adir/committed-after.json"

    local stats effects unique duplicates max_copies
    stats=$(psql_stats)
    IFS='|' read -r effects unique duplicates max_copies <<< "$stats"
    local r_received r_effects r_skipped
    r_received=$(jget "$adir/restart.summary.json" received)
    r_effects=$(jget "$adir/restart.summary.json" effects_inserted)
    r_skipped=$(jget "$adir/restart.summary.json" dedupe_skipped)

    load_end=$(load1)
    stacks_end=$(other_stacks)
    echo "   after restart: effects=$effects unique=$unique duplicates=$duplicates max_copies=$max_copies"
    echo "   restart read=$r_received new effects=$r_effects dedupe skipped=$r_skipped offsets=$after"
    echo "   host: load1 $load_start -> $load_end; other stacks: ${stacks_start:-none} -> ${stacks_end:-none}"

    R_ARM="$arm" R_N="$N" R_K="$K" R_EFFECTS_AT_KILL="$pre_kill" \
    R_EFFECTS="$effects" R_UNIQUE="$unique" R_DUP="$duplicates" R_MAX="$max_copies" \
    R_C1_EXIT="$c1_exit" R_AT_KILL="$at_kill" R_AFTER="$after" \
    R_RECEIVED="$r_received" R_RESTART_EFFECTS="$r_effects" R_SKIPPED="$r_skipped" \
    R_C2_EXIT="$c2_exit" R_GROUP="$group" R_TOPIC="$topic" \
    R_LOAD_START="$load_start" R_LOAD_END="$load_end" \
    R_STACKS_START="$stacks_start" R_STACKS_END="$stacks_end" \
    python3 - "$adir/result.json" "$summary_md" <<'PY'
import json, os, sys

out, summary = sys.argv[1], sys.argv[2]
e = os.environ

def integer(name):
    value = e.get(name, "").strip()
    return int(value) if value.lstrip("-").isdigit() else None

def offsets(name):
    try:
        value = json.loads(e.get(name, "{}"))
        if isinstance(value, dict) and "error" not in value:
            return value
    except Exception:
        pass
    return None

def total(value):
    return None if value is None else sum(int(v) for v in value.values())

def numeric(name):
    try:
        return float(e.get(name, ""))
    except (TypeError, ValueError):
        return None

arm = e["R_ARM"]
n, k = integer("R_N"), integer("R_K")
pre, effects, unique = integer("R_EFFECTS_AT_KILL"), integer("R_EFFECTS"), integer("R_UNIQUE")
duplicates, max_copies = integer("R_DUP"), integer("R_MAX")
received, restart_effects, skipped = integer("R_RECEIVED"), integer("R_RESTART_EFFECTS"), integer("R_SKIPPED")
at_kill, after = offsets("R_AT_KILL"), offsets("R_AFTER")
at_kill_sum, after_sum = total(at_kill), total(after)
load_start, load_end = numeric("R_LOAD_START"), numeric("R_LOAD_END")
stacks_start, stacks_end = e.get("R_STACKS_START", ""), e.get("R_STACKS_END", "")
contaminated = (bool(stacks_start) or bool(stacks_end)
                or (load_start is not None and load_start > 12)
                or (load_end is not None and load_end > 12))

if arm == "dedupe":
    passed = (duplicates == 0 and effects == n and unique == n and max_copies == 1
              and pre == k and at_kill_sum == 0 and received == n
              and restart_effects == n - k and skipped == k and after_sum == n)
    verdict = "PASS" if passed else "FAIL"
else:
    passed = (duplicates == k and effects == n + k and pre == k
              and received == n and skipped == 0 and after_sum == n)
    verdict = "CONTROL_OK" if passed else "CONTROL_BROKEN"

result = {
    "arm": arm,
    "question": "duplicate effect after effect commit and SIGKILL before offset commit",
    "events": n,
    "effects_at_kill": pre,
    "kill_exit_code": integer("R_C1_EXIT"),
    "committed_offsets_at_kill": at_kill,
    "committed_offsets_at_kill_sum": at_kill_sum,
    "effects_after_restart": effects,
    "unique_events_with_effect": unique,
    "duplicate_effects": duplicates,
    "max_copies_per_event": max_copies,
    "restart_read": received,
    "restart_new_effects": restart_effects,
    "restart_dedupe_skipped": skipped,
    "committed_offsets_after": after,
    "committed_offsets_after_sum": after_sum,
    "restart_exit_code": integer("R_C2_EXIT"),
    "host": {
        "load1_start": load_start,
        "load1_end": load_end,
        "other_stacks_start": stacks_start,
        "other_stacks_end": stacks_end,
    },
    "contaminated": contaminated,
    "group": e.get("R_GROUP"),
    "topic": e.get("R_TOPIC"),
    "verdict": verdict,
    "passed": passed,
}
with open(out, "w", encoding="utf-8") as handle:
    handle.write(json.dumps(result, indent=2, ensure_ascii=False) + "\n")

def cell(value):
    return "n/a" if value is None else str(value)

with open(summary, "a", encoding="utf-8") as handle:
    handle.write("| %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s | %s |\n" % (
        arm, n, k, cell(pre), cell(effects), cell(unique), cell(duplicates), cell(max_copies),
        cell(received), cell(skipped), cell(at_kill_sum), cell(after_sum),
        cell(integer("R_C1_EXIT")), verdict))
print(json.dumps(result, indent=2, ensure_ascii=False))
PY

    if [[ "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["contaminated"])' "$adir/result.json")" == "True" ]]; then
        echo "   WARNING: host contaminated (load1 > 12 or another labelled stack); repeat this arm once" >&2
    fi

    docker rm -f "$c1" "$c2" >/dev/null 2>&1 || true
    if [[ "$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["passed"])' "$adir/result.json")" != "True" ]]; then
        return 1
    fi
    return 0
)

echo "== checking prerequisites =="
command -v docker >/dev/null || die "docker not found"
command -v java >/dev/null || die "java not found"
command -v javac >/dev/null || die "javac not found"
command -v python3 >/dev/null || die "python3 not found"
docker compose version >/dev/null 2>&1 || die "docker compose plugin not found"
for required_image in apache/kafka:3.9.1 postgres:18.6 "$image"; do
    docker image inspect "$required_image" >/dev/null 2>&1 \
        || echo "WARN: $required_image is not local; it may be pulled and exceed the time budget" >&2
done
compile_probe

echo "== starting the existing compose Kafka + order PostgreSQL (project $project) =="
DB_PASSWORD=$(openssl rand -hex 16)
ATLAS_JWT_SIGNING_SECRET=$(openssl rand -hex 32)
export DB_PASSWORD ATLAS_JWT_SIGNING_SECRET
export EXP_TAG="$tag" TOPIC="$topic"
dc up -d --wait --wait-timeout 120 order-postgres kafka > "$out/compose-up.log" 2>&1 \
    || { cat "$out/compose-up.log" >&2; die "compose stack did not become healthy"; }
pg=$(dc ps -q order-postgres)
kafka=$(dc ps -q kafka)
[[ -n "$pg" && -n "$kafka" ]] || die "could not resolve compose container ids"
net=$(docker inspect -f '{{range $k,$v := .NetworkSettings.Networks}}{{$k}}{{end}}' "$kafka")
[[ -n "$net" ]] || die "could not resolve the compose network"

docker exec "$kafka" /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 \
    --create --if-not-exists --topic "$topic" --partitions 1 --replication-factor 1 \
    > "$out/topic-create.log" 2>&1 || { cat "$out/topic-create.log" >&2; die "topic creation failed"; }
psql_exec <<'SQL'
CREATE TABLE IF NOT EXISTS reservation_event_applied (
    workflow_id uuid NOT NULL, aggregate_version bigint NOT NULL,
    PRIMARY KEY (workflow_id, aggregate_version));
CREATE TABLE IF NOT EXISTS reservation_event_effect (
    workflow_id uuid NOT NULL, aggregate_version bigint NOT NULL);
CREATE TABLE IF NOT EXISTS reservation_event_state (
    workflow_id uuid PRIMARY KEY, aggregate_version bigint NOT NULL);
SQL

tool="atlas-crash-$run_id-tool"
container_out="$stage_out"
docker create --name "$tool" --network "$net" --label "atlasexp=$tag" \
    -v "$classes:/work/classes:ro" -v "$lib:/jars:ro" -v "$container_out:/work/out" \
    "$image" sleep 3600 >/dev/null
docker start "$tool" >/dev/null
docker exec "$tool" java -cp "/work/classes:/jars/*" KafkaCrashProbe publish \
    --bootstrap kafka:9092 --topic "$topic" --count "$N" --out /work/out/events.tsv \
    > "$out/publish.log" 2>&1 || { cat "$out/publish.log" >&2; die "publish failed"; }
cp "$stage_out/events.tsv" "$out/events.tsv" || die "could not copy the published event list"
published=$(wc -l < "$out/events.tsv" | tr -d ' ')
[[ "$published" == "$N" ]] || die "published $published events, expected $N"
echo "published $N events to $topic (partition 1)"

failures=0
for arm in $ARMS; do
    case "$arm" in
        dedupe) dedupe=on ;;
        nodedupe) dedupe=off ;;
        *) die "unknown arm $arm (expected dedupe or nodedupe)" ;;
    esac
    if ! run_arm "$arm" "$dedupe"; then
        failures=$((failures + 1))
    fi
done

echo
echo "== result =="
cat "$summary_md"
echo
echo "artifacts: $out"
echo "each arm: $out/<arm>/result.json, applied.marker, restart.summary.json, c1.log, c2.log, committed-at-kill.json, committed-after.json"
if ((failures > 0)); then
    echo "one or more arms did not match their expected verdict; see result.json files" >&2
    exit 1
fi
