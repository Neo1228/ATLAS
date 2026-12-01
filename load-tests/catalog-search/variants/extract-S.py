#!/usr/bin/env python3
"""Print the current S query from ProductRepository.searchPublic as S.sql.

    python3 load-tests/catalog-search/variants/extract-S.py > load-tests/catalog-search/variants/S.sql

ATLAS_REPO overrides the repository root (default: three levels above this file). The query text block is
dedented by its own indentation; nothing else is rewritten. EXP-126 variant SQL uses named parameters
(:query, :minPriceWon, :maxPriceWon, :asOf, :limit) and bench.sql maps them to $1..$5.
"""
import os
import sys

REPO = os.environ.get("ATLAS_REPO") or os.path.abspath(
    os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", ".."))
SOURCE = os.path.join(REPO, "atlas-catalog", "src", "main", "java", "com", "atlas", "catalog",
                      "repository", "ProductRepository.java")

text = open(SOURCE, encoding="utf-8").read()
method = text.find("List<Product> searchPublic(")
if method < 0:
    sys.exit("searchPublic not found in %s" % SOURCE)
start = text.rfind('@Query(value = """', 0, method)
if start < 0:
    sys.exit("searchPublic @Query text block not found in %s" % SOURCE)
start = text.index("\n", start) + 1
end_marker = '""", nativeQuery = true)'
end = text.find(end_marker, start)
if end < 0:
    sys.exit("searchPublic @Query text block is not closed")
body = text[start:end].rstrip("\n")
lines = body.split("\n")
indent = min((len(line) - len(line.lstrip()) for line in lines if line.strip()), default=0)
if any(len(line) - len(line.lstrip()) < indent for line in lines if line.strip()):
    sys.exit("inconsistent indentation in searchPublic text block")
query = "\n".join(line[indent:] if line.strip() else "" for line in lines).rstrip()

sys.stdout.write("-- S: 현재 ProductRepository.searchPublic 질의 (EXP-126). extract-S.py로 생성한다.\n")
sys.stdout.write("-- 매개변수: :query, :minPriceWon, :maxPriceWon, :asOf, :limit\n")
sys.stdout.write(query + "\n")
