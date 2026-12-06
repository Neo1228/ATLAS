# ADR-0036: Catalog 상품 목록의 SKU 유효 가격 범위 필터

- 상태: 채택
- 날짜: 2026-11-17
- 관련 이슈: [#289](https://github.com/Neo1228/ATLAS/issues/289)
- 관련 결정: D-078, D-092, D-094

## 맥락

- Buyer catalog browse의 category, keyword, bounded cursor 제공. 가격 범위 부재
- ProductListingResponse의 단일 상품 다중 Seller SKU variant 반환
- SKU별 regular price와 기간 한정 sale price 보유
- ProductService effectivePriceAt 규칙과 filter 가격 계산 불일치 시 search result와 표시 가격 차이
- 페이지 조회 후 메모리 필터링 시 page 누락, 빈 결과

## 결정

- **범위 계약**: public GET /api/products의 optional minPriceWon/maxPriceWon 추가. 음수 값, minPriceWon > maxPriceWon은 INVALID_REQUEST 거부
- **SKU 유효 가격**: 요청 단위 asOf Instant 1회 캡처, SQL filter와 반환 `CatalogResponse.SellerSku` 공유
  - sale_price_won 존재 및 sale_starts_at <= asOf < sale_ends_at 시 sale price
  - 그 외 regular price, 시작 시각 포함, 종료 시각 제외
- **상품 포함 규칙**: 상품 SKU 중 1개 이상의 effective price가 inclusive bounds 내 포함 시 상품 포함. 응답 variants는 기존처럼 상품 전체 SKU 반환
  - campaign admission price, inventory availability의 catalog filter 암묵 혼합 배제
- **Database-side filtering**: effective SKU price CTE/EXISTS predicate 우선 적용
  - UUID seller/product cursor predicate보다 선행, DB LIMIT 이전 범위 제한
  - 기존 seller/product natural ordering 유지
- **Cursor scope binding**: v5 cursor의 seller/category/keyword, min/max bounds 보존
  - 다른 bounds로 cursor 재사용 시 INVALID_REQUEST
  - v1–v4 cursor는 가격 filter 부재 요청의 계속 읽기 가능, 다음 응답부터 v5 발급
- **Seller management 경로**: seller 관리 API의 price filter 미추가, buyer browse만 적용

## 결과

- Buyer의 일정 budget 범위 상품 필터링: DB pagination 이전 적용
- active sale 기간 effective promotional price 기준 검색
- 같은 cursor의 변경된 price bounds 재사용 시 페이지 건너뛰기, 중복 방지
- 범위 내 SKU 1개 상품도 결과 포함, 응답에는 전체 variants 유지
- UI의 variant별 표시 가격 계속 사용
- inventory stock 상태, campaign-specific price는 이 API의 가격 의미 아님
- 가격 필터는 읽기 전용, cart/inventory/order/payment/settlement 미수정

## 데이터 흐름

```mermaid
flowchart LR
    A[Buyer category/keyword + min/max] --> B[Capture request asOf]
    B --> C[SQL effective SKU price predicate]
    C --> D[Existing UUID seller/product cursor order]
    D --> E[Page of products + all SKU variants]
    F[Sale startsAt <= asOf < endsAt] --> C
    E -. no writes .-> G[Cart / inventory / order / payment / ledger]
```

## 검증 기준

- lower-only, upper-only, inclusive two-sided bounds와 negative/reversed input 검증
- active, future, expired sale window별 effective price filter와 regular/sale price 선택 규칙 일치
- SKU 1개 이상 범위 진입 시 product 포함, pagination/cursor의 filter 조건 안정성
- same asOf의 결과 filter, response variant effectivePriceWon 공유
- ProductService cursor migration, Controller parameter binding 통과
- PostgreSQL catalog integration checks 통과
