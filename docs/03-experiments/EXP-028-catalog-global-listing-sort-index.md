# EXP-028: global listing sort-key index

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**상태:** PostgreSQL 18.6 local synthetic data 측정 완료, 운영 SLA 아님

## 목적과 범위

Buyer `GET /api/products` global first-page query는 `ProductRepository.findListingPageByScope`에서 UUID sort key 생성. 대상은 seller/product UUID의 sign-bit-transformed hex. `ORDER BY seller_sort_key, product_sort_key LIMIT 101` 수행. 기존 `product_seller_idx (seller_id, product_id)`는 이 global expression order와 불일치

EXP-015의 100k Global plan: parallel sequential scan + top-N heapsort. 101행 반환 20.652 ms, 2,038 shared-hit blocks
이번 실험의 질문: ordering expression에 맞춘 B-tree의 효과. global listing filter와 keyword workload에서 plan, 시간이 바뀌는가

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

The index occupied **9,352 kB** for 100k synthetic products. This is storage only; insert/update maintenance cost was not measured

## 근거 보강

- 주장/결정: ordering expression에 맞춘 two-key B-tree가 global listing plan을 `Parallel Seq Scan`+top-N sort에서 `Index Scan`으로 바꾸고 median `5.2–7.8×` 단축
- 측정 환경/표본: macOS arm64, Colima PostgreSQL `18.6` 단일 세션, Product 100,000 / Seller 100, query당 3회 직렬 반복 후 median [min–max], warm cache, 동시 부하 0
- 가정/가설: 균일 seller 분포 / warm cache에서 expression index 이득이 유지된다는 가설, skew / 동시 트래픽은 `가정`
- 공식/재계산: `277.666 / 35.717 = 7.77×`, `241.486 / 31.816 = 7.59×`, `238.280 / 45.883 = 5.19×`; index `9,352 kB ≈ 9.1 MiB` for 100k rows
- 신뢰도/한계: SQL 실행 시간이며 HTTP latency 아님, insert/update 유지비, production skew, write throughput은 `설계상 제외`(단일 세션 SQL 시간 측정 범위)
- 참조: [capacity-claim-register](../02-decisions/capacity-claim-register.md) 쿼리 지연 근거, 용량 주장 미등록

## Interpretation and limits

- The exact two-key B-tree matches the established ordering contract
- order/cursor semantics 변경 미적용
- Seller-scoped listing은 기존 `product_seller_idx` 담당
- V1 baseline adds a separate global-order path (구 V40)
- Keyword search scans index entries until enough substring matches
- 1% case: slower than unfiltered global, better than pre-index scan+sort
- Local synthetic SQL execution time is not HTTP latency
- The workload is warm-cache, single-session, uniform seller distribution
- production data skew, concurrent traffic, write throughput는 미대표

## Reproduction

- SQL file: synthetic data 생성, repository-shaped query, candidate index 생성, 재실행
- 파일: `docs/03-experiments/EXP-028-catalog-global-listing-sort-index.sql`

## 검증 상태

- 정렬 인덱스 지연: `측정`(Product 100,000 / Seller 100, query당 3회 직렬 반복, warm cache)
- 배율: `계산`(`277.666 / 35.717 = 7.77×` 등 3쌍, index 9,352 kB)
- skew / 동시 트래픽: `가정`(균일 seller, 동시 부하 0)
- HTTP latency, 유지비, write throughput: `설계상 제외`(단일 세션 SQL 시간 범위)
- production 채택: `운영 게이트`(실데이터 분포와 유지비 확인)
