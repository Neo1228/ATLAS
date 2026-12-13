#!/usr/bin/env python3
"""EXP-190 관련도 하네스 공용 함수(#1257).

- 라벨 고정 입력(상품 120개, 질의 64건, 등급 2·1)을 `product-search-relevance.sql`에서 그대로 읽는다(정본 1곳).
- recall@5, nDCG@5 정의는 ProductSearchRelevanceIntegrationTest 와 같다(이득 2^등급 - 1, 이상적 순위는 등급 2 개수 뒤 등급 1 개수).
- V14 의 catalog_search_terms, catalog_search_grams 를 같은 규칙으로 옮긴 파이썬 구현(대조군 P1 전용, 제품 코드 아님).
"""
import math
import os
import re

HERE = os.path.dirname(os.path.abspath(__file__))
FIXTURE_SQL = os.path.normpath(os.path.join(
    HERE, "../../../atlas-application/src/test/resources/search/product-search-relevance.sql"))
KOREAN_KINDS = {"ko", "ko-particle", "ko-attr", "ko-typo"}


def fixture_uuid(key):
    """p001 -> 00000000-0000-0000-0000-000000000001 (product-search-scale.sql 의 라벨 상품 UUID 규칙)."""
    return "00000000-0000-0000-0000-" + key[1:].lstrip("0").rjust(12, "0")


def uuid_key(uuid):
    return "p" + uuid[33:]


def _sql_str(s):
    return s.replace("''", "'")


def load_fixture(path=FIXTURE_SQL):
    text = open(path, encoding="utf8").read()
    products = []
    for m in re.finditer(r"\('(p\d{3})',\s*'((?:[^']|'')*)',\s*'((?:[^']|'')*)'\)", text):
        products.append({"key": m.group(1), "id": fixture_uuid(m.group(1)), "name": _sql_str(m.group(2)),
                         "description": _sql_str(m.group(3))})
    queries = []
    for m in re.finditer(r"\((\d+),\s*'([a-z-]+)',\s*'((?:[^']|'')*)',\s*'\{([^}]*)\}',\s*'\{([^}]*)\}'\)", text):
        rel = [x for x in m.group(4).split(",") if x]
        par = [x for x in m.group(5).split(",") if x]
        queries.append({"id": int(m.group(1)), "kind": m.group(2), "q": _sql_str(m.group(3)), "relevant": rel,
                        "partial": par})
    assert len(products) == 120, len(products)
    assert len(queries) == 64, len(queries)
    return products, queries


def _dcg(grades):
    return sum((2 ** g - 1) / math.log2(i + 2) for i, g in enumerate(grades))


def label_metrics(queries, top5_by_qid):
    """top5_by_qid: {query_id: [상품 key 목록(p001 형식)]}. 반환 {그룹: (recall@5, nDCG@5, 질의 수)}와 질의별 nDCG."""
    groups = {}
    per_query = {}
    for q in queries:
        top = top5_by_qid.get(q["id"], [])
        rel, par = set(q["relevant"]), set(q["partial"])
        hits = sum(1 for k in top if k in rel)
        recall = hits / min(len(rel), 5)
        grades = [2 if k in rel else 1 if k in par else 0 for k in top]
        ideal = [2] * len(rel) + [1] * len(par)
        idcg = _dcg(ideal[:5])
        ndcg = _dcg(grades) / idcg
        per_query[q["id"]] = (recall, ndcg)
        for g in ("all", q["kind"]) + (("korean",) if q["kind"] in KOREAN_KINDS else ()):
            groups.setdefault(g, []).append((recall, ndcg))
    out = {g: (sum(v[0] for v in vs) / len(vs), sum(v[1] for v in vs) / len(vs), len(vs)) for g, vs in groups.items()}
    return out, per_query


# --- V14 규칙의 파이썬 구현(대조군 P1) -----------------------------------------------------------------------------
_STOP = {"찾아줘", "찾아", "찾고", "사고", "싶어", "필요해", "필요", "추천", "추천해줘", "주세요", "보여줘", "있어", "있나요", "좀",
         "사려고", "해줘"}
_PARTICLE = re.compile(r"(으로|에서|에게|하고|을|를|이|가|은|는|로|에|도|와|과|랑)$")


def search_terms(text):
    """catalog_search_terms: 3음절 이상 어절 끝 조사 하나를 떼고 요청 동사를 뺀다."""
    out = []
    for w in re.split(r"[^0-9a-z가-힣]+", (text or "").lower()):
        if not w or w in _STOP:
            continue
        out.append(_PARTICLE.sub("", w, count=1) if len(w) > 2 else w)
    return " ".join(out)


def search_grams(text):
    """catalog_search_grams: 한글 어절은 2-gram, 영숫자 어절은 3-gram, 어절 앞뒤 공백 1개 패딩, 중복 제거."""
    grams = set()
    for m in re.finditer(r"[가-힣]+|[0-9a-z]+", (text or "").lower()):
        w = m.group(0)
        padded = " " + w + " "
        n = 2 if re.match(r"[가-힣]", w) else 3
        for i in range(len(padded) - n + 1):
            grams.add(padded[i:i + n])
    return sorted(grams)


def kendall_tau_b(a, b):
    """두 순위의 공통 항목만으로 Kendall tau-b. 공통 항목이 2개 미만이면 None. 같은 항목은 한 번씩만 나오므로 동점은 없다."""
    common = [x for x in a if x in b]
    if len(common) < 2:
        return None
    conc = disc = 0
    for i in range(len(common)):
        for j in range(i + 1, len(common)):
            da = a.index(common[i]) - a.index(common[j])
            db = b.index(common[i]) - b.index(common[j])
            if da * db > 0:
                conc += 1
            else:
                disc += 1
    return (conc - disc) / (conc + disc)
