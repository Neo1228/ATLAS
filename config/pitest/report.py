#!/usr/bin/env python3
"""PIT mutations.xml을 클래스·메서드별 점수와 생존 mutant 목록으로 요약한다.

usage: report.py <mutations.xml> [--methods] [--survivors] [--method-filter 정규식] [--min 점수]
--min: 필터를 적용한 전체 점수가 이 값(%) 미만이면 종료 코드 1
score = (KILLED + TIMED_OUT + MEMORY_ERROR) / (위 + SURVIVED + NO_COVERAGE). NON_VIABLE과 RUN_ERROR는 분모에서 뺀다.
"""
import argparse
import re
import sys
import xml.etree.ElementTree as ET
from collections import defaultdict

DETECTED = {"KILLED", "TIMED_OUT", "MEMORY_ERROR"}
COUNTED = DETECTED | {"SURVIVED", "NO_COVERAGE"}


def score(rows):
    det = sum(1 for r in rows if r["status"] in DETECTED)
    tot = sum(1 for r in rows if r["status"] in COUNTED)
    return det, tot, (100.0 * det / tot if tot else float("nan"))


def load(path):
    rows = []
    for m in ET.parse(path).getroot().iter("mutation"):
        rows.append({
            "status": m.get("status"),
            "cls": m.findtext("mutatedClass").split("$")[0].rsplit(".", 1)[-1],
            "method": m.findtext("mutatedMethod"),
            "line": int(m.findtext("lineNumber")),
            "mutator": m.findtext("mutator").rsplit(".", 1)[-1],
            "desc": m.findtext("description"),
        })
    return rows


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("xml")
    ap.add_argument("--methods", action="store_true")
    ap.add_argument("--survivors", action="store_true")
    ap.add_argument("--method-filter")
    ap.add_argument("--min", type=float)
    a = ap.parse_args()
    rows = load(a.xml)
    if a.method_filter:
        rows = [r for r in rows if re.search(a.method_filter, r["method"])]
    by_cls = defaultdict(list)
    for r in rows:
        by_cls[r["cls"]].append(r)
    print(f"{'class':44} {'total':>5} {'kill':>5} {'time':>4} {'surv':>5} {'nocov':>5} {'nonv':>4} {'score%':>7}")
    for cls, rs in sorted(by_cls.items()):
        c = defaultdict(int)
        for r in rs:
            c[r["status"]] += 1
        d, t, s = score(rs)
        print(f"{cls:44} {len(rs):5} {c['KILLED']:5} {c['TIMED_OUT']:4} {c['SURVIVED']:5} {c['NO_COVERAGE']:5} "
              f"{c['NON_VIABLE']:4} {s:7.1f}")
        if a.methods:
            by_m = defaultdict(list)
            for r in rs:
                by_m[r["method"]].append(r)
            for m, ms in sorted(by_m.items()):
                dm, tm, sm = score(ms)
                print(f"    {m:40} {tm:5} detected {dm:3} score {sm:6.1f}")
    if a.survivors:
        print("\nsurvivors (SURVIVED / NO_COVERAGE):")
        for r in sorted(rows, key=lambda r: (r["cls"], r["line"])):
            if r["status"] in ("SURVIVED", "NO_COVERAGE"):
                print(f"{r['cls']}:{r['line']} {r['status']} {r['method']} [{r['mutator']}] {r['desc']}")
    if a.min is not None:
        _, _, total = score(rows)
        if not total >= a.min:
            print(f"FAIL: mutation score {total:.1f}% < minimum {a.min:.1f}%", file=sys.stderr)
            return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
