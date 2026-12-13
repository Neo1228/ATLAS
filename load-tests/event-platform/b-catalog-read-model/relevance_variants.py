#!/usr/bin/env python3
"""EXP-190 관련도 후보 비교(#1257): OpenSearch 설정 후보별 인덱스를 따로 만들고 라벨 질의 64건의 일치율과 라벨 품질을 잰다.

  relevance_variants.py [--corpus label|full|both] [--cands C0,C1,C2,P1] [--out result.json] [--tag evb]

후보(사전 등록은 docs/03-experiments/EXP-190 "후속 측정 사전 등록(#1257)"):
  C0 현행 설정(ngram 2~3, multi_match best_fields name^2·description, minimum_should_match 40%)
  C1 네이티브 동치 근사(한글 2-gram·영숫자 3-gram 패딩, boolean 유사도, 합친 필드에 -60%, 이름 토큰 수·_id 순 정렬)
  C2 nori + ngram 하이브리드(nori name^10, description^5 / ngram name.gram^5, description.gram^2.5, 40%)
  P1 대조군: 파이썬에서 V14 규칙으로 만든 n-gram 키워드를 색인(A와 같은 식, 제품 후보 아님)
진단 변형(같은 인덱스, 질의만 다름): D1 = C0 + A 질의 정규화, D2 = C1 + 점수만 정렬(동점 규칙 제거)

코퍼스: label = 라벨 상품 120개만 색인(A 의 CI 고정값 recall@5 0.956, nDCG@5 0.771 과 같은 코퍼스),
        full  = 쓰기 DB product 300,120건(`relevance.py` 와 같은 코퍼스, A 는 앱 API 로 질의).
인덱스는 후보와 코퍼스마다 새로 만든다(`rel_<후보>_<코퍼스>`). 운영 인덱스 product_search 는 건드리지 않는다.
원자료는 --out 에 쓴다(저장소 밖 경로로 지정). 마지막 줄들: `VARIANT_SUMMARY {...}`.
"""
import argparse
import json
import math
import os
import random
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from relevance_lib import (kendall_tau_b, label_metrics, load_fixture, search_grams, search_terms,  # noqa: E402
                           uuid_key)

OS = "http://127.0.0.1:%s" % os.environ.get("EV_OPENSEARCH_PORT", "29200")
APP = "http://127.0.0.1:%s" % os.environ.get("EV_APP_PORT", "28180")
STACK = os.path.normpath(os.path.join(HERE, "../../evidence/stack.sh"))
LIMIT = 5
FILTER = [{"term": {"status": "ACTIVE"}}, {"term": {"online_available": True}}]
PINNED_A = {"recall": 0.956, "ndcg": 0.771}  # ProductSearchRelevanceIntegrationTest 가 단언하는 A 의 라벨 지표


def http(method, path, body=None, ctype="application/json", ok=(200, 201)):
    data = None if body is None else (body if isinstance(body, bytes) else body.encode("utf8"))
    req = urllib.request.Request(OS + path, data=data, method=method, headers={"Content-Type": ctype})
    try:
        with urllib.request.urlopen(req, timeout=300) as r:
            return r.status, json.loads(r.read() or b"null")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"null")


# --- 후보 설정 -----------------------------------------------------------------------------------------------------
GRAM_ANALYZER = {"type": "custom", "tokenizer": "gram", "filter": ["lowercase"]}
GRAM_TOKENIZER = {"type": "ngram", "min_gram": 2, "max_gram": 3, "token_chars": ["letter", "digit"]}


def settings_c0():
    return {"settings": {"number_of_shards": 1, "number_of_replicas": 0, "refresh_interval": "-1",
                         "analysis": {"tokenizer": {"gram": GRAM_TOKENIZER}, "analyzer": {"gram": GRAM_ANALYZER}}},
            "mappings": {"properties": {"name": {"type": "text", "analyzer": "gram"},
                                        "description": {"type": "text", "analyzer": "gram"},
                                        "status": {"type": "keyword"}, "online_available": {"type": "boolean"}}}}


