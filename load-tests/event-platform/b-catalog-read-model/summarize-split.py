#!/usr/bin/env python3
"""EXP-190(#1261) 검색 전용 JVM 분리와 요인 분리 run 표, 사전 등록 규칙 판정.

  summarize-split.py <variants.tsv> [<os-stats.tsv>]

입력: split-lib.sh 가 쌓은 줄. `w0-<n>\\t-\\t<쓰기 RESULT>`, `w1-<n>\\t-\\t<쓰기 RESULT>`, `v-<칸>-<n>\\t<검색 RESULT>\\t<쓰기 RESULT>\\t<clean 줄>`.
칸: SPLIT(판정 칸), REFRESH(refresh_interval 5s), TRANSLOG(translog.durability async), LATER(기본값으로 되돌린 뒤 워밍 3쌍 더), UNSPLIT(검색을 indexer-os 로).
판정(사전 등록): SPLIT 연속 3 run(첫 회차 포함) 모두 ① 검색 p95 <= 100 ms ② 검색 오류율 0, 쓰기 오류 0 ③ dropped <= 35 ④ 쓰기 p95 <= max(W0 중앙값 x 1.10, W0 최댓값).
요인 분리(사전 등록): E = SPLIT 쓰기 p95 중앙값 - W0 중앙값. 칸 X 가 "원인 후보" 이려면 E > 0, SPLIT 중앙값 - X 중앙값 >= 0.5 E, X 의 모든 run <= SPLIT 의 최솟값.
"""
import json
import re
import statistics
import sys
from collections import defaultdict


def result(cell):
    if not cell or "RESULT " not in cell:
        return None
    return json.loads(cell.split("RESULT ", 1)[1])


