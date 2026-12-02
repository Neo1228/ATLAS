#!/bin/bash
# EXP-147: outbox bloat, retention and claim-latency harness.
#
# One PostgreSQL 18.6 container and one separate pgbench client container, the real V1..V12
# schema, five outbox/log tables under an app-like write mix. No application workers: every
# statement is the production SQL copied into bench.sql. The client has its own cgroup so the
# generator does not compete with the database for the same two CPUs.
#
# Raw output stays outside the repository (DATA_DIR, default is a fresh temporary directory); only the summarized table
# is committed to the EXP document.
#
# usage: ./run.sh [minutes]              default 60
# env knobs: NOTIF_RATE RECOVERY_RATE PAYOUT_RATE EVENT_RATE AUDIT_RATE
#            CLIENTS JOBS DATA_DIR KEEP SKIP_LOCK CONTAINER CLIENT
set -euo pipefail

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=$(cd "$SCRIPT_DIR/../.." && pwd)
MINUTES=${1:-60}
DURATION=$((MINUTES * 60))
DATA_DIR=${DATA_DIR:-$(mktemp -d)}
KEEP=${KEEP:-0}
SKIP_LOCK=${SKIP_LOCK:-0}
CONTAINER=${CONTAINER:-atlas-964-outbox-bloat}
CLIENT=${CLIENT:-${CONTAINER}-client}
TAG=${TAG:-outbox-bloat}
IMAGE=${IMAGE:-postgres:18.6}

NOTIF_RATE=${NOTIF_RATE:-200}
RECOVERY_RATE=${RECOVERY_RATE:-200}
PAYOUT_RATE=${PAYOUT_RATE:-100}
EVENT_RATE=${EVENT_RATE:-400}
AUDIT_RATE=${AUDIT_RATE:-100}
CLIENTS=${CLIENTS:-8}
JOBS=${JOBS:-4}

if [ -z "${DOCKER_HOST:-}" ] && [ -S "$HOME/.colima/default/docker.sock" ]; then
    export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock"
fi

mkdir -p "$DATA_DIR"
PSQL="docker exec $CONTAINER psql -U postgres -d atlas -v ON_ERROR_STOP=1"
PGBENCH="docker exec -e PGPASSWORD=bench $CLIENT pgbench -h 127.0.0.1 -U postgres -d atlas"

cleanup() {
    local status=$?
    if [ "$KEEP" != "1" ]; then
        docker rm -f "$CLIENT" "$CONTAINER" >/dev/null 2>&1 || true
    fi
    if [ "$SKIP_LOCK" != "1" ]; then
        "$REPO_ROOT/.omp/scripts/measure-lock.sh" release "$TAG" >/dev/null 2>&1 || true
    fi
    exit "$status"
}
trap cleanup EXIT INT TERM

if [ "$SKIP_LOCK" != "1" ]; then
    "$REPO_ROOT/.omp/scripts/measure-lock.sh" acquire "$TAG" $((MINUTES + 20)) \
        | tee "$DATA_DIR/lock-start.txt"
fi

{
    echo "=== start $(date -u +%FT%TZ) ==="
    echo "minutes=$MINUTES notif=$NOTIF_RATE recovery=$RECOVERY_RATE payout=$PAYOUT_RATE event=$EVENT_RATE audit=$AUDIT_RATE"
    echo "clients=$CLIENTS jobs=$JOBS db_cpus=2 client_cpus=2"
    "$REPO_ROOT/.omp/scripts/measure-lock.sh" status 2>/dev/null || true
    uptime
} > "$DATA_DIR/conditions-start.txt"

docker rm -f "$CLIENT" "$CONTAINER" >/dev/null 2>&1 || true
docker run -d --name "$CONTAINER" \
    --label "atlasexp=outbox-bloat" \
    --cpus 2 --memory 4g --shm-size 1g \
    -e POSTGRES_PASSWORD=bench -e POSTGRES_DB=atlas \
    "$IMAGE" >/dev/null

for _ in $(seq 1 60); do
    docker exec "$CONTAINER" pg_isready -U postgres -d atlas >/dev/null 2>&1 && break
    sleep 1
done

MIG_DIR="$REPO_ROOT/ATLAS-application/src/main/resources/db/migration"
docker exec "$CONTAINER" mkdir -p /bench/scripts /bench-migrations
docker cp "$SCRIPT_DIR/bench.sql" "$CONTAINER:/bench/bench.sql" >/dev/null
docker cp "$SCRIPT_DIR/metrics.sql" "$CONTAINER:/bench/metrics.sql" >/dev/null

echo "applying schema V1..V12"
for n in $(seq 1 12); do
    name=
    for candidate in "$MIG_DIR"/V"${n}"__*.sql; do
        [ -e "$candidate" ] || continue
        name=$(basename "$candidate")
        break
    done
    if [ -z "$name" ]; then
        echo "migration V$n not found" >&2
        exit 1
    fi
    docker cp "$MIG_DIR/$name" "$CONTAINER:/bench-migrations/$name" >/dev/null
    $PSQL -f "/bench-migrations/$name" >/dev/null
done

echo "seeding 200k accounts"
$PSQL -f /bench/bench.sql >/dev/null
$PSQL -c 'VACUUM ANALYZE' >/dev/null

START_LSN=$($PSQL -Atc "SELECT pg_current_wal_lsn()")
START_WAL=$($PSQL -Atc "SELECT wal_bytes FROM pg_stat_wal")
echo "start_lsn=$START_LSN start_wal=$START_WAL" >> "$DATA_DIR/conditions-start.txt"

