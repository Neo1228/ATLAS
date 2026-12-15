#!/usr/bin/env python3
"""Same-condition A/B of the V39 partial indexes under pgbench write load.

  write-ab.py setup                      create bench_pool (pool.sql), copy scripts, stop autovacuum on the two tables
  write-ab.py run <W-A|W-B|W-C> <clients> [--seconds 60] [--order ABBAABBAAB]
  write-ab.py teardown                   drop bench rows and bench_pool, restore autovacuum and the V39 indexes

Arm A = the two V39 indexes present (the repository state), arm B = both dropped. Between runs of one cell the runner
deletes bench rows (amount_won = 1), VACUUMs both tables, switches the arm (DROP/CREATE INDEX), CHECKPOINTs, then reads
counter baselines, runs pgbench -M prepared for --seconds, and reads the counters again. One TSV row per run goes to
$OUT/write-ab.tsv; pgbench output and per-transaction logs stay under $OUT/write/ (outside the repository).

Gate per run (recorded): other containers' CPU < 100% at the start and < 150% at the end, host load1 < 12 and 0 aiops
containers; otherwise the run is marked `discarded` and the slot is repeated. VM load1 is recorded as a covariate (the
original rule, start < 4 and end <= 8, could not hold at 32 clients because the bench itself drives the load average). Hold measure-lock.sh around each cell.

Env: DB_CONTAINER (atlas-scale-pg), DB_USER, DB_NAME, OUT ($ATLAS_LOCAL/out/scale-run), REPO (checkout root).
"""
import os as _os
import sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), '../../lib'))
import atlas_local  # noqa: E402
import glob
import json
import os
import subprocess
import sys
import threading
import time

CONTAINER = os.environ.get("DB_CONTAINER", "atlas-scale-pg")
USER = os.environ.get("DB_USER", "atlas")
DB = os.environ.get("DB_NAME", "atlas")
OUT = os.environ.get("OUT") or atlas_local.path("out", "scale-run")
HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.environ.get("REPO", os.path.abspath(os.path.join(HERE, "..", "..", "..")))
V39 = os.path.join(REPO, "Atlas-application/src/main/resources/db/migration/V39__refund_sweep_partial_indexes.sql")
INDEXES = ("payment_refund_operation_pending_idx", "order_refund_request_claim_rejected_idx")
TABLES = ("payment_refund_operation", "order_refund_request")


def sh(cmd, **kw):
    return subprocess.run(cmd, capture_output=True, text=True, **kw)


def psql(sql, stdin=None):
    p = subprocess.run(["docker", "exec", "-i", CONTAINER, "psql", "-U", USER, "-d", DB, "-X", "-At", "-v", "ON_ERROR_STOP=1", "-c", sql],
                       capture_output=True, text=True)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.strip()[:500])
    return p.stdout.strip()


def psql_file(path):
    with open(path, "rb") as f:
        p = subprocess.run(["docker", "exec", "-i", CONTAINER, "psql", "-U", USER, "-d", DB, "-X", "-At", "-v", "ON_ERROR_STOP=1"],
                           stdin=f, capture_output=True, text=True)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.strip()[:500])
    return p.stdout.strip()


def vm_load1():
    return float(sh(["colima", "ssh", "--", "cat", "/proc/loadavg"]).stdout.split()[0])


def host_load1():
    return os.getloadavg()[0]


def aiops():
    return sum(1 for n in sh(["docker", "ps", "--format", "{{.Names}}"]).stdout.split() if n.startswith("aiops-"))


def foreign_cpu():
    """Summed CPU% of running containers other than the bench database and its observability stack (docker stats)."""
    out = sh(["docker", "stats", "--no-stream", "--format", "{{.Name}} {{.CPUPerc}}"]).stdout
    total = 0.0
    for line in out.splitlines():
        name, _, pct = line.partition(" ")
        if name == CONTAINER or name.startswith("scale-obs-"):
            continue
        try:
            total += float(pct.strip().rstrip("%"))
        except ValueError:
            pass
    return total


def quiet():
    """Gate for the pgbench cells. The bench's own 32 clients push the VM load1 past 8 by themselves, so the load average cannot
    tell other tenants apart from the bench; the gate uses the other containers' CPU instead (< 100% of one core)."""
    return foreign_cpu() < 100.0


def arm_set(arm):
    if arm == "A":
        psql_file(V39)  # CREATE INDEX IF NOT EXISTS for both (the migration is the single definition)
    else:
        psql("; ".join(f"DROP INDEX IF EXISTS {i}" for i in INDEXES))