def settings_c1():
    def cf(name, pattern, repl):
        return {"type": "pattern_replace", "pattern": pattern, "replacement": repl}
    sub_en = {"type": "text", "analyzer": "en_g3", "search_analyzer": "en_g3_q", "similarity": "boolean"}
    return {"settings": {"number_of_shards": 1, "number_of_replicas": 0, "refresh_interval": "-1",
                         "analysis": {
                             "char_filter": {"ko_only": cf("ko_only", "[^가-힣]+", " "), "ko_pad": cf("ko_pad", "([가-힣]+)", "_$1_"),
                                             "en_only": cf("en_only", "[^a-zA-Z0-9]+", " "),
                                             "en_pad": cf("en_pad", "([a-zA-Z0-9]+)", "_$1_"),
                                             # 질의 쪽 정규화(V14 catalog_search_terms): 요청 동사 어절 제거, 3글자 이상 어절 끝 조사 하나 제거
                                             "q_stop": cf("q_stop", "(?<![가-힣a-zA-Z0-9])(찾아줘|찾아|찾고|사고|싶어|필요해|필요|추천해줘|추천|주세요|보여줘|있어|있나요|좀|사려고|해줘)(?![가-힣a-zA-Z0-9])", " "),
                                             "q_particle": cf("q_particle", "(?<=[가-힣a-zA-Z0-9]{2})(으로|에서|에게|하고|을|를|이|가|은|는|로|에|도|와|과|랑)(?![가-힣a-zA-Z0-9])", "")},
                             "tokenizer": {"g2": {"type": "ngram", "min_gram": 2, "max_gram": 2, "token_chars": ["letter", "digit", "custom"],
                                                  "custom_token_chars": "_"},
                                           "g3": {"type": "ngram", "min_gram": 3, "max_gram": 3, "token_chars": ["letter", "digit", "custom"],
                                                  "custom_token_chars": "_"}},
                             "analyzer": {"ko_g2": {"type": "custom", "char_filter": ["ko_only", "ko_pad"], "tokenizer": "g2",
                                                    "filter": ["lowercase"]},
                                          "en_g3": {"type": "custom", "char_filter": ["en_only", "en_pad"], "tokenizer": "g3",
                                                    "filter": ["lowercase"]},
                                          "ko_g2_q": {"type": "custom", "char_filter": ["q_stop", "q_particle", "ko_only", "ko_pad"],
                                                      "tokenizer": "g2", "filter": ["lowercase"]},
                                          "en_g3_q": {"type": "custom", "char_filter": ["q_stop", "q_particle", "en_only", "en_pad"],
                                                      "tokenizer": "g3", "filter": ["lowercase"]}}}},
            "mappings": {"properties": {
                "name": {"type": "text", "analyzer": "ko_g2", "search_analyzer": "ko_g2_q", "similarity": "boolean",
                         "copy_to": ["all"],
                         "fields": {"en": sub_en, "kon": {"type": "token_count", "analyzer": "ko_g2"},
                                    "enn": {"type": "token_count", "analyzer": "en_g3"}}},
                "description": {"type": "text", "analyzer": "ko_g2", "search_analyzer": "ko_g2_q", "similarity": "boolean",
                                "copy_to": ["all"],
                                "fields": {"en": sub_en}},
                "all": {"type": "text", "analyzer": "ko_g2", "search_analyzer": "ko_g2_q", "similarity": "boolean",
                        "fields": {"en": sub_en}},
                "status": {"type": "keyword"}, "online_available": {"type": "boolean"}}}}


def settings_c2():
    gram_sub = {"gram": {"type": "text", "analyzer": "gram"}}
    return {"settings": {"number_of_shards": 1, "number_of_replicas": 0, "refresh_interval": "-1",
                         "analysis": {"tokenizer": {"gram": GRAM_TOKENIZER, "nori_mixed": {"type": "nori_tokenizer",
                                                                                          "decompound_mode": "mixed"}},
                                      "analyzer": {"gram": GRAM_ANALYZER,
                                                   "ko_nori": {"type": "custom", "tokenizer": "nori_mixed",
                                                               "filter": ["nori_part_of_speech", "lowercase"]}}}},
            "mappings": {"properties": {"name": {"type": "text", "analyzer": "ko_nori", "fields": gram_sub},
                                        "description": {"type": "text", "analyzer": "ko_nori", "fields": gram_sub},
                                        "status": {"type": "keyword"}, "online_available": {"type": "boolean"}}}}