def main(path, os_path=None):
    w0, w1, runs = [], [], defaultdict(list)
    for line in open(path, encoding="utf-8"):
        f = line.rstrip("\n").split("\t")
        if f[0].startswith(("w0-", "w1-")) and len(f) > 2:
            r = result(f[2])
            if r:
                (w0 if f[0].startswith("w0-") else w1).append((f[0], r))
            continue
        m = re.match(r"v-([A-Z]+)-(\d+)$", f[0])
        if m and len(f) > 2:
            s, w = result(f[1]), result(f[2])
            if s and w:
                runs[m.group(1)].append((int(m.group(2)), s, w, f[3] if len(f) > 3 else ""))
    p95 = [r["write"]["p95"] for _, r in w0]
    if not p95:
        print("W0 run 0건: 판정 불가")
        return
    limit = max(statistics.median(p95) * 1.10, max(p95))
    print("## W0(검색 0건/s, 쓰기 100건/s, 후보 저장소 없음)")
    for name, r in w0:
        print("%s write p50=%s p95=%s p99=%s err=%s dropped=%s" % (name, r["write"]["p50"], r["write"]["p95"], r["write"]["p99"], r["write"]["err"], r["dropped"]))
    print("W0 p95 median=%.1f max=%.1f range/mean=%.3f -> write limit=%.1f ms\n" % (
        statistics.median(p95), max(p95), (max(p95) - min(p95)) / statistics.mean(p95), limit))
    if w1:
        print("## W1(검색 0건/s, 쓰기 100건/s, OpenSearch + indexer-os + search-os 가동)")
        for name, r in w1:
            print("%s write p50=%s p95=%s p99=%s err=%s dropped=%s" % (name, r["write"]["p50"], r["write"]["p95"], r["write"]["p99"], r["write"]["err"], r["dropped"]))
        print()
    print("| 칸 | run | 검색 p50 / p95 ms | 검색 오류율 | dropped | 쓰기 p50 / p95 ms | 쓰기 오류 | ①검색 ②오류 ③dropped ④쓰기 | throttle 줄 |")
    print("|---|---:|---|---:|---:|---|---:|---|---|")
    by_cell = {}
    for cell in ("SPLIT", "REFRESH", "TRANSLOG", "LATER", "UNSPLIT"):
        rows = sorted(runs.get(cell, []))
        w_p95 = []
        for n, s, w, clean in rows:
            se = s["search"]
            ok1 = se["p95"] is not None and se["p95"] <= 100
            ok2 = se["err_rate"] == 0 and w["write"]["err"] == 0
            ok3 = s["dropped"] <= 35
            ok4 = w["write"]["p95"] is not None and w["write"]["p95"] <= limit
            w_p95.append(w["write"]["p95"])
            thr = re.search(r"(THROTTLED|THROTTLE_OK)[^|]*", clean or "")
            print("| %s | %d | %s / %s | %s | %s | %s / %s | %s | %s %s %s %s | %s |" % (
                cell, n, se["p50"], se["p95"], se["err_rate"], s["dropped"], w["write"]["p50"], w["write"]["p95"], w["write"]["err"],
                "✓" if ok1 else "✗", "✓" if ok2 else "✗", "✓" if ok3 else "✗", "✓" if ok4 else "✗", (thr.group(0)[:60] if thr else "-")))
        by_cell[cell] = (rows, w_p95)
    print()
    rows, sp = by_cell["SPLIT"]
    if len(rows) >= 3:
        passed = all(
            s["search"]["p95"] is not None and s["search"]["p95"] <= 100 and s["search"]["err_rate"] == 0 and w["write"]["err"] == 0
            and s["dropped"] <= 35 and w["write"]["p95"] is not None and w["write"]["p95"] <= limit
            for _, s, w, _ in rows[:3])
        part = [("검색", all(s["search"]["p95"] <= 100 for _, s, _, _ in rows[:3])),
                ("오류 0", all(s["search"]["err_rate"] == 0 and w["write"]["err"] == 0 for _, s, w, _ in rows[:3])),
                ("dropped", all(s["dropped"] <= 35 for _, s, _, _ in rows[:3])),
                ("쓰기", all(w["write"]["p95"] <= limit for _, _, w, _ in rows[:3]))]
        print("SPLIT 판정(연속 3 run, 첫 회차 포함): %s | %s" % ("통과" if passed else "미통과", " ".join("%s %s" % (k, "✓" if v else "✗") for k, v in part)))
    else:
        print("SPLIT run %d건: 3 run 미충족, 판정 대신 상한 표기(0건/n 95%% 상한 3/n)" % len(rows))
        return
    e = statistics.median(sp) - statistics.median(p95)
    print("E = SPLIT 쓰기 p95 중앙값 %.1f - W0 중앙값 %.1f = %.1f ms (W0 대비 %.2f배)" % (statistics.median(sp), statistics.median(p95), e, statistics.median(sp) / statistics.median(p95)))
    print("SPLIT 첫 회차 대 나머지: 검색 p95 %s, 쓰기 p95 %s" % ([s["search"]["p95"] for _, s, _, _ in rows[:3]], sp[:3]))
    print("\n## 요인 분리(원인 후보 = E > 0, SPLIT 중앙값 - X 중앙값 >= 0.5 E, X 모든 run <= SPLIT 최솟값)")
    pools = {"W1": [r["write"]["p95"] for _, r in w1]}
    for cell in ("REFRESH", "TRANSLOG", "LATER", "UNSPLIT"):
        pools[cell] = by_cell[cell][1]
    for cell, vals in pools.items():
        if not vals:
            print("%s: run 0건(실행 0건)" % cell)
            continue
        drop = statistics.median(sp) - statistics.median(vals)
        cand = e > 0 and drop >= 0.5 * e and max(vals) <= min(sp)
        if cell == "W1":
            gap = statistics.median(vals) - statistics.median(p95)
            note = "검색 없이도 W0 대비 +%.1f ms(E 의 %.0f%%)" % (gap, 100 * gap / e if e > 0 else 0)
        else:
            note = "SPLIT 대비 %.1f ms 낮음(E 의 %.0f%%)" % (drop, 100 * drop / e if e > 0 else 0)
        print("%s: n=%d p95 %s 중앙값 %.1f, %s -> %s" % (cell, len(vals), vals, statistics.median(vals), note, "원인 후보" if (cand and cell != "W1") else "분리 안 됨" if cell != "W1" else "참고"))
    if os_path:
        print("\n## run 전후 OpenSearch 통계 차이(refresh 횟수, refresh 시간 ms, flush, merge, translog 연산, 색인 문서)")
        before = {}
        for line in open(os_path, encoding="utf-8"):
            f = line.rstrip("\n").split("\t")
            if len(f) < 9:
                continue
            nums = [int(x) if x not in ("null", "") else 0 for x in f[3:]]
            if f[1] == "before":
                before[f[0]] = nums
            elif f[0] in before:
                d = [a - b for a, b in zip(nums, before[f[0]])]
                print("%s refresh=%d refresh_ms=%d flush=%d merge=%d translog_ops=%d uncommitted=%d indexed=%d" % (f[0], d[0], d[1], d[2], d[3], d[4], d[5], d[6]))


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2] if len(sys.argv) > 2 else None)
