# ADR-0021: 상품 판매 상태와 채널별 주문 가능성

- 상태: 승인
- 결정: D-076
- 추적: [Issue #165](https://github.com/Neo1228/ATLAS/issues/165), [PR #166](https://github.com/Neo1228/ATLAS/pull/166)
- 요구사항: [FR-013 / BR-013 / INV-010 / Q-010](../../01-requirements/requirements-index.md)
- 관련 결정: [D-061 / D-074](../../00-governance/decision-log.md)
- 관련 ADR: [ADR-0008](ADR-0008-catalog-cart-order-boundaries.md), [ADR-0019](ADR-0019-seller-product-categories.md)

## 배경

- Catalog에는 Product, Seller-SKU 존재, 전체 판매 중단과 경로별 제한 상태는 부재
- Category는 탐색 분류, 판매 가능 여부와 무관
- Inventory는 수량 예약과 보존 담당, 판매 노출 정책 소유 범위 밖

## 결정

- Catalog Product의 전역 상태: `ACTIVE` / `INACTIVE`, 채널별 가용 여부 별도
- 현재 채널 범위: `ONLINE_STORE`, `CAMPAIGN` / 범용 channel registry 미도입
- 신규 Product와 channel availability 도입 이전 Product의 기본값: `ACTIVE`, 두 채널 모두 사용 허용
- `INACTIVE`는 모든 채널 차단, 채널별 비활성은 해당 채널만 차단
- Seller는 Product 상태와 채널별 가용 여부 변경 허용
- 공개 `GET /api/products`는 `ACTIVE` + `ONLINE_STORE` 상품만 노출
  - sellerId filter 포함
  - 상세 조회도 같은 조건
- Seller 관리 `GET /api/sellers/{sellerId}/products`는 모든 상태 노출
- Catalog Service는 주문 가능 여부의 단일 판정 경로
- 다른 모듈은 공개 Service/DTO 계약만 사용, Catalog persistence 직접 참조 금지
- `CatalogResponse.SellerSku` 형식 유지
- Cart checkout, Reorder 처리 순서
  - 전체 SKU 확인 후 Order 생성
  - 재고 예약과 멱등 기록
  - Cart 변경
- 신규 비가용 요청은 전체 거절
- Campaign 생성, 오픈, 신규 queue 진입 시 `CAMPAIGN` 가용 여부 확인
- 기존 idempotency key는 기존 ticket 재생, 상품 비가용 시 신규 ticket 미생성
- 기존 admitted ticket의 상품 비가용 상태에서 Campaign 주문 시도 시
  - slot 해제와 `CHECKOUT_FAILED` commit
  - `PRODUCT_NOT_ORDERABLE` HTTP 409 반환
  - 재시도 ticket 미생성, 재판매 후 새 ticket/key 사용
- Product 상태 변경은 기존 `RESERVED` / `PAID` Order, Inventory reservation, Payment, Settlement에 변경·취소 미적용
- V19에서 Product 상태, `product_channel_availability` 추가, 기존 Product마다 두 채널 `available=true` row backfill
- 새 목록 cursor v3: 공개 조회와 Seller 관리 scope 바인딩
- 기존 v1/v2: scope 미포함 legacy cursor로 수용
- 신규 v3의 scope 간 재사용: `INVALID_REQUEST`
- 신규 검색, cache, broker, index 미도입
- 공개 목록 query 계획과 대표 데이터에서 필요성 확인 시 index 검토

## 근거와 대안

| 선택 | 대안 | 이유, 절충 |
|---|---|---|
| 전역 상태와 채널별 가용성 분리 | 하나의 `isActive` flag | 상품 전체 중단과 경로별 제한 구분. 두 경로의 현재 요구에 한정 |
| Catalog 소유 | Order/Inventory 상태에 판매 flag 추가 | 상품 수명주기 단일 소유자 유지, 재고 수량 의미와 분리 |
| 채널 가용 테이블 | `Product`의 채널별 boolean column | channel/value 명시, 도입 시 기존 상품 동일 규칙 초기화(현재 `V1__baseline.sql`), 현 채널 수만 고려 |
| 비가용 신규 진입 거절, 기존 주문 보존 | 주문, ticket 일괄 취소 | 예약·결제 경계 소급 변경 없이 새 거래 진입만 차단 |
| PostgreSQL 단일 모듈 경로 | Search, cache, broker 도입 | 외부 서비스 필요성 입증 실측 자료 부재 |

## 데이터 흐름

```mermaid
flowchart LR
    Seller[Seller 상태 변경] --> Catalog[Catalog Product 상태와 채널 가용성]
    Catalog --> Public[공개 목록·상세: ACTIVE + ONLINE_STORE]
    Catalog --> Cart[Cart checkout·Reorder: ONLINE_STORE 검사]
    Catalog --> Admission[Campaign·queue 진입: CAMPAIGN 검사]
    Catalog --> CampaignOrder[Campaign 주문 시작: CAMPAIGN 재검사]
    CampaignOrder -->|가능| Order[Order 생성 후 Inventory 예약]
    CampaignOrder -->|불가| Release[Queue slot 해제·CHECKOUT_FAILED commit]
    Release --> Conflict[HTTP 409 PRODUCT_NOT_ORDERABLE]
```

## 용량 가정

- 프로필: `P2` / `S2` — 결정 기준 프로필, 측정 아님; 판매 가능 판정은 주문 경로의 읽기 1회 추가
- 문서 조건: `S2` 읽기 5,000 RPS / 주문 50 TPS(1:100), 캠페인 예산; 판정 호출은 주문당 1회 → 추가 읽기 50/s = 읽기 예산의 1%
- 산정: `C = 5,000 × p95`, p95 측정 0건 → in-flight 산출 불가; 주문 경로는 `50 TPS × 판정 1회 = 50/s`
- 신뢰도: 목표 / 추정(DB 실행 계획 / latency / 처리용량 미실측); 누락 가정: p95, 캠페인 재검사 빈도, index / cache 미도입
- 상세: [capacity-claim-register](../capacity-claim-register.md#5-문서별-등록)

## 결과와 한계

- 페이지 채널 목록: 대상 Product ID 묶음 조회, Product별 lazy query 방지
- DB 실행 계획, latency, 처리용량 개선: 미실측
- Product, Seller 목록, 공개 조회 응답 확장
- `CatalogResponse.SellerSku`와 기존 OrderItem snapshot 유지
- 가용성 확인: 신규 구매 진입 시점
- 상태 변경과 구매 경합 시 강한 serialization 미보장
- 동시 비활성화 정책: 별도 검증 대상
- `sellerId`: 데이터 식별자, 인증, 인가, tenant isolation 미해당
- 미지원 범위
  - `DRAFT`, `ARCHIVED`, 예약판매
  - variant별 채널 게시, 재고 기반 자동 비활성화
  - campaign 자동 종료, 기존 ticket 일괄 취소
- 규모 주장 미포함
  - 사용자 수, traffic, RPS/TPS
  - 운영 용량, SLO
- 이 변경은 부하 시험 대상 제외
- 검증 환경: macOS 27.2 arm64, JDK 25.0.5, Colima, PostgreSQL 18.6 Testcontainers
- `./gradlew --no-daemon --rerun-tasks check :Atlas-application:bootJar` 통과
- 결과: 38 suites, 196 tests
- 실패, 오류, skip: 0

## 참고 자료

- [REF-122](../../00-governance/reference-register.md): Shopify의 Product status와 sales-channel availability 구분 사례
- Shopify 고유 상태·정책은 ATLAS에 미복사, 구분 방식만 비교

## 검증 상태

- `측정`: `check :Atlas-application:bootJar` 38 suites / 196 tests, 실패 0
- `계산`: 판정 읽기 50/s, 읽기 예산 5,000 RPS의 1%
- `가정`: p95, 캠페인 재검사 빈도, index / cache 미도입
- `설계상 제외`: DB 실행 계획과 latency, 처리용량, 규모와 SLO 주장

## 정정

- 정정: 구 `SellerSkuResponse`는 현재 `CatalogResponse.SellerSku`
