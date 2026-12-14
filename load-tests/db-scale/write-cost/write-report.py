#!/usr/bin/env python3
"""Aggregate $OUT/write-ab.tsv (one JSON object per line from write-ab.py) into per-cell A/B tables.

  write-report.py [tsv-path]

Per cell (workload, clients): median [min-max] of TPS, p95, WAL bytes per transaction, HOT ratio, and the paired TPS
comparison (slots 1+2, 3+4, ... are adjacent pairs; a pair counts when both runs are `ok`).
"""
import os as _os
import sys as _sys
_sys.path.insert(0, _os.path.join(_os.path.dirname(_os.path.abspath(__file__)), '../../lib'))
import atlas_local  # noqa: E402
import json
import os
import statistics
import sys

path = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.environ.get("OUT") or atlas_local.path("out", "scale-run"), "write-ab.tsv")
rows = [json.loads(l) for l in open(path) if l.strip()]
cells = {}
for r in rows:
    cells.setdefault((r["workload"], r["clients"]), []).append(r)


def fmt(values, digits=1):
    return f"{statistics.median(values):.{digits}f} [{min(values):.{digits}f}-{max(values):.{digits}f}]" if values else "-"


for (workload, clients), rs in sorted(cells.items()):
    ok = [r for r in rs if r["status"] == "ok"]
    print(f"## {workload} c={clients}: ok {len(ok)} / total {len(rs)} (discarded {len(rs) - len(ok)})")
    med = {}
    for arm in ("A", "B"):
        a = [r for r in ok if r["arm"] == arm]
        tx = [r["txns"] for r in a]
        wal = [r["wal_lsn_bytes"] / max(r["txns"], 1) for r in a]
        hot = {}
        for t in ("payment_refund_operation", "order_refund_request"):
            hot[t] = [100.0 * r[f"{t}.hot"] / r[f"{t}.upd"] for r in a if r[f"{t}.upd"]]
        med[arm] = {"tps": statistics.median([r["tps"] for r in a]) if a else float("nan"),
                    "p95": statistics.median([r["p95_ms"] for r in a]) if a else float("nan"),
                    "wal": statistics.median(wal) if a else float("nan")}
        idx, idx0 = {}, {}
        for r in a:
            for k, v in r.get("idx_start_bytes", {}).items():
                idx0.setdefault(k, []).append(v)
            for k, v in r["idx_bytes"].items():
                idx.setdefault(k, []).append(v)
        print(f"- arm {arm} n={len(a)}: TPS {fmt([r['tps'] for r in a])}; p95 ms {fmt([r['p95_ms'] for r in a], 2)}; "
              f"avg ms {fmt([r['lat_avg_ms'] for r in a], 2)}; WAL B/tx {fmt(wal, 0)}; FPI/tx "
              f"{fmt([r['wal_fpi'] / max(r['txns'], 1) for r in a], 3)}; txns {fmt(tx, 0)}")
        print("  HOT% " + "; ".join(f"{t} {fmt(v)}" for t, v in hot.items()) + "; idx bytes after run "
              + "; ".join(f"{k} {fmt(v, 0)}" for k, v in sorted(idx.items()))
              + "; idx bytes at run start " + "; ".join(f"{k} {fmt(v, 0)}" for k, v in sorted(idx0.items())))
    by_slot = {}
    for r in ok:
        by_slot.setdefault(r["slot"], r)
    pairs = lower = 0
    for s in (1, 3, 5, 7, 9):
        x, y = by_slot.get(s), by_slot.get(s + 1)
        if x and y:
            a = x if x["arm"] == "A" else y
            b = y if x["arm"] == "A" else x
            if a["arm"] != b["arm"]:
                pairs += 1
                lower += a["tps"] < b["tps"]
    if med["B"]["tps"] == med["B"]["tps"] and med["A"]["tps"] == med["A"]["tps"]:
        print(f"- TPS A/B {med['A']['tps'] / med['B']['tps']:.4f}; p95 A/B {med['A']['p95'] / med['B']['p95']:.3f}; "
              f"WAL/tx A/B {med['A']['wal'] / med['B']['wal']:.4f}; pairs with A<B: {lower}/{pairs}")
    print()