def prep(arm):
    psql("DELETE FROM order_refund_request WHERE amount_won = 1")
    psql("DELETE FROM payment_refund_operation WHERE amount_won = 1")
    psql(f"VACUUM (ANALYZE) {', '.join(TABLES)}")
    arm_set(arm)
    psql("CHECKPOINT")
    time.sleep(3)


def snapshot():
    psql("SELECT pg_stat_force_next_flush()")
    row = psql("""SELECT pg_current_wal_lsn()::text, (SELECT wal_bytes::text FROM pg_stat_wal), (SELECT wal_fpi::text FROM pg_stat_wal),
        (SELECT xact_commit::text FROM pg_stat_database WHERE datname = current_database()),
        (SELECT num_timed + num_requested FROM pg_stat_checkpointer)""").split("|")
    tables = {}
    for r in psql(f"""SELECT relname, n_tup_ins, n_tup_upd, n_tup_hot_upd FROM pg_stat_user_tables
        WHERE relname IN ({', '.join("'%s'" % t for t in TABLES)})""").splitlines():
        name, ins, upd, hot = r.split("|")
        tables[name] = (int(ins), int(upd), int(hot))
    return {"lsn": row[0], "wal_bytes": int(float(row[1])), "wal_fpi": int(row[2]), "commits": int(row[3]),
            "checkpoints": int(row[4]), "tables": tables}


def index_sizes():
    out = {}
    for r in psql("""SELECT indexrelid::regclass::text, pg_relation_size(indexrelid) FROM pg_index
        WHERE indexrelid::regclass::text IN ('payment_refund_operation_pending_idx', 'order_refund_request_claim_rejected_idx')""").splitlines():
        name, size = r.split("|")
        out[name] = int(size)
    return out


def sample_waits(stop, counts):
    while not stop.is_set():
        try:
            for r in psql("""SELECT coalesce(wait_event_type, 'CPU') FROM pg_stat_activity WHERE datname = current_database()
                AND state = 'active' AND pid <> pg_backend_pid() AND backend_type = 'client backend'""").splitlines():
                counts[r] = counts.get(r, 0) + 1
        except RuntimeError:
            pass
        stop.wait(1.0)


def percentile(sorted_values, q):
    if not sorted_values:
        return float("nan")
    return sorted_values[min(len(sorted_values) - 1, int(q * len(sorted_values)))]


def pool_size():
    return int(psql("SELECT max(k) FROM bench_pool"))


