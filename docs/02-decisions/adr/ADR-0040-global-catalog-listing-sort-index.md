# ADR-0040: Global listing UUID 정렬 index

- 상태: Accepted(구현 완료)
- 날짜: 2026-11-17
- 추적: [Issue #305](https://github.com/Neo1228/ATLAS/issues/305)

## 맥락

- Buyer `GET /api/products` global listing은 `ProductRepository.findListingPageByScope` 사용
- `(seller_id, product_id)`의 Java UUID 자연 정렬 순서 변환
- Keyset cursor, `ORDER BY`의 두 표현식 사용
- seller key: `encode(set_byte(set_byte(uuid_send(seller_id), ...), ...), 'hex') COLLATE "C"`
- product key: 같은 표현식의 `product_id` 적용
- 기존 `product_seller_idx (seller_id, product_id)`의 Seller equality filter 적합, unconstrained global seller scope computed order 미제공
- EXP-015 100k Global plan: parallel sequential scan + top-N heapsort
- 101행 반환 20.652 ms / 2,038 shared hits
- EXP-015 100k p95: global 20.433 ms, broad 19.699 ms, needle 17.937 ms
- EXP-018 fuller listing query: warm-cache 100k dataset 3-branch catalog plans median
- no keyword 221.708 ms, broad 210.852 ms, needle 209.526 ms
- 이 값들은 이전 plan baseline, HTTP SLO 아님

## 결정

- `V1__baseline.sql`에 `product_listing_sort_idx` B-tree를 `product`에 생성(구 V40 migration은 baseline에 squash)
- Index key의 query `seller_sort_key`, `product_sort_key` 표현식 순서, collation 동일
- query order/cursor 계약 유지, PostgreSQL ordered index scan `LIMIT` 도달
- Seller-scoped listing의 baseline `product_seller_idx` 계속 사용
- Keyword, category, channel, price semantics 유지

## 대안과 절충

- **Raw `(seller_id, product_id)` index만 사용**: 기존 `product_seller_idx` 보유
  - transformed Java UUID order와 표현식 차이, global sort 직접 사용 불가
- **UUID order 변경, raw UUID B-tree 사용**: cursor ordering contract 변경
  - 기존 clients/cursors, tests 영향, 미선택
- **Materialized/generated sort-key columns**: 쓰기 경로, schema 확장, key derivation DB 복제 수반
  - Exact expression index의 동일 결과, 낮은 변경량 확보, 우선순위 배제
- **Substring search index**: `position(:keyword in lower(name))`의 trigram/substring access path 부재
  - 별도 search design, write cost 수반, 이번 변경은 정렬 bottleneck 한정

- Expression index의 product insert, seller/product key 변경 시 유지비, cache/storage 비용 추가
- 100k synthetic products 측정 index size 9,352 kB
- Insert/write amplification은 `설계상 제외`, 운영 write 비용 수치 주장 배제
- Migration은 regular `CREATE INDEX`, 대형 production table의 build/lock 영향, 배포 시간 사전 평가

## 결과와 한계

- EXP-028 100k product synthetic workload, 단일 PostgreSQL 18.6 session
- warm cache, `LIMIT 101` exact-order index 전후 median

| workload | index 전 | index 후 | 개선 배율 |
| --- | ---: | ---: | ---: |
| global, no keyword | 277.666 ms [253.674–289.980] | 35.717 ms [25.219–45.695] | 7.8× |
| broad substring (10%) | 241.486 ms [229.246–307.392] | 31.816 ms [25.256–36.940] | 7.6× |
| needle substring (1%) | 238.280 ms [223.249–256.797] | 45.883 ms [44.241–50.776] | 5.2× |

- No-keyword first page plan의 parallel seq scan + top-N sort → `Index Scan using product_listing_sort_idx`, no sort 전환
- Query의 substring keyword candidate filter
- selective term의 ordered index entry 추가 방문, full-text index 아님
- Measurements는 SQL-only, synthetic, cache-warm, single-session
- HTTP latency, concurrent workload, production skew, write throughput은 `설계상 제외`
- 결과의 production capacity/SLO 해석 배제

## 검증 상태

- `측정`: EXP-028 100k synthetic, 단일 PG 18.6, warm cache, global no keyword 277.666→35.717 ms
- `계산`: 개선 7.8×, 7.6×, 5.2×, index size 9,352 kB
- `가정`: SQL-only, synthetic, cache-warm, single-session
- `설계상 제외`: HTTP latency, concurrent workload, production skew, write throughput
- `측정`: `ProductListingSortIndexIntegrationTest`와 `ProductListingSellerScopePlanIntegrationTest` 통과

## 후속 수정: seller-scoped 경로 (#307)

- index 적용 직후 seller-scoped listing의 같은 query 공유 문제
- seller scope `seller_sort_key` 상수, `ORDER BY p.seller_sort_key, p.product_sort_key` 잔존
- leading key `seller_sort_key` baseline index, `seller_id = ?` equality 결합 불가
- 로컬 합성 측정(100 seller, 100k Product, warm cache, first page)

| seller-scoped first page | plan | time |
| --- | --- | ---: |
| index 이전 | `product_seller_idx` + Sort | 2.469 ms |
| index 적용 후 | `product_listing_sort_idx` ordered scan | 21.008 ms |
| 조건부 `ORDER BY` 적용 | `product_seller_idx` + Sort | 1.929 ms |

- 수정: seller scope 상수 seller key의 `ORDER BY` 제거

```sql
ORDER BY CASE WHEN CAST(:sellerId AS uuid) IS NOT NULL THEN NULL ELSE p.seller_sort_key END,
         p.product_sort_key
```

- seller key 동일 값, 정렬 결과 완전 동일(row-by-row 비교 mismatch 0), global 경로 baseline index 계속 사용
- 이 수정으로 index 이점의 global/cross-seller listing 한정, seller 화면 기존 access path 유지

## 검증

- `ProductListingSortIndexIntegrationTest`: 100k products + online availability, `EXPLAIN` first/cursor pages
  - both `product_listing_sort_idx` 사용, `Sort`/`Seq Scan on product` 회피
- seller-scope plan 회귀 테스트: seller 경로의 `product_listing_sort_idx`/`Seq Scan` 미사용, 조건부 `ORDER BY` 기존 정렬 동일 검증
- `CatalogIntegrationTest`, catalog cursor/filter tests의 page order, cursor continuation, price bounds 검증
- channel visibility 불변성 검증
- Reproduction SQL: [EXP-028](../../03-experiments/EXP-028-catalog-global-listing-sort-index.md)
