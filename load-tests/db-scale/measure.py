#!/usr/bin/env python3
"""Warm and cold EXPLAIN (ANALYZE, BUFFERS) harness for the four fixed hot-table queries and the drift scan.

  measure.py <scale-tag> warm [--only Q1,Q2,Q3,Q4,D] [--repeat 5]
  measure.py <scale-tag> cold [--only ...] [--samples 5]
  measure.py <scale-tag> report

Statements are not copied: every SQL text block is extracted from the repository sources by method name (Q2, Q3, Q4)
or constant name (D), and `?` placeholders are replaced with literals. Q1 is JPQL in the repository, so its SQL is the
tuple-comparison form it generates. Raw plan JSON goes to $OUT/<scale-tag>/<mode>/<case>.<n>.json and one TSV row per
execution to $OUT/<scale-tag>/runs.tsv (both outside the repository).

warm: one discarded warm-up, then --repeat executions in one cache-hot state.
cold: per sample, restart the postgres container, drop the VM page cache, open a new connection and run the case once.
      A sample whose plan shows no shared read is discarded and retried (not cold).

Env: DB_CONTAINER (atlas-scale-pg), DB_USER, DB_NAME, OUT ($ATLAS_LOCAL/out/scale-run), REPO (checkout root), COLD_TIMEOUT_S (600).
"""
import os as _os
import sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), '../lib'))
import atlas_local  # noqa: E402
import json
import os
import re
import statistics
import subprocess
import sys
import time

CONTAINER = os.environ.get("DB_CONTAINER", "atlas-scale-pg")
USER = os.environ.get("DB_USER", "atlas")
DB = os.environ.get("DB_NAME", "atlas")
OUT = os.environ.get("OUT") or atlas_local.path("out", "scale-run")
REPO = os.environ.get("REPO", os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..")))

ORDER_REPO = "atlas-order/src/main/java/com/atlas/order/repository/OrderRefundRepository.java"
PAYMENT_REPO = "atlas-payment/src/main/java/com/atlas/payment/repository/PaymentRefundRepository.java"
DRIFT_REPO = "atlas-application/src/main/java/com/atlas/application/repository/ReconciliationFindingRepository.java"


def java_block(path, anchor):
    """First Java text block after `anchor` (a method signature fragment or a constant name)."""
    text = open(os.path.join(REPO, path), encoding="utf-8").read()
    start = text.index(anchor)
    open_at = text.index('"""', start) + 3
    close_at = text.index('"""', open_at)
    return " ".join(text[open_at:close_at].split())


DRIFT_BRANCHES = ("REFUND_JOURNAL_MISMATCH =", "CAPTURE_WITHOUT_JOURNAL =", "JOURNAL_WITHOUT_ATTEMPT =")


def single_drift_statement():
    """The pre-batching drift scan (one UNION ALL statement): the three repository branches without their key-range predicate.
    Measured at the commit before batching, the repository held this text as DRIFT_QUERY; it is the same statement."""
    try:
        java_block(DRIFT_REPO, DRIFT_BRANCHES[0])
    except ValueError:  # before batching the repository held one constant
        return java_block(DRIFT_REPO, "DRIFT_QUERY =")
    parts = [re.sub(r"\s+AND \w\.\w+ > \? AND \w\.\w+ <= \?\s*$", "", java_block(DRIFT_REPO, a)) for a in DRIFT_BRANCHES]
    return " UNION ALL ".join(parts)


def fill(sql, *literals):
    parts = sql.split("?")
    if len(parts) - 1 != len(literals):
        raise ValueError(f"{len(parts) - 1} placeholders, {len(literals)} literals: {sql[:80]}")
    out = parts[0]
    for lit, rest in zip(literals, parts[1:]):
        out += str(lit) + rest
    return out


def psql(sql, flags=("-At",), container_input=None):
    cmd = ["docker", "exec", "-i", CONTAINER, "psql", "-U", USER, "-d", DB, "-X", "-v", "ON_ERROR_STOP=1", *flags, "-c", sql]
    p = subprocess.run(cmd, capture_output=True, text=True)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.strip()[:400])
    return p.stdout.strip()


def one(sql):
    return psql(sql).split("\n")[0]


