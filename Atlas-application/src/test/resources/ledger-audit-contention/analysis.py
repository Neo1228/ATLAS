#!/usr/bin/env python3
"""EXP-228: 시행 쌍을 단위로 다시 뽑는다. 불완전한 회차를 조용히 제외하지 않는다."""
import argparse
import bisect
import csv
import hashlib
import itertools
import json
import math
import random
import sys
from collections import Counter, defaultdict
from html import escape
from pathlib import Path

SECOND = 1_000_000_000
SIZES = (22000, 222000, 1000000)
NODES = (1, 2, 4)
KINDS = ("capture", "refund")
WINDOWS = ("during", "after", "fixed", "whole")
MINIMUM = 1000
ROUNDS = 10_000
ORACLE = Path(__file__).with_name("expected-vectors.json")


def require(value, reason):
    if not value:
        raise ValueError(reason)


def unique(items):
    out = {}
    for key, value in items:
        require(key not in out, f"중복 필드: {key}")
        out[key] = value
    return out


def decode(text):
    return json.loads(text, object_pairs_hook=unique)


def load(path):
    return decode(path.read_text(encoding="utf-8"))


def csv_file(path, header, rows):
    with path.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.writer(handle, lineterminator="\n")
        writer.writerow(header.split(","))
        writer.writerows(rows)


def vector_oracle(path=ORACLE):
    vectors = defaultdict(dict)
    fixture = load(path)
    require(isinstance(fixture, dict), "정답 형식 오류")
    require("clean" in fixture and "committed" in fixture, "대조군 정답 누락")
    for name, rows in fixture.items():
        require(isinstance(rows, list), name)
        for row in rows:
            require(isinstance(row, dict) and set(row) == {"check", "violations", "reason"}, name)
            check, count, reason = row["check"], row["violations"], row["reason"]
            require(isinstance(check, str) and check.strip() and check not in vectors[name], name)
            require(type(count) is int and 0 <= count < 2**63 and isinstance(reason, str) and reason.strip(), name)
            vectors[name][check] = count
    names = list(vectors["clean"])
    require(len(names) == 18 and sum(vectors["clean"].values()) == 0, "정상 정답 오류")
    require(set(vectors) == {"clean", "committed", *names}, "주입 사례 누락")
    for case, vector in vectors.items():
        require(list(vector) == names, f"검사 누락 또는 순서 변경: {case}")
        if case in names:
            require(vector[case] > 0, f"주입 누락: {case}")
    require(vectors["committed"][names[4]] == sum(vectors["committed"].values()) == 1,
            "커밋한 의미 오류의 정답 불일치")
    return vectors


def quantile(values, q):
    require(bool(values) and 0 < q <= 1, "분위수 표본 부족")
    return sorted(values)[math.ceil(len(values) * q) - 1]


class PairSample:
    """중복 복원추출 시 전체 표본을 매번 복사하지 않고 누적 빈도로 순위를 찾는다."""

    def __init__(self, groups):
        self.groups = [sorted(g) for g in groups]
        self.values = sorted(set(itertools.chain.from_iterable(groups)))
        self.total = sum(map(len, groups))
        require(self.values and self.values[0] > 0, "지연 표본 오류")

    def p99(self, weights):
        total = sum(len(self.groups[i]) * n for i, n in weights)
        require(total > 0, "복원추출된 시행 쌍의 유효 표본 부족")
        rank = (99 * total + 99) // 100
        lo, hi = 0, len(self.values) - 1
        while lo < hi:
            mid = (lo + hi) // 2
            count = sum(bisect.bisect_right(self.groups[i], self.values[mid]) * n for i, n in weights)
            if count < rank:
                lo = mid + 1
            else:
                hi = mid
        return self.values[lo]


def compare(left, right, seed, rounds=ROUNDS, minimum=MINIMUM):
    require(len(left) == len(right) and len(left) >= 6, "독립 시행 쌍 부족")
    if min(sum(map(len, left)), sum(map(len, right))) < minimum or not all(left) or not all(right):
        return ("불충분", "", "", "", "", "")
    a, b = PairSample(left), PairSample(right)
    n = len(left)
    original = tuple((i, 1) for i in range(n))
    base, candidate = a.p99(original), b.p99(original)
    rng, memo, draws = random.Random(seed), {}, []
    for _ in range(rounds):
        weights = tuple(sorted(Counter(rng.choices(range(n), k=n)).items()))
        if weights not in memo:
            base_draw = a.p99(weights)
            memo[weights] = 100 * (b.p99(weights) - base_draw) / base_draw
        draws.append(memo[weights])
    lower, upper = quantile(draws, .025), quantile(draws, .975)
    decision = "간섭" if lower > 10 else ("통과 후보" if upper <= 10 else "불확실")
    return decision, base, candidate, 100 * (candidate - base) / base, lower, upper