def settings_p1():
    kw = {"type": "keyword"}
    return {"settings": {"number_of_shards": 1, "number_of_replicas": 0, "refresh_interval": "-1"},
            "mappings": {"properties": {"name_grams": kw, "all_grams": kw, "name_n": {"type": "integer"}, "pid": kw,
                                        "status": kw, "online_available": {"type": "boolean"}}}}


SETTINGS = {"C0": settings_c0, "C1": settings_c1, "C2": settings_c2, "P1": settings_p1}


def doc_for(cand, d):
    base = {"status": d["status"], "online_available": d["online"]}
    if cand == "P1":
        ng = search_grams(d["name"])
        ag = search_grams(d["name"] + " " + (d["description"] or ""))
        return {**base, "name_grams": ng, "all_grams": ag, "name_n": len(ng), "pid": d["id"]}
    return {**base, "name": d["name"], "description": d["description"] or ""}


# --- 질의 ----------------------------------------------------------------------------------------------------------
def q_c0(q):
    return {"query": {"bool": {"must": {"multi_match": {"query": q, "fields": ["name^2", "description"],
                                                         "minimum_should_match": "40%"}}, "filter": FILTER}}}


def q_c1(q, tiebreak=True):
    body = {"query": {"bool": {
        "filter": FILTER,
        "must": [{"bool": {"should": [{"match": {"all": {"query": q, "minimum_should_match": "-60%"}}},
                                      {"match": {"all.en": {"query": q, "minimum_should_match": "-60%"}}}],
                           "minimum_should_match": 1}}],
        "should": [{"match": {"name": {"query": q, "boost": 2}}}, {"match": {"name.en": {"query": q, "boost": 2}}}]}}}
    body["sort"] = [{"_score": "desc"}]
    if tiebreak:
        body["sort"] += [{"_script": {"type": "number", "order": "asc", "script": {
            "lang": "painless", "source": "doc['name.kon'].value + doc['name.enn'].value"}}}, {"_id": "asc"}]
    return body


def q_c2(q):
    return {"query": {"bool": {"filter": FILTER, "must": [{"bool": {"should": [
        {"multi_match": {"query": q, "fields": ["name^10", "description^5"]}},
        {"multi_match": {"query": q, "fields": ["name.gram^5", "description.gram^2.5"], "minimum_should_match": "40%"}}],
        "minimum_should_match": 1}}]}}}


def q_p1(q):
    grams = search_grams(search_terms(q))
    n = len(grams)
    if n == 0:
        return None
    min_hits = (2 * n + 4) // 5
    should = []
    for g in grams:
        should.append({"constant_score": {"filter": {"term": {"all_grams": g}}, "boost": 1}})
        should.append({"constant_score": {"filter": {"term": {"name_grams": g}}, "boost": 2}})
    return {"query": {"bool": {
        "filter": FILTER + [{"bool": {"should": [{"term": {"all_grams": g}} for g in grams], "minimum_should_match": min_hits}}],
        "should": should}},
        "sort": [{"_score": "desc"}, {"name_n": "asc"}, {"pid": "asc"}]}


def run_query(index, body, size=LIMIT):
    """반환: (id 목록, 점수 목록, 총 일치 수) 또는 오류 문자열."""
    if body is None:
        return [], [], 0
    body = {**body, "size": size, "_source": False, "track_total_hits": True, "track_scores": True}
    code, res = http("POST", "/%s/_search" % index, json.dumps(body))
    if code != 200:
        return "HTTP %s %s" % (code, json.dumps(res, ensure_ascii=False)[:300])
    hits = res["hits"]["hits"]
    return [h["_id"] for h in hits], [h.get("_score") for h in hits], res["hits"]["total"]["value"]


# --- 색인 ----------------------------------------------------------------------------------------------------------
def load_docs(corpus, tag):
    if corpus == "label":
        products, _ = load_fixture()
        return [{"id": p["id"], "name": p["name"], "description": p["description"], "status": "ACTIVE", "online": True}
                for p in products]
    sql = ("SELECT json_build_object('id',p.product_id,'name',p.name,'description',p.description,'status',p.status,"
           "'online',COALESCE(c.available,false))::text FROM product p LEFT JOIN product_channel_availability c "
           "ON c.product_id=p.product_id AND c.sales_channel='ONLINE_STORE' ORDER BY p.product_id")
    out = subprocess.run(["bash", STACK, "psql", tag, "-c", sql], capture_output=True, text=True, check=True).stdout
    return [json.loads(line) for line in out.splitlines() if line.startswith("{")]


