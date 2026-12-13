#!/usr/bin/env python3
"""EXP-190(#1259) 공정 대안 비교 run 표와 사전 등록 규칙 판정.

  summarize-variants.py <variants.tsv> [<clean.tsv>]

입력: variants-lib.sh 가 쌓은 줄. `w0-<n>\t-\t<쓰기 RESULT>` 와 `v-<후보>-<n>\t<검색 RESULT>\t<쓰기 RESULT>\t<clean 줄>`, `REPL ...`.
판정(사전 등록): 후보의 연속 3 run 모두 검색 p95 <= 100 ms, 검색 오류율 0, 쓰기 오류 0, dropped <= 1%(3,500건 중 35),
쓰기 p95 <= max(W0 p95 중앙값 x 1.10, W0 p95 최댓값).
"""
import json
import re
import statistics
import sys


def result(cell):
    if not cell or "RESULT " not in cell:
        return None
    return json.loads(cell.split("RESULT ", 1)[1])


def main(path):
    w0, runs, repl = [], {}, {}
    last = None
    for line in open(path, encoding="utf-8"):
        f = line.rstrip("\n").split("\t")
        if f[0].startswith("REPL ") and last:
            repl[last] = f[0]
            continue
        m = re.match(r"v-([A-Z]+)-(\d+)$", f[0])
        if f[0].startswith("w0-"):
            r = result(f[2] if len(f) > 2 else "")
            if r:
                w0.append((f[0], r))
        elif m and len(f) > 2:
            s, w = result(f[1]), result(f[2])
            if s and w:
                runs.setdefault(m.group(1), []).append((int(m.group(2)), s, w, f[3] if len(f) > 3 else ""))
                last = (m.group(1), int(m.group(2)))
    print("## W0(검색 0건/s, 쓰기 100건/s)")
    p95s = [r["write"]["p95"] for _, r in w0]
    for name, r in w0:
        print("%s write p50=%s p95=%s p99=%s err=%s dropped=%s" % (name, r["write"]["p50"], r["write"]["p95"],
                                                                 r["write"]["p99"], r["write"]["err"], r["dropped"]))
    base = max(statistics.median(p95s) * 1.10, max(p95s)) if p95s else float("inf")
    if p95s:
        print("W0 p95 median=%.1f max=%.1f range/mean=%.3f -> write limit=%.1f ms" % (
            statistics.median(p95s), max(p95s), (max(p95s) - min(p95s)) / statistics.mean(p95s), base))
    print()
    print("| 후보 | run | 검색 p50 / p95 ms | 검색 오류율 | dropped | 처리율 rps | 쓰기 p95 ms | 쓰기 오류 | 검색 | 오류·dropped | 쓰기 | THROTTLED |")
    print("|---|---:|---|---:|---:|---:|---:|---:|---|---|---|---|")
    verdict = {}
    for cand in sorted(runs):
        ok_all = []
        for n, s, w, clean in sorted(runs[cand]):
            se = s["search"]
            p95_ok = se["p95"] is not None and se["p95"] <= 100
            err_ok = se["err_rate"] == 0 and w["write"]["err"] == 0
            drop_ok = s["dropped"] <= 35
            w_ok = w["write"]["p95"] is not None and w["write"]["p95"] <= base
            ok_all.append(p95_ok and err_ok and drop_ok and w_ok)
            th = re.search(r"THROTTLED[^\n]*", clean)
            print("| %s | %d | %s / %s | %s | %s | %s | %s | %s | %s | %s | %s | %s |" % (
                cand, n, se["p50"], se["p95"], se["err_rate"], s["dropped"], se["rps"], w["write"]["p95"],
                w["write"]["err"], "✓" if p95_ok else "✗", "✓" if err_ok and drop_ok else "✗", "✓" if w_ok else "✗",
                "예" if th else "아니오"))
        verdict[cand] = (len(ok_all), all(ok_all) and len(ok_all) >= 3)
    print()
    for cand, (n, passed) in verdict.items():
        print("%s: run %d개, 연속 3회 통과=%s%s" % (cand, n, passed, ("  " + repl[(cand, 1)]) if (cand, 1) in repl else ""))
    for key, line in sorted(repl.items()):
        print("%s-%d %s" % (key[0], key[1], line))


if __name__ == "__main__":
    main(sys.argv[1])
