# EXP-031: 공개 상품 존재 확인 비용

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

**상태:** PostgreSQL 18.6 로컬 합성 측정, 운영 SLA 미해당

## 목적과 범위

- 대상 endpoint: `GET /api/products/{productId}/reviews`
- 대상 endpoint: `POST /api/buyers/{buyerRef}/wishlist/products/{productId}`
- 두 endpoint의 필요 조건: 상품 존재와 공개 구매 가능 여부 확인
- 변경 전 동작: `ProductService.findProduct` 호출로 상품 상세 조립 후 결과 폐기
  - 조립 범위: 상품 row + channel availability, SKU 변형 목록, 카테고리 배정
- 이 실험의 측정 대상: 존재 확인 비용 차이 한정

## 환경·데이터·workload

- PostgreSQL 18.6 disposable container, 단일 세션, image 기본 설정
- 100,000 Product, Product당 SKU 5개(총 500,000)
- 카테고리 배정 1건(총 100,000), channel availability 2행
- 측정 대상: 상품 1건 (A) `SELECT EXISTS(...)` 단일 조회, (B) 기존 상세 조립 3개 조회
- `EXPLAIN (ANALYZE, SUMMARY)` 1회 warm-cache 실행

## 결과

| 경로 | round trip | SQL 실행 시간 |
| --- | ---: | ---: |
| A. 변경 후 `EXISTS` (product + ONLINE_STORE availability) | 1 | **0.064 ms** |
| B-1. 변경 전 상품 row + channel availability | 1 | 0.045 ms |
| B-2. 변경 전 SKU 변형 목록 | 1 | 0.200 ms |
| B-3. 변경 전 카테고리 배정 | 1 | 0.044 ms |
| **B 합계** | **3** | **0.289 ms** |

## 해석과 한계

- SQL 시간 기준 약 4.5배 차이, round trip 3회 → 1회 감소
- 절대값이 작은 이유: 두 경로 모두 인덱스 단일 조회
- 이 표에 미포함된 차이가 더 큰 지점
  - 변경 전 경로의 JPA entity hydration, `@ElementCollection` channel map 로딩
  - 변경 전 경로의 SKU 응답 변환, 정렬과 카테고리 정렬
  - 버려질 `ProductListingResponse` 조립
  - 이 실험의 JVM/ORM 비용은 `설계상 제외`, 배수 주장 배제
- 리뷰 목록 응답: 여전히 `product_review` 집계(`summary`) 조회 포함
- 이 변경의 제거 범위: 그 앞단의 불필요한 상세 조립 한정
- 로컬 단일 세션 측정, HTTP latency, 동시 부하, 운영 분포 일반화 불가

## 검증 상태

- `측정`: 로컬 단일 세션, `EXISTS` 0.064 ms / B 합계 0.289 ms, round trip 3→1
- `계산`: SQL 시간 약 4.5배 차이
- `가정`: 두 경로 모두 인덱스 단일 조회, 절대값 소규모
- `설계상 제외`: JVM/ORM 비용, HTTP latency, 동시 부하, 운영 분포

## 재현

`docs/03-experiments/EXP-031-public-product-existence-check.sql`