def run_once(workload, clients, seconds, slot, arm, tag):
    gate = {"vm0": vm_load1(), "host0": host_load1(), "aiops": aiops(), "foreign0": foreign_cpu()}
    prep(arm)
    idx_start = index_sizes()
    before = snapshot()
    waits, stop = {}, threading.Event()
    sampler = threading.Thread(target=sample_waits, args=(stop, waits), daemon=True)
    sampler.start()
    log_prefix = f"/tmp/pgb-{tag}"
    sh(["docker", "exec", CONTAINER, "sh", "-c", f"rm -f {log_prefix}*"])
    t0 = time.time()
    p = sh(["docker", "exec", CONTAINER, "pgbench", "-U", USER, "-d", DB, "-n", "-M", "prepared", "-c", str(clients),
            "-j", str(min(clients, 4)), "-T", str(seconds), "-D", f"pool={pool_size()}", "-f", f"/tmp/{workload.lower()}.sql",
            "-l", f"--log-prefix={log_prefix}"])
    t1 = time.time()
    stop.set()
    sampler.join(timeout=5)
    after = snapshot()
    gate.update(vm1=vm_load1(), host1=host_load1(), foreign1=foreign_cpu())
    latencies = []
    logs = sh(["docker", "exec", CONTAINER, "sh", "-c", f"cat {log_prefix}*"]).stdout
    for line in logs.splitlines():
        cols = line.split()
        if len(cols) >= 3 and cols[2].isdigit():
            latencies.append(int(cols[2]) / 1000.0)
    latencies.sort()
    text = p.stdout + p.stderr
    tps = next((float(l.split("=")[1].split()[0]) for l in text.splitlines() if l.startswith("tps =")), float("nan"))
    failed = next((int(l.split(":")[1].split()[0]) for l in text.splitlines() if l.startswith("number of failed transactions")), 0)
    txns = len(latencies)
    lsn_diff = int(float(psql(f"SELECT pg_wal_lsn_diff('{after['lsn']}', '{before['lsn']}')")))
    d = {"tps": tps, "txns": txns, "failed": failed, "lat_avg_ms": sum(latencies) / txns if txns else float("nan"),
         "p95_ms": percentile(latencies, 0.95), "p99_ms": percentile(latencies, 0.99),
         "wal_lsn_bytes": lsn_diff, "wal_stat_bytes": after["wal_bytes"] - before["wal_bytes"],
         "wal_fpi": after["wal_fpi"] - before["wal_fpi"], "checkpoints": after["checkpoints"] - before["checkpoints"],
         "commits": after["commits"] - before["commits"]}
    for t in TABLES:
        for i, label in enumerate(("ins", "upd", "hot")):
            d[f"{t}.{label}"] = after["tables"][t][i] - before["tables"][t][i]
    sizes = index_sizes()
    discarded = gate["foreign1"] >= 150 or gate["foreign0"] >= 100 or gate["host0"] >= 12 or gate["aiops"] != 0 or failed > 0.005 * max(txns, 1)
    row = {"tag": tag, "workload": workload, "clients": clients, "slot": slot, "arm": arm,
           "status": "discarded" if discarded else "ok", "start": round(t0, 3), "end": round(t1, 3), **gate, **d,
           "idx_bytes": sizes, "idx_start_bytes": idx_start, "waits": waits}
    with open(f"{OUT}/write-ab.tsv", "a") as f:
        f.write(json.dumps(row) + "\n")
    os.makedirs(f"{OUT}/write", exist_ok=True)
    open(f"{OUT}/write/{tag}.pgbench.txt", "w").write(text)
    print(f"{tag}: arm {arm} tps {tps:.1f} p95 {d['p95_ms']:.2f} ms wal/tx {lsn_diff / max(txns, 1):.0f} B hot_upd "
          f"{d['payment_refund_operation.hot']}/{d['payment_refund_operation.upd']} vm {gate['vm0']}->{gate['vm1']} "
          f"{'DISCARDED' if discarded else 'ok'}", flush=True)
    return not discarded


def run_cell(workload, clients, seconds, order, warmup):
    if warmup:
        # one unrecorded run with the first slot's arm: the first run after DDL and cache churn is slower in both arms
        while not quiet():
            time.sleep(10)
        run_once(workload, clients, warmup, 0, order[0], f"{workload}-c{clients}-warmup")
        os.rename(f"{OUT}/write-ab.tsv", f"{OUT}/write-ab.tsv.tmp")
        rows = open(f"{OUT}/write-ab.tsv.tmp").read().splitlines()
        open(f"{OUT}/write-ab.tsv", "w").write("\n".join(rows[:-1]) + ("\n" if rows[:-1] else ""))
        os.remove(f"{OUT}/write-ab.tsv.tmp")
    for slot, arm in enumerate(order, 1):
        for attempt in range(3):
            while not quiet():
                time.sleep(10)
            tag = f"{workload}-c{clients}-s{slot}{arm}-{attempt}"
            if run_once(workload, clients, seconds, slot, arm, tag):
                break


def setup():
    psql_file(os.path.join(HERE, "pool.sql"))
    for w in ("w-a", "w-b", "w-c"):
        sh(["docker", "cp", os.path.join(HERE, f"{w}.sql"), f"{CONTAINER}:/tmp/{w}.sql"])
    for t in TABLES:
        psql(f"ALTER TABLE {t} SET (autovacuum_enabled = false)")
    print("setup done")


def teardown():
    psql("DELETE FROM order_refund_request WHERE amount_won = 1")
    psql("DELETE FROM payment_refund_operation WHERE amount_won = 1")
    psql("DROP TABLE IF EXISTS bench_pool")
    for t in TABLES:
        psql(f"ALTER TABLE {t} RESET (autovacuum_enabled)")
    arm_set("A")
    psql(f"VACUUM (ANALYZE) {', '.join(TABLES)}")
    print("teardown done")


if __name__ == "__main__":
    a = sys.argv[1:]
    if not a:
        sys.exit(__doc__)
    if a[0] == "setup":
        setup()
    elif a[0] == "teardown":
        teardown()
    elif a[0] == "run":
        opts = dict(zip(a[3::2], a[4::2]))
        run_cell(a[1], int(a[2]), int(opts.get("--seconds", 60)), opts.get("--order", "ABBAABBAAB"), int(opts.get("--warmup", 20)))
    else:
        sys.exit(__doc__)