def events(path, runs):
    result = defaultdict(list)
    for line in path.read_text(encoding="utf-8").splitlines():
        row = decode(line)
        require(row["run"] in runs, "미등록 시행")
        result[row["run"]].append(row)
    return result


def validate(directory, seed, oracle):
    info = load(directory / "manifest.json")
    require(info["mode"] == directory.name and info["complete"] and info["seed"] == seed, "미완료 또는 seed 불일치")
    require(info["runs"], "시행 없음")
    expected_hash = hashlib.sha256(ORACLE.read_bytes()).hexdigest()
    require(info["oracle"] == expected_hash, "정답 파일 변경")
    records = unique((r["name"], r) for r in info["runs"])
    digests = unique((name, sha) for sha, name in
                     (line.split("  ") for line in (directory / "inputs.sha256").read_text().splitlines()))
    require(digests == {key: r["dataset"]["inputDigest"] for key, r in records.items()}, "입력 해시 누락")
    audit = events(directory / "audit.jsonl", records)
    csv_vectors = defaultdict(dict)
    with (directory / "vectors.csv").open(encoding="utf-8") as handle:
        for row in csv.DictReader(handle):
            key = (row["run"], int(row["node"]), int(row["round"]))
            require(row["check"] not in csv_vectors[key], "게이지 중복")
            csv_vectors[key][row["check"]] = int(row["violations"])
    seen, queries = set(), []
    for name, batch in audit.items():
        for event in batch:
            if event["type"] == "paused":
                require(directory.name == "recovery", "예기치 않은 종료 장벽")
                continue
            key = (name, event["node"], event["round"])
            require(key not in seen, f"회차 중복: {key}")
            seen.add(key)
            value = event["vector"]
            require(csv_vectors.get(key, {}) == value, f"수집 결과 불일치: {key}")
            if not event["failed"]:
                require(event["stable"] and event["generation"] > 0, "게시 중인 결과")
                require(list(value) == list(oracle["clean"]), f"항목·순서 불일치: {key}")
                require(value in (oracle["clean"], oracle["committed"]) and event["last"] > 0, f"정답 오류: {key}")
                require(len(event["queries"]) == 18, f"질의 수 오류: {key}")
            end = event["start"]
            for i, query in enumerate(event["queries"], 1):
                require(query["ordinal"] == i and end <= query["start"] <= query["end"] <= event["end"],
                        f"질의 순서 오류: {key}")
                if not event["failed"]:
                    require(query["state"] == "00000", "취소된 질의의 성공 표시")
                queries.append((*key, i, query["state"], query["start"] - event["zero"],
                                query["end"] - query["start"], event["acquire"]))
                end = query["end"]
    require(set(csv_vectors) <= seen, "회차 없는 벡터")
    csv_file(directory / "queries.csv", "run,node,round,ordinal,state,start_ns,duration_ns,acquire_ns", queries)
    return info, records, audit, events(directory / "transactions.jsonl", records)


def measured(run, rows):
    expected = set(range(run["warm"], run["jobs"]))
    tx = [r for r in rows if r["seq"] >= run["warm"]]
    require(len(tx) == len(expected) and {r["seq"] for r in tx} == expected, f'거래 중복 또는 누락: {run["name"]}')
    for row in tx:
        require(row["kind"] == KINDS[row["seq"] % 2] and row["node"] == row["seq"] // 2 % run["count"],
                "거래 종류 또는 배정 불일치")
        require(not row["error"] and row["commits"] == 1 and
                row["due"] <= row["admitted"] <= row["start"] <= row["commit"] <= row["response"],
                f'기한·확정 경계 불일치: {run["name"]}')
        require(row["response"] - row["zero"] <= run["cutoff"] - run["zero"], "추적 기한 초과")
        row["offset"] = row["due"] - row["zero"]
        row["latency"] = row["commit"] - row["due"]
    return tx


def overlap(results, nodes):
    require(len(results) == nodes and {e["node"] for e in results} == set(range(nodes)), "노드별 점검 누락")
    begin, finish, duration = [], [], []
    for row in results:
        require(not row["failed"] and not any(row["vector"].values()), "점검 실패 또는 오탐")
        begin.append(row["queries"][0]["start"] - row["zero"])
        finish.append(row["end"] - row["zero"])
        duration.append(row["end"] - row["start"])
    require(max(begin) - min(begin) <= 50_000_000 and max(begin) < min(finish), "실제 동시 실행 불충분")
    require(max(finish) <= 60 * SECOND, "점검 기한 초과")
    require(max(finish) + 15 * SECOND <= 60 * SECOND, "직후 구간 부족")
    return min(begin), max(finish), max(duration), list(zip(begin, finish))


