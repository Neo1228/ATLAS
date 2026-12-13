#!/usr/bin/env python3
"""EXP-190(#1259) run별 검색·쓰기 응답 상태와 Hikari 대기를 Prometheus 에서 뽑는다(run 구간 = marks.tsv 의 <label>-start, <label>-end).

  status-breakdown.py <marks.tsv> [prom_url]   -> TSV: label, job, kind(search|write), status, count, hikari_pending_max(pool), hikari_timeouts(pool)
검색 오류의 원인 분류(503 연결 대기 초과, 500 질의 취소 등)와 풀 대기 증거를 남기려고 run 직후가 아니라 스택을 지우기 전에 한꺼번에 부른다.
"""
import json
import sys
import urllib.parse
import urllib.request

marks = {}
for line in open(sys.argv[1], encoding="utf-8"):
    f = line.rstrip("\n").split("\t")
    if len(f) >= 3:
        marks[f[2]] = int(f[0])
prom = sys.argv[2] if len(sys.argv) > 2 else "http://127.0.0.1:29090"


def q(expr, t):
    url = prom + "/api/v1/query?" + urllib.parse.urlencode({"query": expr, "time": "%.3f" % (t / 1000)})
    return json.load(urllib.request.urlopen(url, timeout=20))["data"]["result"]


print("label\tjob\tkind\tstatus\tcount\t")
for label in sorted(k[:-6] for k in marks if k.endswith("-start") and k[:-6] + "-end" in marks):
    if not (label.startswith("v-") or label.startswith("w0-")):
        continue
    s, e = marks[label + "-start"], marks[label + "-end"]
    rng = "%ds" % ((e - s) // 1000 + 3)
    for kind, sel in (("search", 'uri=~"/api/(read-model/)?products/search"'), ("write", 'method="PUT",uri=~".*/products/.*"')):
        try:
            for r in q('sum by (job, status) (increase(http_server_requests_seconds_count{%s}[%s]))' % (sel, rng), e + 2000):
                v = float(r["value"][1])
                if v >= 0.5:
                    print("%s\t%s\t%s\t%s\t%.0f\t" % (label, r["metric"].get("job", ""), kind, r["metric"].get("status", ""), v))
        except Exception as exc:
            print("%s\t-\t%s\tERROR\t0\t%s" % (label, kind, exc))
    try:
        for r in q('max by (pool) (max_over_time(hikaricp_connections_pending[%s]))' % rng, e + 2000):
            print("%s\t-\thikari_pending_max\t%s\t%s\t" % (label, r["metric"].get("pool", ""), r["value"][1]))
        for r in q('sum by (pool) (increase(hikaricp_connections_timeout_total[%s]))' % rng, e + 2000):
            print("%s\t-\thikari_timeouts\t%s\t%.0f\t" % (label, r["metric"].get("pool", ""), float(r["value"][1])))
    except Exception as exc:
        print("%s\t-\thikari\tERROR\t0\t%s" % (label, exc))
