#!/usr/bin/env python3
"""EXP-190(#1259) 검색 SQL 변형의 DB 단 비교: 실행 시간과 상위 5건 일치율.

  sql-variants.py gen    queries.json   > variants.sql   bench_variant, bench_query 등록 SQL(bench.sql 을 먼저 적용)
  sql-variants.py report < rows.tsv                      psql -XAt 출력(아래 두 질의의 합)에서 변형별 지표와 일치율을 낸다

rows.tsv 한 줄: `T|variant|query_id|top(콤마)` 또는 `R|variant|query_id|exec_ms|candidates`.

변형(사전 등록은 EXP-190 "#1259 B 사전 등록"):
  S      현재 ProductRepository.searchPublic(기준)
  S1     searchPublicKnownStageOneHits(단계 1 겹침 수 재계산 생략, 결과가 같아야 함)
  K1000  S 의 상품 후보를 GIN 후보 1,000행에서 자른 근사(결과가 달라질 수 있음, 일치율로 기각 여부 판단)
  K3000  같은 근사, 3,000행
"""
import json
import os
import re
import statistics
import sys

REPO = os.environ.get("ATLAS_REPO") or os.path.abspath(
    os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", ".."))
SOURCE = os.path.join(REPO, "atlas-catalog", "src", "main", "java", "com", "atlas", "catalog", "repository",
                      "ProductRepository.java")


def extract(method):
    text = open(SOURCE, encoding="utf-8").read()
    at = text.find("List<Product> %s(" % method)
    if at < 0:
        sys.exit("method not found: %s" % method)
    start = text.rfind('@Query(value = """', 0, at)
    start = text.index("\n", start) + 1
    end = text.find('""", nativeQuery = true)', start)
    lines = text[start:end].rstrip("\n").split("\n")
    indent = min(len(l) - len(l.lstrip()) for l in lines if l.strip())
    return "\n".join(l[indent:] if l.strip() else "" for l in lines).rstrip()


def capped(sql, k):
    marker = "FROM product p\n"
    pattern = re.compile(r"FROM product p(?=\s+CROSS JOIN LATERAL \(\s+SELECT count\(\*\) FILTER)")
    if len(pattern.findall(sql)) != 1:
        sys.exit("candidate scan not found exactly once")
    return pattern.sub(
        "FROM (SELECT pp.* FROM product pp WHERE (pp.search_grams @> l.required OR pp.search_grams && l.probe) "
        "AND pp.status = 'ACTIVE' LIMIT %d) p" % k, sql)


def variants():
    s = extract("searchPublic")
    return {"S": s, "S1": extract("searchPublicKnownStageOneHits"), "K1000": capped(s, 1000), "K3000": capped(s, 3000)}


def gen(path):
    queries = json.load(open(path, encoding="utf-8"))
    out = ["DROP TABLE IF EXISTS bench_query;",
           "CREATE TABLE bench_query (query_id int PRIMARY KEY, query text NOT NULL);"]
    for i, q in enumerate(queries, 1):
        out.append("INSERT INTO bench_query VALUES (%d, $q$%s$q$);" % (i, q))
    for name, sql in variants().items():
        out.append("INSERT INTO bench_variant VALUES ('%s', $sql$%s$sql$) ON CONFLICT (variant) DO UPDATE SET sql = EXCLUDED.sql;"
                   % (name, sql))
    print("\n".join(out))


def pct(values, p):
    values = sorted(values)
    return values[min(len(values) - 1, int(round(p * (len(values) - 1))))]


def report(stdin):
    exec_ms, cand, top = {}, {}, {}
    for line in stdin:
        f = line.rstrip("\n").split("|")
        if f[0] == "R":
            exec_ms.setdefault(f[1], []).append(float(f[3]))
            cand.setdefault(f[1], []).append(int(f[4]))
        elif f[0] == "T":
            top.setdefault(f[1], {})[int(f[2])] = f[3].strip("{}").split(",") if f[3].strip("{}") else []
    base = top.get("S", {})
    print("variant\tn\tp50_ms\tp95_ms\tmean_ms\tcand_mean\ttop5_exact\ttop5_set\tqueries")
    for v in exec_ms:
        e = exec_ms[v]
        same = sum(1 for q, t in top.get(v, {}).items() if t == base.get(q))
        sset = sum(1 for q, t in top.get(v, {}).items() if set(t) == set(base.get(q, [])))
        print("%s\t%d\t%.1f\t%.1f\t%.1f\t%.0f\t%d\t%d\t%d" % (
            v, len(e), pct(e, 0.5), pct(e, 0.95), statistics.mean(e), statistics.mean(cand[v]), same, sset,
            len(top.get(v, {}))))
    print("mean_ms * 64 queries ratio S/variant (capacity ratio on same CPU): " + ", ".join(
        "%s=%.2f" % (v, statistics.mean(exec_ms["S"]) / statistics.mean(exec_ms[v])) for v in exec_ms if "S" in exec_ms))


if __name__ == "__main__":
    mode = sys.argv[1] if len(sys.argv) > 1 else ""
    if mode == "gen":
        gen(sys.argv[2])
    elif mode == "report":
        report(sys.stdin)
    else:
        sys.exit(__doc__)