def explain(sql, timeout_s):
    out = psql(f"SET statement_timeout='{timeout_s}s'; EXPLAIN (ANALYZE, BUFFERS, SETTINGS, FORMAT JSON) {sql}")
    return json.loads(out[out.index("["):])


def walk(node, acc):
    acc.append(node)
    for child in node.get("Plans", []):
        walk(child, acc)
    return acc


def stats(plan):
    root = plan[0]["Plan"]
    io_read = sum(v for k, v in root.items() if k.endswith("I/O Read Time"))
    nodes = walk(root, [])
    scans = [f"{n['Node Type']}[{n.get('Index Name') or n.get('Relation Name')}]" for n in nodes if "Scan" in n["Node Type"]]
    return {
        "exec_ms": plan[0]["Execution Time"], "plan_ms": plan[0]["Planning Time"],
        "hit": root.get("Shared Hit Blocks", 0), "read": root.get("Shared Read Blocks", 0),
        "io_read_ms": io_read, "rows": root.get("Actual Rows", 0),
        "temp_written": root.get("Temp Written Blocks", 0), "scans": " > ".join(scans[:6]),
    }


def vm_load1():
    out = subprocess.run(["colima", "ssh", "--", "cat", "/proc/loadavg"], capture_output=True, text=True).stdout
    return out.split()[0] if out else "?"


def host_load1():
    return f"{os.getloadavg()[0]:.2f}"


def aiops_running():
    out = subprocess.run(["docker", "ps", "--format", "{{.Names}}"], capture_output=True, text=True).stdout
    return sum(1 for n in out.split() if n.startswith("aiops-"))