def build(cand, corpus, docs):
    index = "rel_%s_%s" % (cand.lower(), corpus)
    http("DELETE", "/" + index)
    code, res = http("PUT", "/" + index, json.dumps(SETTINGS[cand]()))
    if code != 200:
        raise SystemExit("index create %s failed: %s %s" % (index, code, res))
    t0 = time.time()
    for i in range(0, len(docs), 5000):
        lines = []
        for d in docs[i:i + 5000]:
            lines.append(json.dumps({"index": {"_index": index, "_id": d["id"]}}))
            lines.append(json.dumps(doc_for(cand, d), ensure_ascii=False))
        code, res = http("POST", "/_bulk", "\n".join(lines) + "\n", "application/x-ndjson")
        if code != 200 or res.get("errors"):
            bad = [x for x in res.get("items", []) if x["index"].get("error")][:1]
            raise SystemExit("bulk %s failed: %s %s" % (index, code, bad))
    http("POST", "/%s/_refresh" % index)
    count = http("GET", "/%s/_count" % index)[1]["count"]
    size = http("GET", "/%s/_stats/store" % index)[1]["_all"]["primaries"]["store"]["size_in_bytes"]
    return index, {"docs": count, "index_s": round(time.time() - t0, 1), "store_bytes": size}


def a_results(queries):
    out = {}
    for q in queries:
        url = "%s/api/products/search?q=%s&limit=%d" % (APP, urllib.parse.quote(q["q"]), LIMIT)
        body = json.load(urllib.request.urlopen(url, timeout=60))
        items = body["items"] if isinstance(body, dict) and "items" in body else body
        out[q["id"]] = [str((i["product"] if "product" in i else i)["productId"]) for i in items]
    return out


# --- 지표 ----------------------------------------------------------------------------------------------------------
def agreement(queries, a, c, free=None):
    ids = [q["id"] for q in queries if free is None or q["id"] in free]
    if not ids:
        return {"n": 0}
    same_set = sum(1 for i in ids if set(a[i]) == set(c[i]))
    same_order = sum(1 for i in ids if a[i] == c[i])
    ov = sum(1.0 if not a[i] and not c[i] else len(set(a[i]) & set(c[i])) / max(1, min(5, len(a[i]))) for i in ids) / len(ids)
    taus = [t for t in (kendall_tau_b(a[i], c[i]) for i in ids) if t is not None]
    return {"n": len(ids), "same_set": same_set, "same_order": same_order, "overlap_at_5": round(ov, 4),
            "kendall_tau_b_mean": round(sum(taus) / len(taus), 4) if taus else None, "tau_queries": len(taus)}