def windows(first, last):
    return {"during": (first, last), "after": (last, last + 15 * SECOND),
            "fixed": (0, 15 * SECOND), "whole": (-5 * SECOND, 60 * SECOND)}


def row_windows(tx, bounds):
    return {(kind, phase): [row["latency"] for row in tx if row["kind"] == kind and start <= row["offset"] < end]
            for kind in KINDS for phase, (start, end) in bounds.items()}


def timeline(path, records, audit, transactions):
    height = 45 + len(records) * 30
    body = [f'<svg xmlns="http://www.w3.org/2000/svg" width="1150" height="{height}">',
            '<rect width="100%" height="100%" fill="white"/>',
            '<text x="10" y="18">시행 · 거래 도착(회색) · 확정(녹색) · 점검(주황색) · 실패(빨간색)</text>']
    for row, (key, run) in enumerate(records.items()):
        y = 40 + 30 * row
        body.append(f'<text x="10" y="{y}" font-size="11">{escape(key)}</text>')
        points = defaultdict(int)
        for event in transactions[key]:
            if event["seq"] < run["warm"]:
                continue
            for field in ("due", "commit"):
                if event.get(field):
                    points[field, (event[field] - event["zero"]) // 100_000_000] += 1
        for (kind, idx), count in points.items():
            x, top = 310 + idx, y - 9 if kind == "due" else y
            if 215 < x < 1145:
                color = "#94a3b8" if kind == "due" else "#0f766e"
                body.append(f'<rect x="{x}" y="{top}" width="1" height="{min(8, count)}" fill="{color}"/>')
        for event in audit[key]:
            if event["type"] != "audit" or not event["zero"]:
                continue
            x = 310 + (event["start"] - event["zero"]) / 100_000_000
            length = max(1, (event["end"] - event["start"]) / 100_000_000)
            color = "#be123c" if event["failed"] else "#f97316"
            body.append(f'<rect x="{x:.2f}" y="{y+event["node"]*2}" width="{length:.2f}" height="2" fill="{color}"/>')
    body.append("</svg>")
    path.write_text("\n".join(body), encoding="utf-8")


def matrix(directory, info, records, audits, tx, seed):
    require(info["clean"] and info["rate"] > 0, "깨끗한 단일 커밋 또는 도착률 누락")
    stats = load(directory / "db-before-after.json")
    require(set(stats) == set(records), "DB 통계 누락")
    for key, run in records.items():
        require(run["verified"] and run["db"]["full"], f"미확정 거래 또는 자원 부족: {key}")
        before, after = stats[key]["before"], stats[key]["after"]
        require(before["reset"] == after["reset"], "통계 초기화")
    rows, differences, overlaps, contention, conclusions = [], [], [], [], []
    for size, count in itertools.product(SIZES, NODES):
        cell = f"{size}-{count}"
        require(any(r["cell"] == cell and r["arm"] == "pilot" for r in records.values()), "예비 시험 누락")
        aa = []
        for arm in ("raw", "probed"):
            values = [r["response"] - r["due"] for r in tx[f"{cell}-{arm}"]
                      if r["seq"] >= records[f"{cell}-{arm}"]["warm"]]
            aa.append(quantile(values, .99))
        overhead = 100 * (aa[1] - aa[0]) / aa[0]
        pairs = info["pairs-" + cell]
        require(pairs in (6, 12, 18, 24), "시행 쌍 부족")
        sample = defaultdict(lambda: [[] for _ in range(pairs)])
        slowest = []
        for pair, repeat in itertools.product(range(1, pairs + 1), range(1, 5)):
            names = [f"{cell}-{pair}-{repeat}-{arm}" for arm in "AB"]
            a, b = [records[name] for name in names]
            require(a["dataset"] == b["dataset"] and a["db"] == b["db"] and not audits[names[0]],
                    "대조군 오염 또는 서로 다른 입력")
            require(a["initial"] == b["initial"] == size and a["rate"] == b["rate"] == info["rate"], "기준선 변경")
            first, last, longest, periods = overlap(audits[names[1]], count)
            slowest.append(longest)
            grid = sorted({0, 60 * SECOND, *itertools.chain.from_iterable(periods)})
            for arm, name in zip("AB", names):
                jobs = measured(records[name], tx[name])
                for start, finish in zip(grid, grid[1:]):
                    simultaneous = sum(left <= start < right for left, right in periods)
                    overlaps.append((name, start, finish, simultaneous if arm == "B" else 0,
                                     sum(start <= r["offset"] < finish for r in jobs)))
                for (kind, window), values in row_windows(jobs, windows(first, last)).items():
                    sample[kind, window, arm][pair-1].extend(values)
        p95 = quantile(slowest, .95)
        outcomes = set()
        for kind, window in itertools.product(KINDS, WINDOWS):
            a, b = sample[kind, window, "A"], sample[kind, window, "B"]
            result = compare(a, b, seed)
            outcomes.add(result[0])
            rows.append((cell, kind, window, sum(map(len, a)), sum(map(len, b)), p95, overhead, *result))
            for i, (x, y) in enumerate(zip(a, b), 1):
                diff = quantile(y, .99) - quantile(x, .99) if x and y else ""
                differences.append((cell, kind, window, i, len(x), len(y), diff))
        if abs(overhead) >= 10:
            outcome = "계측 재검증"
        elif "간섭" in outcomes:
            outcome = "간섭"
            if count > 1:
                contention.append({"size": size, "nodes": count})
        elif p95 > 15 * SECOND:
            outcome = "점검 지연 초과"
        elif outcomes == {"통과 후보"}:
            outcome = "통과 후보"
        else:
            outcome = "불충분 또는 불확실"
        conclusions.append(f"- {cell}: {outcome}, 최장 점검 p95 {p95/SECOND:.3f}초, A/A 차이 {overhead:+.2f}%")
    csv_file(directory / "paired.csv", "cell,kind,window,nA,nB,max_p95_ns,overhead_pct,result,A_ns,B_ns,delta_pct,p025,p975", rows)
    csv_file(directory / "pair-differences.csv", "cell,kind,window,pair,nA,nB,delta_ns", differences)
    csv_file(directory / "overlap.csv", "run,start_ns,end_ns,concurrent,transactions", overlaps)
    gate = {"sha": info["sha"], "rate": info["rate"], "contention": contention}
    (directory / "gate.json").write_text(json.dumps(gate), encoding="utf-8")
    return conclusions


def analyze(root, seed):
    oracle = vector_oracle()
    directories = [root / name for name in ("smoke", "matrix", "recovery", "alternatives") if (root / name).is_dir()]
    require(directories, "입력 없음")
    failures = []
    for directory in directories:
        decision = directory / "decision.md"
        if directory.name == "matrix":
            # 이전 성공 판정이 실패한 재분석 뒤에도 남지 않도록 먼저 닫는다.
            (directory / "gate.json").write_text('{"contention":[]}', encoding="utf-8")
        try:
            info, records, audits, tx = validate(directory, seed, oracle)
            timeline(directory / "timeline.svg", records, audits, tx)
            summary = [f'# 원장 점검 실험: {directory.name}', "", f'- 기준 커밋: `{info["sha"]}`',
                       f'- 시행 수: {len(records)}', f'- 후행 대조 완료: {sum(r["verified"] for r in records.values())}']
            if directory.name == "matrix":
                summary.extend(matrix(directory, info, records, audits, tx, seed))
            elif directory.name == "smoke":
                require(all(row["verified"] for row in records.values()), "확정 대조 실패")
                require([e["vector"] for e in audits["smoke"]] ==
                        [oracle["clean"]] * 3 + [oracle["committed"]] * 2, "정상·의미 오류 관찰 순서 불일치")
                measured(records["smoke"], tx["smoke"])
                summary.append("- 판정: 결제·환불 각 1건과 의미 오류 대조. 성능 판정 대상 제외")
            elif directory.name == "recovery":
                for name, row in records.items():
                    if "recoveryNanos" in row:
                        summary.append(f'- {name}: 회복 {row["recoveryNanos"]/SECOND:.3f}초, 주기 이내 {row.get("withinPeriod", "별도 측정")}')
                summary.append(f'- 기본 주기: {info.get("hour", "실행")}, 판매자 편향: {info.get("skew", "실행")}')
            else:
                summary.append("- 시차 분산의 실제 중첩·재기동 결과 검토 전 채택 보류")
            decision.write_text("\n".join(summary) + "\n", encoding="utf-8")
        except (ValueError, OSError, KeyError, TypeError, ZeroDivisionError) as error:
            failures.append(f"{directory.name}: {error}")
            decision.write_text(f"# 판정 보류\n\n- 사유: {error}\n", encoding="utf-8")
    require(not failures, "; ".join(failures))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, required=True)
    parser.add_argument("--seed", type=int, default=13430001)
    args = parser.parse_args()
    try:
        analyze(args.root, args.seed)
    except ValueError as error:
        sys.exit(str(error))