def cases():
    """case id -> sql. Parameter values come from the live data, the same way for every scale."""
    whale = one("SELECT seed.uid('seller', 1)")
    n_whale = int(one(f"SELECT count(*) FROM purchase_order WHERE seller_id = '{whale}'"))
    out = {}
    for label, rank in (("r100", 100), ("r1000", 1000), ("r10000", 10000), ("mid", n_whale // 2)):
        cur = one(f"SELECT created_at || '|' || order_id FROM purchase_order WHERE seller_id = '{whale}' "
                  f"ORDER BY created_at DESC, order_id DESC OFFSET {rank} LIMIT 1")
        c, o = cur.split("|")
        out[f"Q1-{label}"] = (f"SELECT * FROM purchase_order WHERE seller_id = '{whale}' "
                              f"AND (created_at, order_id) < ('{c}', '{o}') ORDER BY created_at DESC, order_id DESC LIMIT 11")
    out["Q2-list100"] = fill(java_block(ORDER_REPO, "findPendingClaimCompensations(int limit)"), 100)
    sweep = java_block(PAYMENT_REPO, "listPendingForProviderReconciliation(UUID afterOperationId, int limit)")
    for lim in (100, 500):
        out[f"Q3-lim{lim}"] = fill(sweep, "NULL::uuid", "NULL::uuid", lim)
    count = java_block(ORDER_REPO, "countClaimRejectedByPaymentStatus(String paymentStatus)")
    for status in ("PENDING", "UNKNOWN", "FAILED"):
        out[f"Q4-count-{status}"] = fill(count, f"'{status}'")
    out["Q4-count-COMPLETED"] = fill(count, "'COMPLETED'")  # reference only: the gauge does not read it
    out["Q4-oldest"] = java_block(ORDER_REPO, "oldestClaimRejectedPendingAt()")
    out["D-drift"] = single_drift_statement()
    return out


def selected(all_cases, only):
    if not only:
        return list(all_cases)
    prefixes = only.split(",")
    return [c for c in all_cases if any(c == p or c.startswith(p + "-") for p in prefixes)]


def record(tag, mode, case, rep, st, gate):
    os.makedirs(f"{OUT}/{tag}", exist_ok=True)
    path = f"{OUT}/{tag}/runs.tsv"
    row = [tag, mode, case, str(rep), f"{st['exec_ms']:.3f}", f"{st['plan_ms']:.3f}", str(st["hit"]), str(st["read"]),
           f"{st['io_read_ms']:.3f}", str(st["rows"]), str(st["temp_written"]), st["scans"],
           gate["vm0"], gate["vm1"], gate["host0"], gate["host1"], str(gate["aiops"])]
    with open(path, "a") as f:
        f.write("\t".join(row) + "\n")


def run_warm(tag, only, repeat):
    all_cases = cases()
    for case in selected(all_cases, only):
        sql = all_cases[case]
        timeout = 600 if case.startswith("D") else 300
        gate = {"vm0": vm_load1(), "host0": host_load1(), "aiops": aiops_running()}
        explain(sql, timeout)  # warm-up, discarded
        plans = [explain(sql, timeout) for _ in range(repeat)]
        gate.update(vm1=vm_load1(), host1=host_load1())
        for i, plan in enumerate(plans):
            os.makedirs(f"{OUT}/{tag}/warm", exist_ok=True)
            json.dump(plan, open(f"{OUT}/{tag}/warm/{case}.{i}.json", "w"))
            record(tag, "warm", case, i, stats(plan), gate)
        med = statistics.median(stats(p)["exec_ms"] for p in plans)
        s0 = stats(plans[0])
        print(f"warm {case}: median {med:.2f} ms, hit {s0['hit']}, read {s0['read']}, rows {s0['rows']}", flush=True)


def wait_ready():
    for _ in range(120):
        r = subprocess.run(["docker", "exec", CONTAINER, "pg_isready", "-U", USER, "-d", DB], capture_output=True, text=True)
        if r.returncode == 0:
            try:
                psql("SELECT 1")
                return
            except RuntimeError:
                pass
        time.sleep(1)
    raise RuntimeError("postgres did not come back")


def cold_cycle():
    subprocess.run(["docker", "restart", "-t", "120", CONTAINER], check=True, capture_output=True)
    wait_ready()
    subprocess.run(["colima", "ssh", "--", "sudo", "sh", "-c", "sync; echo 3 > /proc/sys/vm/drop_caches"], check=True, capture_output=True)


def run_cold(tag, only, samples):
    all_cases = cases()
    for case in selected(all_cases, only):
        sql = all_cases[case]
        timeout = int(os.environ.get("COLD_TIMEOUT_S", "600"))
        done, attempts = 0, 0
        while done < samples and attempts < samples * 3:
            attempts += 1
            gate = {"vm0": vm_load1(), "host0": host_load1(), "aiops": aiops_running()}
            cold_cycle()
            plan = explain(sql, timeout)
            gate.update(vm1=vm_load1(), host1=host_load1())
            st = stats(plan)
            if st["read"] == 0:
                print(f"cold {case}: sample discarded (no shared read)", flush=True)
                continue
            os.makedirs(f"{OUT}/{tag}/cold", exist_ok=True)
            json.dump(plan, open(f"{OUT}/{tag}/cold/{case}.{done}.json", "w"))
            record(tag, "cold", case, done, st, gate)
            done += 1
            print(f"cold {case} #{done}: {st['exec_ms']:.2f} ms, hit {st['hit']}, read {st['read']}, io_read {st['io_read_ms']:.2f} ms", flush=True)


def report(tag):
    rows = [l.rstrip("\n").split("\t") for l in open(f"{OUT}/{tag}/runs.tsv")]
    groups = {}
    for r in rows:
        groups.setdefault((r[1], r[2]), []).append(r)
    print("mode\tcase\tn\texec_ms_median\texec_min\texec_max\tplan_ms\thit\tread\tio_read_ms_median\trows")
    for (mode, case), rs in sorted(groups.items(), key=lambda kv: (kv[0][1], kv[0][0])):
        ex = [float(r[4]) for r in rs]
        mid = sorted(range(len(rs)), key=lambda i: ex[i])[len(rs) // 2]
        print("\t".join([mode, case, str(len(rs)), f"{statistics.median(ex):.2f}", f"{min(ex):.2f}", f"{max(ex):.2f}",
                         f"{statistics.median(float(r[5]) for r in rs):.2f}", rs[mid][6], rs[mid][7],
                         f"{statistics.median(float(r[8]) for r in rs):.2f}", rs[mid][9]]))


if __name__ == "__main__":
    args = sys.argv[1:]
    if len(args) < 2:
        sys.exit(__doc__)
    tag, mode = args[0], args[1]
    opts = dict(zip(args[2::2], args[3::2]))
    only = opts.get("--only")
    if mode == "warm":
        run_warm(tag, only, int(opts.get("--repeat", 5)))
    elif mode == "cold":
        run_cold(tag, only, int(opts.get("--samples", 5)))
    elif mode == "report":
        report(tag)
    else:
        sys.exit(__doc__)