def boot_ci(diffs, iters=2000, seed=1257):
    rnd = random.Random(seed)
    n = len(diffs)
    means = sorted(sum(diffs[rnd.randrange(n)] for _ in range(n)) / n for _ in range(iters))
    return round(means[int(0.025 * iters)], 4), round(means[int(0.975 * iters)], 4)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--corpus", default="both")
    ap.add_argument("--cands", default="C0,C1,C2,P1")
    ap.add_argument("--out", default=None)
    ap.add_argument("--tag", default=os.environ.get("EVB_TAG", "evb"))
    a = ap.parse_args()
    cands = a.cands.split(",")
    corpora = ["label", "full"] if a.corpus == "both" else [a.corpus]
    _, queries = load_fixture()
    result = {"corpora": {}}
    summary = {}
    for corpus in corpora:
        docs = load_docs(corpus, a.tag)
        info, idx, res = {}, {}, {}
        for cand in cands:
            idx[cand], info[cand] = build(cand, corpus, docs)
            print("BUILD %s %s %s" % (corpus, cand, json.dumps(info[cand])), flush=True)
        # 변형: 이름 -> (인덱스, 질의 함수)
        variants = {}
        if "C0" in cands:
            variants["C0"] = (idx["C0"], q_c0)
            variants["D1"] = (idx["C0"], lambda q: q_c0(search_terms(q)))
        if "C1" in cands:
            variants["C1"] = (idx["C1"], q_c1)
            variants["D2"] = (idx["C1"], lambda q: q_c1(q, tiebreak=False))
        if "C2" in cands:
            variants["C2"] = (idx["C2"], q_c2)
        if "P1" in cands:
            variants["P1"] = (idx["P1"], q_p1)
        top, total, errors = {}, {}, {}
        for name, (index, fn) in variants.items():
            top[name], total[name] = {}, {}
            for q in queries:
                r = run_query(index, fn(q["q"]), 6 if name == "P1" else LIMIT)
                if isinstance(r, str):
                    errors.setdefault(name, []).append((q["id"], r))
                    top[name][q["id"]], total[name][q["id"]] = [], -1
                    continue
                ids, scores, tot = r
                top[name][q["id"]] = ids[:LIMIT]
                total[name][q["id"]] = tot
                if name == "P1":
                    top["P1scores"] = top.get("P1scores", {})
                    top["P1scores"][q["id"]] = scores
        if "C1" in variants and errors.get("C1") and any("_id" in e[1] or "script" in e[1] for e in errors["C1"]):
            print("WARN C1 sort error sample:", errors["C1"][0], flush=True)
        key = lambda ids: [uuid_key(i) for i in ids]  # noqa: E731
        block = {"index": info, "errors": {k: v[:3] for k, v in errors.items()}}
        # 라벨 지표(라벨 코퍼스는 판정 입력, 전체 코퍼스는 참고)
        block["labels"] = {}
        raw = {}
        for name in variants:
            m, per = label_metrics(queries, {i: key(v) for i, v in top[name].items()})
            raw[name] = m
            block["labels"][name] = {g: {"recall5": round(v[0], 4), "ndcg5": round(v[1], 4), "n": v[2]} for g, v in m.items()}
            block.setdefault("_per", {})[name] = per
        if corpus == "label" and "P1" in variants:
            p1 = raw["P1"]["all"]
            block["p1_matches_pinned_A"] = (abs(p1[0] - PINNED_A["recall"]) <= 0.0005 and abs(p1[1] - PINNED_A["ndcg"]) <= 0.0005)
            for name in variants:
                if name == "P1":
                    continue
                diffs = [block["_per"][name][q["id"]][1] - block["_per"]["P1"][q["id"]][1] for q in queries]
                block["labels"][name]["ndcg_diff_vs_A_mean"] = round(sum(diffs) / len(diffs), 4)
                block["labels"][name]["ndcg_diff_boot95"] = boot_ci(diffs)
        if corpus == "full":
            A = a_results(queries)
            block["A_empty"] = sum(1 for v in A.values() if not v)
            if "P1" in variants:
                block["p1_equals_A"] = {"same_order": sum(1 for q in queries if A[q["id"]] == top["P1"][q["id"]]), "n": len(queries)}
                sc = top.get("P1scores", {})
                free = {q["id"] for q in queries
                        if len(sc.get(q["id"], [])) < 6 or sc[q["id"]][4] > sc[q["id"]][5]}
                block["tie_free_queries"] = len(free)
                block["boundary_tie_queries"] = len(queries) - len(free)
            block["agreement"] = {name: agreement(queries, A, top[name]) for name in variants}
            if "P1" in variants and block["p1_equals_A"]["same_order"] == len(queries):
                block["agreement_tie_free"] = {name: agreement(queries, A, top[name], free) for name in variants}
            if "P1" in variants:
                block["total_hits_equal_P1"] = {name: sum(1 for q in queries if total[name][q["id"]] == total["P1"][q["id"]])
                                                for name in variants}
            block["diffs"] = [{"id": q["id"], "q": q["q"], "kind": q["kind"], "A": key(A[q["id"]]),
                               **{n: key(top[n][q["id"]]) for n in variants}} for q in queries]
        block.pop("_per", None)
        result["corpora"][corpus] = block
        summary[corpus] = {k: v for k, v in block.items() if k not in ("diffs", "index")}
    if a.out:
        json.dump(result, open(a.out, "w"), ensure_ascii=False, indent=1)
    print("VARIANT_SUMMARY " + json.dumps(summary, ensure_ascii=False))


if __name__ == "__main__":
    main()
