#!/usr/bin/env python3
"""EXP-190 정합 검사: 원본, B(별도 PostgreSQL 투영), C(OpenSearch)의 (product_id, version, status, online)을 같은 형식으로
덤프해 줄 단위로 비교하고 어긋난 상품 수를 출력한다.

  consistency.py <stack-tag> [--expected synth.tsv] [--store pg|os|both]

환경: EV_COMPOSE_FILES 등 stack.sh 와 같은 환경을 쓴다. OpenSearch 는 호스트 포트 EV_OPENSEARCH_PORT(기본 29200).
--expected: 원본에 없는 합성 상품의 기대 줄(product_id\tversion\tstatus\tt|f). 원본 줄과 합쳐 기대 집합으로 쓴다.
출력 마지막 줄: `CONSISTENCY {"source":n,"pg":{...},"os":{...}}`. 어긋난 줄 = 기대에 없거나 값이 다른 줄 + 기대에 있으나 없는 줄.
"""
import json, os, subprocess, sys, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
STACK = os.path.join(HERE, "..", "..", "evidence", "stack.sh")
tag = sys.argv[1]
args = sys.argv[2:]
expected_file = args[args.index("--expected") + 1] if "--expected" in args else None
store = args[args.index("--store") + 1] if "--store" in args else "both"


def psql_dump(service, db, user, sql):
    out = subprocess.run(["bash", STACK, "compose", tag, "exec", "-T", service, "psql", "-XAt", "-U", user, "-d", db, "-c",
                          f"COPY ({sql}) TO STDOUT"], check=True, capture_output=True, text=True).stdout
    return set(l for l in out.split("\n") if l)


def os_dump():
    port = os.environ.get("EV_OPENSEARCH_PORT", "29200")
    base = f"http://127.0.0.1:{port}/product_search"
    rows = set()
    body = json.dumps({"size": 5000, "version": True, "_source": ["status", "online_available"], "sort": ["_doc"],
                       "query": {"match_all": {}}}).encode()
    req = urllib.request.Request(f"{base}/_search?scroll=2m", data=body, headers={"Content-Type": "application/json"})
    res = json.load(urllib.request.urlopen(req, timeout=120))
    while res["hits"]["hits"]:
        for h in res["hits"]["hits"]:
            s = h["_source"]
            rows.add(f'{h["_id"]}\t{h["_version"]}\t{s["status"]}\t{"t" if s["online_available"] else "f"}')
        req = urllib.request.Request("http://127.0.0.1:%s/_search/scroll" % port,
                                     data=json.dumps({"scroll": "2m", "scroll_id": res["_scroll_id"]}).encode(),
                                     headers={"Content-Type": "application/json"})
        res = json.load(urllib.request.urlopen(req, timeout=120))
    return rows


expected = psql_dump("postgres", "atlas", "atlas",
                     "SELECT p.product_id, p.version, p.status, COALESCE(c.available, FALSE) FROM product p "
                     "LEFT JOIN product_channel_availability c ON c.product_id = p.product_id AND c.sales_channel = 'ONLINE_STORE'")
expected = set(l.replace("\tt", "\tt").replace("\tf", "\tf") for l in expected)
source_n = len(expected)
if expected_file:
    extra = set(l.rstrip("\n") for l in open(expected_file) if l.strip())
    expected |= extra


def compare(actual):
    return {"rows": len(actual), "expected": len(expected), "mismatch": len(actual ^ expected),
            "missing": len(expected - actual), "extra_or_different": len(actual - expected)}


result = {"source": source_n}
if store in ("pg", "both"):
    result["pg"] = compare(psql_dump("search-postgres", "atlas_search", "atlas_search",
                                     "SELECT product_id, version, status, online_available FROM product_search"))
if store in ("os", "both"):
    result["os"] = compare(os_dump())
print("CONSISTENCY " + json.dumps(result))
