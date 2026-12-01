# EXP-028: global listing sort-key index

**상태:** PostgreSQL 18.6 local synthetic data 측정 완료, 운영 SLA 아님

## 목적과 범위

Buyer `GET /api/products` global first-page query는 `ProductRepository.findListingPageByScope`에서 UUID sort key를 생성한다. 대상은 seller/product UUID의 sign-bit-transformed hex. `ORDER BY seller_sort_key, product_sort_key LIMIT 101`을 수행한다. 기존 `product_seller_idx (seller_id, product_id)`는 이 global expression order와 불일치.

EXP-015의 100k Global plan: parallel sequential scan + top-N heapsort. 101행 반환 20.652 ms, 2,038 shared-hit blocks.
이번 실험의 질문: ordering expression에 맞춘 B-tree의 효과. global listing filter와 keyword workload에서 plan, 시간이 바뀌는가.

## 환경·데이터·workload

- macOS arm64, Colima disposable PostgreSQL 18.6 container, 단일 세션, image defaults
- 100,000 Product와 100 Seller; 모든 Product `ACTIVE`, `ONLINE_STORE` available, Product당 Seller-SKU 1개
- Keyword distribution: `broad` 10%, `needle` 1%. No category assignment; no price bounds; first page limit 101
- Exact repository-shaped CTE, UUID expression sort keys
- online-channel `EXISTS`, substring `position()` filter, `LIMIT`
- Baseline plan/timing: index absent
- Candidate expression index 생성, `ANALYZE`, 같은 세 query 반복
- 3 serial repetitions per query after seed; report median and [min–max]
- Shared cache warm after first run
- Concurrent load 0

## 결과

| Workload | Before: Seq Scan + sort | After: expression index | Median reduction |
|---|---:|---:|---:|
| Global, no keyword | 277.666 ms [253.674–289.980] | 35.717 ms [25.219–45.695] | 7.8× |
| `broad` (10%) | 241.486 ms [229.246–307.392] | 31.816 ms [25.256–36.940] | 7.6× |
| `needle` (1%) | 238.280 ms [223.249–256.797] | 45.883 ms [44.241–50.776] | 5.2× |

The no-keyword plan changes from `Parallel Seq Scan on product` + top-N `Sort` to `Index Scan using product_listing_sort_idx`; the sort disappears. The keyword cases also use ordered access but still filter candidates through `position()`.

The index occupied **9,352 kB** for 100k synthetic products. This is storage only; insert/update maintenance cost was not measured.

## Interpretation and limits

- The exact two-key B-tree matches the established ordering contract
- order/cursor semantics 변경 미적용
- Seller-scoped listing은 기존 `product_seller_idx` 담당
- V40 adds a separate global-order path
- Keyword search scans index entries until enough substring matches
- 1% case: slower than unfiltered global, better than pre-index scan+sort
- Local synthetic SQL execution time is not HTTP latency
- The workload is warm-cache, single-session, uniform seller distribution
- production data skew, concurrent traffic, write throughput는 미대표

## Reproduction

- SQL file: synthetic data 생성, repository-shaped query, candidate index 생성, 재실행
- 파일: `docs/03-experiments/EXP-028-catalog-global-listing-sort-index.sql`
