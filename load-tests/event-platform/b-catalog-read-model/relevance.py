#!/usr/bin/env python3
"""EXP-190 관련도 일치율(#1255): 라벨 질의 64건의 상위 5건을 현행(A)과 B, C가 얼마나 같게 돌려주는지 센다.

  relevance.py [--cand B|C|B,C] [--out relevance.json]

  --cand: 올라와 있는 후보만 질의한다(기본 B,C). 후보를 한 번에 하나만 올리는 구성(compose.b.yaml 의 profile cand-b, cand-c)에서는
  `--cand B` 와 `--cand C` 를 후보를 바꿔 가며 따로 부른다. A 는 항상 질의한다(원본 앱).

대상 포트: A 앱 EV_APP_PORT(28180) /api/products/search, B EV_INDEXER_PG_PORT(28101)와 C EV_INDEXER_OS_PORT(28102)의
/api/read-model/products/search. 질의는 같은 폴더의 queries.json(64건). 질의마다 limit=5로 한 번씩 호출한다.
지표(질의 64건 기준): 집합 일치(상위 5건의 productId 집합이 A와 같음), 순서 일치(순서까지 같음), overlap@5 평균(공통 건수/5).
A의 결과가 5건 미만인 질의는 공통 건수를 min(5, |A|)로 나눈다(빈 결과 질의는 양쪽 모두 빈 결과면 일치).
마지막 줄: `RELEVANCE {...}`.
"""
import json, os, sys, urllib.parse, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
queries = json.load(open(os.path.join(HERE, "queries.json")))
ports = {"A": (os.environ.get("EV_APP_PORT", "28180"), "/api/products/search"),
         "B": (os.environ.get("EV_INDEXER_PG_PORT", "28101"), "/api/read-model/products/search"),
         "C": (os.environ.get("EV_INDEXER_OS_PORT", "28102"), "/api/read-model/products/search")}


def top5(port, path, q):
    url = f"http://127.0.0.1:{port}{path}?q={urllib.parse.quote(q)}&limit=5"
    body = json.load(urllib.request.urlopen(url, timeout=60))
    items = body["items"] if isinstance(body, dict) and "items" in body else body
    return [str((i["product"] if "product" in i else i)["productId"]) for i in items]


only = sys.argv[sys.argv.index("--cand") + 1].split(",") if "--cand" in sys.argv else ["B", "C"]
results = {k: [top5(p, path, q) for q in queries] for k, (p, path) in ports.items() if k == "A" or k in only}
report = {"queries": len(queries), "A_empty": sum(1 for r in results["A"] if not r)}
details = []
for cand in only:
    same_set = same_order = 0
    overlap = 0.0
    for i, q in enumerate(queries):
        a, c = results["A"][i], results[cand][i]
        if set(a) == set(c):
            same_set += 1
        if a == c:
            same_order += 1
        overlap += 1.0 if not a and not c else len(set(a) & set(c)) / max(1, min(5, len(a)))
        if a != c:
            details.append({"cand": cand, "q": q, "a": a, "c": c})
    report[cand] = {"same_set": same_set, "same_order": same_order, "overlap_at_5_mean": round(overlap / len(queries), 4)}
out = sys.argv[sys.argv.index("--out") + 1] if "--out" in sys.argv else None
if out:
    json.dump({"report": report, "diffs": details}, open(out, "w"), ensure_ascii=False, indent=1)
print("RELEVANCE " + json.dumps(report, ensure_ascii=False))