docker run -d --name "$CLIENT" \
    --label "atlasexp=outbox-bloat" \
    --cpus 2 --memory 2g \
    --network container:"$CONTAINER" \
    "$IMAGE" sleep infinity >/dev/null
docker exec "$CLIENT" mkdir -p /bench/scripts
docker cp "$SCRIPT_DIR/scripts/." "$CLIENT:/bench/scripts" >/dev/null

snapshot() {
    local label=$1
    {
        echo "=== $label $(date -u +%FT%TZ) ==="
        $PSQL -A -t -F "|" -v start_lsn="$START_LSN" -f /bench/metrics.sql
        uptime
        docker stats --no-stream --format 'db cpu {{.CPUPerc}} mem {{.MemUsage}}' "$CONTAINER" || true
        docker stats --no-stream --format 'client cpu {{.CPUPerc}} mem {{.MemUsage}}' "$CLIENT" || true
    } >> "$DATA_DIR/metrics.log"
}

snapshot start

start_pgbench() {
    local name=$1 clients=$2 jobs=$3 rate=$4
    shift 4
    $PGBENCH -n -M prepared \
        -c "$clients" -j "$jobs" -R "$rate" -T "$DURATION" \
        --progress=60 "$@" > "$DATA_DIR/$name.out" 2>&1 &
}

echo "starting 1,000 outbox writes/s mix for ${MINUTES}m"
start_pgbench notif "$CLIENTS" "$JOBS" "$NOTIF_RATE" \
    -f /bench/scripts/notif_complete.sql@7 -f /bench/scripts/notif_reschedule.sql@3
start_pgbench recovery "$CLIENTS" "$JOBS" "$RECOVERY_RATE" -f /bench/scripts/recovery.sql
start_pgbench payout "$CLIENTS" "$JOBS" "$PAYOUT_RATE" -f /bench/scripts/payout.sql
start_pgbench event "$CLIENTS" "$JOBS" "$EVENT_RATE" \
    -f /bench/scripts/event_insert.sql@95 -f /bench/scripts/event_rollback.sql@5
start_pgbench audit "$CLIENTS" "$JOBS" "$AUDIT_RATE" \
    -f /bench/scripts/audit_insert.sql@90 -f /bench/scripts/audit_rollback.sql@10
start_pgbench relay 2 1 5 -f /bench/scripts/relay_tick.sql

# Claim latency probes: low-rate clients that only run the production claim statement.
$PGBENCH -n -M prepared -c 1 -j 1 -R 10 -T "$DURATION" \
    --log --sampling-rate=1 --log-prefix=/bench/probe_notif \
    -f /bench/scripts/probe_notif.sql > "$DATA_DIR/probe_notif.out" 2>&1 &
$PGBENCH -n -M prepared -c 1 -j 1 -R 10 -T "$DURATION" \
    --log --sampling-rate=1 --log-prefix=/bench/probe_recovery \
    -f /bench/scripts/probe_recovery.sql > "$DATA_DIR/probe_recovery.out" 2>&1 &
$PGBENCH -n -M prepared -c 1 -j 1 -R 5 -T "$DURATION" \
    --log --sampling-rate=1 --log-prefix=/bench/probe_payout \
    -f /bench/scripts/probe_payout.sql > "$DATA_DIR/probe_payout.out" 2>&1 &

END_AT=$(( $(date +%s) + DURATION ))
while [ "$(date +%s)" -lt "$END_AT" ]; do
    sleep 60
    snapshot minute
done
wait

snapshot end
{
    echo "=== end $(date -u +%FT%TZ) ==="
    "$REPO_ROOT/.omp/scripts/measure-lock.sh" status 2>/dev/null || true
    uptime
} >> "$DATA_DIR/conditions-start.txt"

END_LSN=$($PSQL -Atc "SELECT pg_current_wal_lsn()")
END_WAL=$($PSQL -Atc "SELECT wal_bytes FROM pg_stat_wal")

p95() {
    local label=$1 prefix=$2
    # pgbench --log field 3 is transaction latency in microseconds.
    docker exec "$CLIENT" sh -c "cat /bench/$prefix.* | awk '{print \$3}' | sort -n" \
        | awk -v label="$label" '{a[NR]=$1} END {if (NR == 0) {print label " n/a"; exit} printf "%s n=%d p50=%.3fms p95=%.3fms p99=%.3fms max=%.3fms\n", label, NR, a[int(NR*0.50)]/1000, a[int(NR*0.95)]/1000, a[int(NR*0.99)]/1000, a[NR]/1000}' \
        >> "$DATA_DIR/summary.txt"
}

: > "$DATA_DIR/summary.txt"
{
    echo "run_minutes=$MINUTES"
    echo "wal_delta_bytes=$(docker exec "$CONTAINER" psql -U postgres -d atlas -Atc "SELECT pg_wal_lsn_diff('$END_LSN','$START_LSN')")"
    echo "wal_bytes_stat_delta=$((END_WAL - START_WAL))"
    echo "conditions_start:"
    cat "$DATA_DIR/conditions-start.txt"
    echo "workload summaries:"
    for f in notif recovery payout event audit relay; do
        echo "--- $f"
        tail -6 "$DATA_DIR/$f.out"
    done
    echo "claim probes:"
} | tee "$DATA_DIR/summary.txt" >/dev/null
p95 notif_claim probe_notif
p95 recovery_claim probe_recovery
p95 payout_claim probe_payout

echo "raw output: $DATA_DIR"
cat "$DATA_DIR/summary.txt"
