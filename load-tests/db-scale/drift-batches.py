#!/usr/bin/env python3
"""Alternative A2 for the drift scan: run the three UNION ALL branches as key-range batches instead of one statement.

  drift-batches.py <label> [--batch 100000] [--mode warm|cold]

The branch texts come from the repository constants of ReconciliationFindingRepository, each
with their key-range predicate: refund_id (branch 1), attempt_id (branch 2), journal_id (branch 3). Range bounds come from
`OFFSET batch-1` probes on the primary-key index, and the probe time is counted in the total. Every batch runs under
EXPLAIN (ANALYZE, BUFFERS); the script prints per-branch batch count, total ms, max single-statement ms, buffers, and the
number of drifts found (must equal the single-statement scan).

warm: one discarded pass, then the timed pass. cold: container restart + page-cache drop before the single timed pass.
Env as in measure.py (DB_CONTAINER, DB_USER, DB_NAME, OUT, REPO).
"""
import json
import os
import sys

import measure as m

NIL = "00000000-0000-0000-0000-000000000000"
MAX = "ffffffff-ffff-ffff-ffff-ffffffffffff"


def branches():
    return [m.java_block(m.DRIFT_REPO, anchor) for anchor in m.DRIFT_BRANCHES]  # each ends with "key > ? AND key <= ?"


def run_branch(part, table, key, alias, batch, timeout=300):
    total_ms = max_ms = 0.0
    hit = read = rows = n = 0
    last = NIL
    while True:
        probe_sql = f"SELECT {key} FROM {table} WHERE {key} > '{last}' ORDER BY {key} OFFSET {batch - 1} LIMIT 1"
        probe = m.explain(probe_sql, timeout)
        total_ms += probe[0]["Execution Time"]
        st = m.stats(probe)
        hit += st["hit"]
        read += st["read"]
        upper = m.one(probe_sql) or MAX  # EXPLAIN does not return rows, so the bound comes from a second plain run
        sql = m.fill(part, f"'{last}'", f"'{upper}'")
        plan = m.explain(sql, timeout)
        s = m.stats(plan)
        total_ms += s["exec_ms"]
        max_ms = max(max_ms, s["exec_ms"])
        hit += s["hit"]
        read += s["read"]
        rows += int(s["rows"])
        n += 1
        if upper == MAX:
            return n, total_ms, max_ms, hit, read, rows
        last = upper


def one_pass(batch):
    p1, p2, p3 = branches()
    out = []
    for name, part, table, key, alias in (("refund", p1, "order_refund_request", "refund_id", "r"),
                                          ("attempt", p2, "payment_attempt", "attempt_id", "a"),
                                          ("journal", p3, "settlement_journal", "journal_id", "j")):
        out.append((name, *run_branch(part, table, key, alias, batch)))
    return out


if __name__ == "__main__":
    label = sys.argv[1]
    opts = dict(zip(sys.argv[2::2], sys.argv[3::2]))
    batch = int(opts.get("--batch", 100000))
    mode = opts.get("--mode", "warm")
    if mode == "warm":
        if opts.get("--discard", "1") == "1":
            one_pass(batch)  # discarded
    else:
        m.cold_cycle()
    res = one_pass(batch)
    rec = {"label": label, "mode": mode, "batch": batch, "total_ms": sum(r[2] for r in res),
           "max_single_ms": max(r[3] for r in res), "drifts": sum(r[6] for r in res),
           "hit": sum(r[4] for r in res), "read": sum(r[5] for r in res),
           "branches": [dict(zip(("name", "batches", "total_ms", "max_ms", "hit", "read", "drifts"), r)) for r in res]}
    os.makedirs(f"{m.OUT}/drift", exist_ok=True)
    with open(f"{m.OUT}/drift/batches.jsonl", "a") as f:
        f.write(json.dumps(rec) + "\n")
    print(json.dumps(rec))
