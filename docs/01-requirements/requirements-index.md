# 요구사항 인덱스

ATLAS의 기능과 비기능 요구사항과 업무 규칙, 미결정 질문을 상태와 연결 근거와 함께 모은 색인. 처음 읽는 사람은 표의 `상태`와 `연결` 열로 구현 여부와 결정 기록을 함께 확인.

표기:

- FR: 기능 요구사항
- NFR: 비기능 요구사항
- BR: 업무 규칙
- INV: 도메인 불변조건
- Q: 미결정 질문
- D: 결정 로그
- ADR: 설계 결정 기록
- EXP: 실험 기록
- Gate 2: 판매 시작 후 admission부터 결제 결과까지 전체 Buyer 흐름을 검증하는 단계(D-018/D-031)

- 승인 기준: FR-001/FR-002/NFR-002의 Gate 2 Buyer 흐름. Seller-SKU 공유 재고와 전역 FIFO는 [D-049](../00-governance/decision-log.md), V6 새로 시작 안전 조건은 [D-055](../00-governance/decision-log.md) 참조
- 변경 원칙: Gate 2 기준 소급 변경 금지
- D-060의 단일 Seller Cart는 당시 범위 기록
  - 현재 Buyer-wide Cart 및 Seller별 주문은 [D-071](../00-governance/decision-log.md) 및 [ADR-0016](../02-decisions/adr/ADR-0016-buyer-wide-cart-multi-seller-checkout.md) 기준
  - Gate 2 baseline은 과거 검증 기준으로 보존
- 미결 정책과 가정은 아래 [Q 목록](#assumptions-and-open-questions)에 기록

| ID | 유형 | 상태 | 요구사항 | 우선순위 | 연결 |
|---|---|---|---|---|---|
| FR-001 | 기능 | ✓ Gate 2 기준 | Seller 소유 SKU. Campaign은 Seller-SKU를 참조해 재고와 FIFO/K 공유. 초기… | 미정 | 링크 상세 |
| FR-002 | 기능 | ✓ PayPal Sandbox 구현 | 재고 hold 이후 PayPal buyer approval 및 authorization/capture… | P1 | [FR-017/BR-017/INV-014](requirements-index.md) |
| FR-003 | 기능 | ✓ 구현 | 링크 상세 | P1 | [Q-006](#assumptions-and-open-questions) |
| FR-004 | 기능 | ✓ PR #90 초기 기준; SKU 정책 소유는 D-061로 조정 | Seller UUID와 V6 clean-start 조건 유지. 당시 Seller-SKU 등록이… | 미정 | [D-049/D-055/D-061](../00-governance/decision-log.md) |
| FR-005 | 기능 | ✓ 구현과 PostgreSQL CI 통과 (PR #150) | Buyer당 Cart 1개. Line key는 `(sellerId, skuId)`. Checkout은… | PostgreSQL CI 통과 | [D-060/D-071](../00-governance/decision-log.md) |
| FR-006 | 기능 | ✓ 2차 구현 기준 | Buyer는 이전 terminal Cart Order에서 Reorder 가능. 원본 Order 불변. 현재… | 미정 | [Q-011/Q-012](#assumptions-and-open-questions) |
| FR-007 | 기능 | ✓ 구현과 PostgreSQL Testcontainers/full check 통과 | 결제 완료된 모든 PurchaseOrder에 `OrderFulfillment` 1건 생성. 결제와 재고… | PostgreSQL Testcontainers 대상 57 tests; 전체 Gradle check 154… | [D-065/D-073](../00-governance/decision-log.md) |
| FR-008 | 기능 | ✓ 구현과 PostgreSQL 동시성 통합 테스트 및 PR CI 통과 (PR #153) | Pre-shipment refund는 기존 경계 유지. Delivered return은 Seller… | PostgreSQL Testcontainers 통합 테스트와 PR CI 통과 | [D-068/D-071](../00-governance/decision-log.md) |
| FR-009 | 기능 | ✓ 구현과 PostgreSQL CI 통과 (PR #130) | Seller는 SKU별 signed capacity delta와 reason으로 재고를 정정. Same… | PostgreSQL CI 통과 | [BR-009/INV-006](#business-rules-and-domain-invariants) |
| FR-010 | 기능 | 대체됨과 역사 기록 | [FR-002/FR-017](requirements-index.md) | — | [D-070](../00-governance/decision-log.md) |
| FR-011 | 기능 | ✓ 구현과 PostgreSQL Testcontainers 통합 검증 | Seller 소유 fulfillment location의 code/name, non-negative… | PostgreSQL Testcontainers 통합 테스트 7건과 실패 0건. 동시… | [D-072](../00-governance/decision-log.md) |
| FR-012 | 기능 | ✓ 구현과 PostgreSQL 통합 검증 완료 | Seller는 Seller-owned single-parent `ProductCategory` tree… | PostgreSQL Testcontainers… | [D-077/D-083](../00-governance/decision-log.md) |
| FR-013 | 기능 | ✓ PostgreSQL Testcontainers/full Gradle check 통과: 38 suites… | Catalog Product는 전역 `ACTIVE`/`INACTIVE`와… | PostgreSQL Testcontainers + 전체 Gradle check: 38 suites, 196… | [Q-010](#assumptions-and-open-questions) |
| FR-014 | 기능 | ✓ local PostgreSQL Testcontainers/full Gradle check 통과: 42… | Seller는 SKU별 기간 한정 sale price 설정, 교체와 취소. Cart는 현재… | 미정 | [BR-014/INV-011](requirements-index.md) |
| FR-015 | 기능 | ✓ 구현 | Seller는 기간 한정 fixed-amount coupon을 관리. Checkout은… | JDK 25 + local PostgreSQL Testcontainers full Gradle check… | [BR-015/INV-012](requirements-index.md) |
| FR-016 | 기능 | ✓ 구현 | Seller는 선택적으로 전체 사용 한도를 설정하고 예약, 사용 완료와 잔여 횟수를 조회. 사용량 제한… | 링크 상세 | [BR-016/INV-013](requirements-index.md) |
| FR-017 | 기능 | ✓ 구현 | PayPal Sandbox buyer approval 및… | P1 | [BR-017/INV-014](requirements-index.md) |
| FR-018 | 기능 | ✓ 구현과 PostgreSQL 통합 검증 완료 | 링크 상세 | P1 | [BR-018/INV-015](#업무-규칙과-도메인-불변조건) |
| FR-019 | 기능 | ✓ 로컬 `check`, PostgreSQL 및 실제 PayPal Sandbox 앱 전체 E2E 검증… | 링크 상세 | P1 | 링크 상세 |
| FR-020 | 기능 | ✓ 구현 | 상품 관련도 검색 `GET /api/products/search`. DB의 LC_CTYPE에 의존하지 않는… | 미정 | [D-188](../00-governance/decision-log.md) |
| FR-021 | 기능 | ✓ 구현(선택 기능, 기본 꺼짐) | Buyer 대화형 쇼핑 비서 `POST… | 미정 | [BR-020](#업무-규칙과-도메인-불변조건) |
| FR-022 | 기능 | ✓ 구현(LLM 검토 층은 기본 꺼짐) | Seller 반품 권고 `POST /api/sellers/{sellerId}/orders/{orde… | 미정 | [BR-020](#업무-규칙과-도메인-불변조건) |
| FR-023 | 기능 | ✓ 구현 | PayPal 쪽에서 시작된 환불과 capture 역전은 기존 환불 분개로 Seller에게서 공제.… | P1 | [D-191](../00-governance/decision-log.md) |
| FR-024 | 기능 | ✓ 구현 | 정지, 폐쇄된 Seller는 판매, 결제 제출과 지급 송금이 차단. 결제 완료 주문은 운영자가 Seller… | P1 | [D-192](../00-governance/decision-log.md) |
| FR-025 | 기능 | ✓ 구현 | Buyer 한 명의 미결 checkout은 1건, 예약 수량 합은 50개로 제한. 서버가 cart 잠금 확인 | 미정 | [D-193](../00-governance/decision-log.md) |
| NFR-001 | 비기능 | ✓ 구현 | Authenticated Buyer, Seller 간 데이터와 권한 격리. `buyerRef`… | P1 | [BR-018/INV-015](#업무-규칙과-도메인-불변조건) |
| NFR-002 | 비기능 | ✓ Gate 2 보고 profile | 전체 Buyer 흐름의 60분 합성 session 10,000건 기준 부하와 2배와 4배 비교 부하 기록.… | 미정 | [Q-008](#assumptions-and-open-questions) |

표 상세:

**FR-001** — 요구사항

Seller 소유 SKU.
Campaign은 Seller-SKU를 참조해 재고와 FIFO/K 공유.
초기 시나리오는 수량형 SKU, 예약당 1개, 판매 시작 뒤 적격 요청만 대기열 진입.

`sellerId`는 데이터 식별자이며 인증 수단으로 사용 금지

**FR-001** — 연결

[Q-002/Q-003/Q-007/Q-010](#assumptions-and-open-questions), [BR-001/002](#business-rules-and-domain-invariants), [Issue #89](https://github.com/Neo1228/ATLAS/issues/89)

**FR-002** — 요구사항

재고 hold 이후 PayPal buyer approval 및 authorization/capture 수행.
확인된 capture만 재고 claim.
응답이 불명확하면 같은 payment attempt와 hold를 유지하고 provider 상태를 재조정.

주문과 정산 원장은 KRW, PayPal 요청은 ADR-0030의 고정 USD 환율 스냅샷 사용.
PayPal credential 또는 선택한 환율 provider의 유효한 최신 quote가 없으면 요청 거절.
기본 BOK ECOS는 API key 필요, local/Sandbox는 무가입 Frankfurter를 명시 선택 가능

**FR-002** — 연결

[FR-017/BR-017/INV-014](requirements-index.md), [Q-004/Q-005/Q-008](#assumptions-and-open-questions), [D-081/D-128](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md)
[ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md), [ADR-0065](../02-decisions/adr/ADR-0065-frankfurter-sandbox-fx-provider.md), [Issue #191](https://github.com/Neo1228/ATLAS/issues/191)

**FR-003** — 요구사항

확인된 `CAPTURED` attempt의 OrderItem snapshot gross KRW를 `PSP_CLEARING` 차변과 `SELLER_PAYABLE
` 대변으로 기록.
Seller는 `recorded_at` 기준 `[from,to)` read-only statement 조회.

BuyerCheckout capture는 Seller별 allocation, capture는 양수, local refund reversal은 음수.
PSP/bank reconciliation, fee, reserve와 회계 정정 정책은 [Q-006](#assumptions-and-open-questions)에 기록

**FR-003** — 연결

[Q-006](#assumptions-and-open-questions), [D-066/D-068/D-075/D-081](../00-governance/decision-log.md), [ADR-0011](../02-decisions/adr/ADR-0011-gross-capture-settlement-ledger.md), [ADR-0013](../02-decisions/adr/ADR-0013-pre-shipment-refund-recording.md)
[ADR-0020](../02-decisions/adr/ADR-0020-seller-settlement-statement.md), [Issue #115](https://github.com/Neo1228/ATLAS/issues/115), [Issue #163](https://github.com/Neo1228/ATLAS/issues/163)

**FR-004** — 요구사항

Seller UUID와 V6 clean-start 조건 유지.
당시 Seller-SKU 등록이 `initialStock`과 전역 K를 설정했으나, D-061에 따라 Catalog는 Product/SKU를
Admission은 queue K policy를 소유.

V1–V5 application table에 행이 있으면 DDL 전 실패; data mapping/backfill 미수행.
`sellerId`는 인증과 인가 수단에서 제외

**FR-004** — 연결

[D-049/D-055/D-061](../00-governance/decision-log.md), [Q-002/Q-003/Q-007](#assumptions-and-open-questions), [Issue #89](https://github.com/Neo1228/ATLAS/issues/89)

**FR-005** — 요구사항

Buyer당 Cart 1개.
Line key는 `(sellerId, skuId)`.
Checkout은 `BuyerCheckout` 1건과 Seller별 `PurchaseOrder` 1건씩 생성.

현재 가격과 상품 정보를 OrderItem에 snapshot하고 모든 Seller의 재고를 하나의 transaction에서 예약.
결제 attempt 및 capture는 checkout당 1회.
Campaign은 별도 경로

**FR-005** — 연결

[D-060/D-071](../00-governance/decision-log.md), [ADR-0016](../02-decisions/adr/ADR-0016-buyer-wide-cart-multi-seller-checkout.md), [BR-004/INV-004](#business-rules-and-domain-invariants), [Issue #148](https://github.com/Neo1228/ATLAS/issues/148)
[PR #150](https://github.com/Neo1228/ATLAS/pull/150), [Backend CI](https://github.com/Neo1228/ATLAS/actions/runs/42181356177)

**FR-006** — 요구사항

Buyer는 이전 terminal Cart Order에서 Reorder 가능.
원본 Order 불변.
현재 Product/SKU와 stock을 일괄 확인하고 Idempotency-Key로 Cart merge 기록.

기존 Cart가 비어 있지 않으면 명시적 확인 후 같은 SKU quantity 합산, 다른 line 유지.
누락과 판매 불가 SKU가 있으면 Cart 변경 없이 전체 거절.
Reorder 자체는 재고 예약 비대상

**FR-006** — 연결

[Q-011/Q-012](#assumptions-and-open-questions), [BR-005/INV-005](#business-rules-and-domain-invariants), [D-063](../00-governance/decision-log.md), [Issue #113](https://github.com/Neo1228/ATLAS/issues/113)

**FR-007** — 요구사항

결제 완료된 모든 PurchaseOrder에 `OrderFulfillment` 1건 생성.
결제와 재고 claim transaction에서 `UNFULFILLED`로 시작하고 Seller가 이행을 시작하면 `IN_PROGRESS`.
실제 출고마다 `Shipment`를 기록하며 여러 Shipment에 OrderItem 수량 분할 가능.

line별 `출고 누계 + 배송 전 직접 환불 수량 <= 주문 수량`.
OrderItem seller와 PurchaseOrder seller는 V17 composite FK 및 service가 일치 검증.
Summary는 `UNFULFILLED → IN_PROGRESS → PARTIALLY_SHIPPED → SHIPPED → DELIVERED`; 각 Shipme

nt는 `SHIPPED → DELIVERED`.
외부 carrier 연동 미지원

**FR-007** — 우선순위

PostgreSQL Testcontainers 대상 57 tests; 전체 Gradle check 154 tests/0 failures; bootJar 통과.
GitHub CI 별도 확인

**FR-007** — 연결

[D-065/D-073](../00-governance/decision-log.md), [ADR-0010](../02-decisions/adr/ADR-0010-order-fulfillment-lifecycle.md), [ADR-0018](../02-decisions/adr/ADR-0018-seller-order-shipments.md), [Issue #117](https://github.com/Neo1228/ATLAS/issues/117)
[PR #118](https://github.com/Neo1228/ATLAS/pull/118)

**FR-008** — 요구사항

Pre-shipment refund는 기존 경계 유지.
Delivered return은 Seller receipt 후 OrderItem별 PASSED/FAILED 검수.
PASSED 수량만 local refund/restock, FAILED 수량은 claimed 유지.

Idempotent; 재검수, write-off 및 임의 return window 미지원

**FR-008** — 연결

[D-068/D-071](../00-governance/decision-log.md), [ADR-0013](../02-decisions/adr/ADR-0013-pre-shipment-refund-recording.md), [ADR-0016](../02-decisions/adr/ADR-0016-buyer-wide-cart-multi-seller-checkout.md), [Issue #148](https://github.com/Neo1228/ATLAS/issues/148)
[PR #150](https://github.com/Neo1228/ATLAS/pull/150), [Issue #151](https://github.com/Neo1228/ATLAS/issues/151), [PR #153](https://github.com/Neo1228/ATLAS/pull/153)

**FR-009** — 요구사항

Seller는 SKU별 signed capacity delta와 reason으로 재고를 정정.
Same idempotency key/same facts는 replay, key 재사용/다른 facts는 conflict.
Audit와 pool 변경은 atomic

**FR-009** — 연결

[BR-009/INV-006](#business-rules-and-domain-invariants), [D-069](../00-governance/decision-log.md), [ADR-0014](../02-decisions/adr/ADR-0014-seller-inventory-capacity-adjustment.md), [Issue #126](https://github.com/Neo1228/ATLAS/issues/126)
[PR #128](https://github.com/Neo1228/ATLAS/pull/128), [PR #130](https://github.com/Neo1228/ATLAS/pull/130), [Backend CI](https://github.com/Neo1228/ATLAS/actions/runs/41976338756)

**FR-010** — 요구사항

초기 payment-operation progression 요구사항.
현재 PayPal Sandbox provider 및 recovery 계약의 기준: [FR-002/FR-017](requirements-index.md), [D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md)

**FR-010** — 연결

[D-070](../00-governance/decision-log.md), [ADR-0015](../02-decisions/adr/ADR-0015-initial-payment-progression.md), [Issue #127](https://github.com/Neo1228/ATLAS/issues/127), [PR #129](https://github.com/Neo1228/ATLAS/pull/129)
[PR #131](https://github.com/Neo1228/ATLAS/pull/131)

**FR-011** — 요구사항

Seller 소유 fulfillment location의 code/name, non-negative priority, active flag 관리.
Seller PurchaseOrder와 Campaign 주문은 모든 line을 충족하는 active location 하나를 priority ASC
UUID ASC로 선택; Seller 주문 분할 금지.

기존 재고의 V16 DEFAULT 매핑.
Reservation과 PurchaseOrder에 선택 location을 저장해 payment, release, return-restock에 재사용.
Reorder의 location 적합성 사전 확인과 checkout 재검증.

같은 Seller/SKU 간 available-only transfer의 atomic, idempotent 및 capacity-conserving 처리

**FR-011** — 우선순위

PostgreSQL Testcontainers 통합 테스트 7건과 실패 0건.
동시 same-key/same-facts replay, changed-facts conflict, capacity 보존 확인

**FR-011** — 연결

[D-072](../00-governance/decision-log.md), [ADR-0017](../02-decisions/adr/ADR-0017-seller-fulfillment-locations.md), [BR-011/INV-008](#business-rules-and-domain-invariants), [Issue #157](https://github.com/Neo1228/ATLAS/issues/157)
[PR #158](https://github.com/Neo1228/ATLAS/pull/158)

**FR-012** — 요구사항

Seller는 Seller-owned single-parent `ProductCategory` tree 관리.
Seller별 `code` 고유와 immutable, `name` 수정 가능.
Product는 같은 Seller의 category 하나 이상에 연결; 생성 시 category 미지정과 빈 목록은 `UNCATEGORIZED` 단독 지정.

수정 요청은 비어 있지 않은 목록 필수; 중복과 `UNCATEGORIZED` 혼합은 거절.
응답의 `categoryIds`는 UUID 오름차순.
Seller-scoped filter는 지정 category와 descendants 중 하나라도 연결된 상품을 한 번만 반환하며 기존 visibility

name query 및 UUID order 유지.
V20 계층과 cursor v4 계약 유지; V29는 기존 category를 primary로 보존.
Global taxonomy, tag, archive, ranking 및 ML

stock filter 제외

**FR-012** — 우선순위

PostgreSQL Testcontainers `ProductCategoryHierarchyIntegrationTest` 2/2
category migration integration tests 3/3
catalog category service/product tests 18/18; latest full Gradle check passed

**FR-012** — 연결

[D-077/D-083](../00-governance/decision-log.md), [BR-012/INV-009/Q-010](#business-rules-and-domain-invariants), [ADR-0022](../02-decisions/adr/ADR-0022-seller-category-hierarchy.md), [Issue #168](https://github.com/Neo1228/ATLAS/issues/168)
[PR #169](https://github.com/Neo1228/ATLAS/pull/169), [D-074](../00-governance/decision-log.md), [ADR-0019 이력](../02-decisions/adr/ADR-0019-seller-product-categories.md)

**FR-013** — 상태

✓ PostgreSQL Testcontainers/full Gradle check 통과: 38 suites, 196 tests
0 failures/errors/skips; `bootJar` 성공

**FR-013** — 요구사항

Catalog Product는 전역 `ACTIVE`/`INACTIVE`와 `ONLINE_STORE`/`CAMPAIGN`별 가용 여부를 관리.
새 Product와 V19 이전 Product는 ACTIVE 및 두 채널 사용 가능.
공개 목록과 상세와 일반 구매는 ONLINE_STORE만, Campaign 생성, 오픈, 대기열 진입과 주문은 CAMPAIGN만 확인.

비가용 신규 요청은 부작용 없이 거절; 기존 ticket은 주문 시도에서 slot 해제와 terminal 실패.
기존 Order 및 예약은 유지

**FR-013** — 우선순위

PostgreSQL Testcontainers + 전체 Gradle check: 38 suites, 196 tests
0 failures/errors/skips; bootJar 성공

**FR-013** — 연결

[Q-010](#assumptions-and-open-questions), [BR-013/INV-010](#business-rules-and-domain-invariants), [D-076](../00-governance/decision-log.md), [ADR-0021](../02-decisions/adr/ADR-0021-product-orderability-lifecycle.md)
[Issue #165](https://github.com/Neo1228/ATLAS/issues/165), [PR #166](https://github.com/Neo1228/ATLAS/pull/166)

**FR-014** — 상태

✓ local PostgreSQL Testcontainers/full Gradle check 통과: 42 suites, 207 tests
0 failures/errors/skips; `bootJar` 성공

**FR-014** — 요구사항

Seller는 SKU별 기간 한정 sale price 설정, 교체와 취소.
Cart는 현재 effective price 표시; Checkout은 하나의 pricing time으로 Catalog 가격을 재검증하고 OrderItem에 실
제 단가 snapshot.

Refund 및 settlement는 이 snapshot 사용

**FR-014** — 연결

[BR-014/INV-011](requirements-index.md), [D-078](../00-governance/decision-log.md), [ADR-0023](../02-decisions/adr/ADR-0023-seller-sku-time-bounded-sale-price.md), [Issue #183](https://github.com/Neo1228/ATLAS/issues/183)
[PR #184](https://github.com/Neo1228/ATLAS/pull/184)

**FR-015** — 요구사항

Seller는 기간 한정 fixed-amount coupon을 관리.
Checkout은 SellerOrder별 최대 1개를 적용하고 할인액을 line에 배분.
Order snapshot 기준 partial refund 및 settlement

**FR-015** — 우선순위

JDK 25 + local PostgreSQL Testcontainers full Gradle check 통과: 41 suites, 212 tests
0 failures/errors/skips; `bootJar` 성공

**FR-015** — 연결

[BR-015/INV-012](requirements-index.md), [D-079](../00-governance/decision-log.md), [ADR-0024](../02-decisions/adr/ADR-0024-seller-coupon-allocation.md), [Issue #186](https://github.com/Neo1228/ATLAS/issues/186)

**FR-016** — 요구사항

Seller는 선택적으로 전체 사용 한도를 설정하고 예약, 사용 완료와 잔여 횟수를 조회.
사용량 제한 쿠폰은 Checkout 중 예약하고, capture 확정 후에만 사용 완료 처리.
비결제가 확정된 경우에만 예약 해제; 결제 결과가 불명확하면 대조 완료까지 예약 유지

**FR-016** — 우선순위

JDK 25 + local PostgreSQL Testcontainers full Gradle check 통과: 42 suites, 218 tests
0 failures/errors/skips; `bootJar` 성공.
Local k6 비교: [EXP-023](../03-experiments/EXP-023-coupon-redemption-capacity.md); 운영 용량으로 해석 금지

**FR-016** — 연결

[BR-016/INV-013](requirements-index.md), [D-080](../00-governance/decision-log.md), [ADR-0025](../02-decisions/adr/ADR-0025-limited-coupon-redemption.md), [Issue #189](https://github.com/Neo1228/ATLAS/issues/189)

**FR-017** — 요구사항

PayPal Sandbox buyer approval 및 authorization/capture/void/refund
KRW 원장과 USD 요청 간 고정 FX 스냅샷, provider 금액 대사
webhook signature verification과 unknown-result reconciliation.

Settlement ledger는 확인된 외부 결과만 반영

**FR-017** — 연결

[BR-017/INV-014](requirements-index.md), [D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md)
[Issue #191](https://github.com/Neo1228/ATLAS/issues/191)

**FR-018** — 요구사항

Buyer 및 Seller account email verification, password login, 10분 JWT access
7일 opaque refresh token 및 30일 family expiry, rotation 및 reuse revocation.
Password reset은 30분 단기 token 및 기존 session revoke.

선택형 TOTP MFA와 5분 login challenge, 단회 recovery code.
모든 protected operation에서 authenticated account의 Buyer/Seller ownership 검증.
약속별 test assertion과 route census는 [EXP-101](../03-experiments/EXP-101-account-authentication-promise-matrix.md)

**FR-018** — 연결

[BR-018/INV-015](#업무-규칙과-도메인-불변조건), [Q-007](#가정과-미결정-사항), [D-082/D-168](../00-governance/decision-log.md), [ADR-0027](../02-decisions/adr/ADR-0027-account-jwt-authentication.md)
[Issue #206](https://github.com/Neo1228/ATLAS/issues/206) (최초 구현, 닫힘), [Issue #672](https://github.com/Neo1228/ATLAS/issues/672)

**FR-019** — 상태

✓ 로컬 `check`, PostgreSQL 및 실제 PayPal Sandbox 앱 전체 E2E 검증 완료(지급 15/15 기대 종결, EXP-102)

**FR-019** — 요구사항

Seller는 active verified account와 operator-reviewed 국가의 payout profile로 지급을 요청하며
금액은 원장 잔액에서만 산출.
승인과 durable PostgreSQL outbox는 원자적이며 provider call은 transaction 밖에서 실행.

UNKNOWN/UNCLAIMED/미확정 refund는 예약을 유지하고, refund는 미전송 payout보다 우선.
Provider item 성공과 수령 통화 근거를 검증한 경우만 balanced payout journal을 만들며 1% FX rounding cap을 넘는
소액은 자동 미전송.

V1은 feature-off Sandbox, USD 및 지원 profile 한정, audited manual fallback 허용; 정기 지급
KRW 자동 환전과 payout webhook 소비는 제외.
Live 지급은 열지 않는다: 보내는 국가 적격성, Payouts 활성화, funding, 계약 수수료가 외부 입력을 기다리는 외부 차단 gate([ADR-0078](../02-decisions/adr/ADR-0078-payout-operator-controls-production-gate.md))

**FR-019** — 연결

[BR-019/INV-016/INV-017](#business-rules-and-domain-invariants), [Q-013](#assumptions-and-open-questions), [ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [Issue #456](https://github.com/Neo1228/ATLAS/issues/456)

**FR-020** — 요구사항

상품 관련도 검색 `GET /api/products/search`.
DB의 LC_CTYPE에 의존하지 않는 n-gram 방식으로 탐색

**FR-020** — 연결

[D-188](../00-governance/decision-log.md), [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md)

**FR-021** — 요구사항

Buyer 대화형 쇼핑 비서 `POST /api/buyers/{buyerRef}/assistant/turns`.
서버가 정한 도구 6개만 실행하고
구매자 지출 상한(`PUT /api/buyers/{buyerRef}/assistant/spending-cap`)과 구매자 확인 아래에서만 장바구니와 PayPa

l 승인 링크를 처리

**FR-021** — 연결

[BR-020](#업무-규칙과-도메인-불변조건), [D-188](../00-governance/decision-log.md), [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md)

**FR-022** — 요구사항

Seller 반품 권고 `POST /api/sellers/{sellerId}/orders/{orderId}/returns/{returnId}/recommend
ation`.
결정 규칙이 줄별로 판정하고 권고는 읽기 전용.

환불은 Seller의 기존 검수 호출만 실행

**FR-022** — 연결

[BR-020](#업무-규칙과-도메인-불변조건), [D-189](../00-governance/decision-log.md), [ADR-0110](../02-decisions/adr/ADR-0110-seller-return-refund-recommendation.md)

**FR-023** — 요구사항

PayPal 쪽에서 시작된 환불과 capture 역전은 기존 환불 분개로 Seller에게서 공제.
capture 거절은 돈을 움직이지 않고 검토로 유지.
분쟁 중에는 분쟁 금액만큼 Seller 송금을 보류하고, 판매자 패소(`RESOLVED_BUYER_FAVOUR`)일 때만 돌려준 금액을 공제

**FR-023** — 연결

[D-191](../00-governance/decision-log.md), [D-196](../00-governance/decision-log.md), [ADR-0111](../02-decisions/adr/ADR-0111-provider-originated-refunds-and-disputes.md), [ADR-0115](../02-decisions/adr/ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md)

**FR-024** — 요구사항

정지, 폐쇄된 Seller는 판매, 결제 제출과 지급 송금이 차단.
결제 완료 주문은 운영자가 Seller 환불 경로로 반환

**FR-024** — 연결

[D-192](../00-governance/decision-log.md), [ADR-0112](../02-decisions/adr/ADR-0112-seller-suspension-stops-sales-and-holds-payouts.md)

**FR-025** — 요구사항

Buyer 한 명의 미결 checkout은 1건, 예약 수량 합은 50개로 제한.
서버가 cart 잠금 아래에서 확인.
만료시킨 hold와, 30분 안에 합 5분 넘게 잡았다가 취소한 hold의 SKU는 30분 동안 재점유 불가

**FR-025** — 연결

[D-193](../00-governance/decision-log.md), [D-196](../00-governance/decision-log.md), [ADR-0113](../02-decisions/adr/ADR-0113-buyer-checkout-hold-limits.md), [ADR-0115](../02-decisions/adr/ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md)

**NFR-001** — 요구사항

Authenticated Buyer, Seller 간 데이터와 권한 격리.
`buyerRef`, `sellerId` 및 resource UUID만으로 접근 허용 금지

**NFR-001** — 연결

[BR-018/INV-015](#업무-규칙과-도메인-불변조건), [Q-007](#가정과-미결정-사항), [ADR-0027](../02-decisions/adr/ADR-0027-account-jwt-authentication.md), [Issue #206](https://github.com/Neo1228/ATLAS/issues/206)

**NFR-002** — 요구사항

전체 Buyer 흐름의 60분 합성 session 10,000건 기준 부하와 2배와 4배 비교 부하 기록.
보고 전용이며 운영 SLO 및 합격 기준에서 제외.
metric 계약은 Q-008 기준

**NFR-002** — 연결

[Q-008](#assumptions-and-open-questions), [Issue #66](https://github.com/Neo1228/ATLAS/issues/66)

<!-- markdownlint-disable MD033 -->

<a id="project-context-and-scope"></a>

## 프로젝트 배경과 범위

목표, 경계와 성공 기준.

### 목적과 장기 범위 — 목표 확정, 후속 업무 상세와 순서 미정

- 목적: **PayPal AI Hackathon** 참가용 full e-commerce platform. Catalog, 구매, 결제, fulfillment 흐름과 transaction 정합성까지 구현과 검증
- 현재 구현: Catalog/category/channel availability, Buyer-wide Cart와 multi-Seller Order
- 현재 구현(계속): Campaign admission, location inventory, PayPal Sandbox, account/JWT
- 현재 구현(계속): shipment/return, internal settlement ledger와 statement
- 상세 계약: 아래 FR/BR/INV 항목
- 미정 정책과 확장 순서: [Q-002](#assumptions-and-open-questions), [Q-003](#assumptions-and-open-questions), [Q-006](#assumptions-and-open-questions), [Q-010](#assumptions-and-open-questions)

| 영역 | 대표 흐름 | 구현 상태와 남은 정책 |
|---|---|---|
| Catalog 및 Seller | Product/SKU, category hierarchy, channel availability, sale… | 핵심 흐름 구현. Global taxonomy, multi-category 및 ranking은 Q-010 |
| 구매와 Order | Catalog browse, Buyer-wide Cart, multi-Seller checkout… | 일반 구매 흐름 구현. 다수량과 channel-specific inventory는 Q-002 |
| Campaign 및 Admission | FIFO queue, ticket, checkout slot, idempotency | 핵심 흐름 구현. 운영 K/TTL 및 tombstone/lock 복구는 Q-003 |
| Inventory | Location routing, reservation, transfer, capacity adjustment | 기본 흐름 구현. 재입고와 판매 중 조정 정책은 Q-002 |
| Order 이후 | Shipment, Return/inspection, refund, internal ledger 및… | 핵심 흐름 구현. return 기간, write-off 및 재검수와 accounting… |

표 상세:

**Catalog 및 Seller** — 대표 흐름

Product/SKU, category hierarchy, channel availability, sale price
coupon

**구매와 Order** — 대표 흐름

Catalog browse, Buyer-wide Cart, multi-Seller checkout, Reorder
reservation, payment

**Order 이후** — 대표 흐름

Shipment, Return/inspection, refund, internal ledger 및 Seller statement

**Order 이후** — 구현 상태와 남은 정책

핵심 흐름 구현.
return 기간, write-off 및 재검수와 accounting reconciliation은 Q-006/Q-010

장기 범위와 현재 경계:

- 결제 provider는 PayPal Sandbox; provider operation, order 및 fulfillment 상태는 분리. 확정 결과만 내부 ledger와 재고에 반영 ([D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0029](../02-decisions/adr/ADR-0029-order-payment-recovery-contract.md))

확정된 경계:

- `buyerRef` 및 `sellerId`는 resource ID이며 인증 정보로 사용 금지. Account principal과 Buyer/Seller ownership 검사 ([D-082](../00-governance/decision-log.md), [ADR-0027](../02-decisions/adr/ADR-0027-account-jwt-authentication.md))
- 최초 판매 모델은 수량형 SKU. 지정 좌석과 시간대 판매는 Q-002/Q-010에서 추가 정책 결정
- 성능 profile은 Q-008의 합성 workload와 해당 data shape에 한정해 해석

제안된 성공 기준:

- 정책과 불변조건을 검증 가능한 시나리오에 연결
- 장애, 경합과 복구 절차와 한계를 기록
- 성능과 복구 주장은 환경을 명시한 반복 측정 근거 필수
- SLO, RPS, p95/p99 목표는 미정

<a id="assumptions-and-open-questions"></a>

## 가정과 미결정 사항

상태: `✓ 해결`, `? 미정`, `△ 가정`(미검증). 기준 해결과 세부 경계 확정은 별도.

| ID | 상태 | 질문과 경계 |
|---|---|---|
| Q-002 | ✓ V1 결정: 공유 pool 유지(가정) | 링크 상세 |
| Q-003 | ✓ 운영 값 결정(가정); tombstone 정리와 buyer별 live ticket 1개 규칙은… | [D-145](../00-governance/decision-log.md) |
| Q-004 | ✓ 목표 결정(가정); 실측 p50/p95/p99는 부재 | 링크 상세 |
| Q-006 | ✓ V1(ID 대조 규칙은 실제 Sandbox 거래 레코드로 교차 검증, CSV 형식은 공식 문서와… | 링크 상세 |
| Q-007 | ✓ V1 결정: 범용 staff/admin role matrix는 범위 밖; payout operator는… | 링크 상세 |
| Q-008 | ✓ 단일 노드 데모 목표 결정(가정); 목표값으로 직접 재측정은 부재 | 링크 상세 |
| Q-009 | ✓ 로컬과 CI 스택 확정 | [결정 로그](../00-governance/decision-log.md) |
| Q-010 | ✓ V1 cut-line 결정(가정); 구현은 순서대로 진행 | 링크 상세 |
| Q-011 | ✓ 해결 | 취소와 기한 만료된 Cart 주문의 자동 복원 비지원. Buyer는 terminal Cart Order에서… |
| Q-012 | ✓ 해결 | [D-141](../00-governance/decision-log.md) |
| Q-013 | ✓ V1 Sandbox 지급, 운영자 MFA 세션과 money-moving 4-eyes 종결; 영구 잠금과… | 링크 상세 |

표 상세:

**Q-002** — 질문과 경계

Cart 다수량 주문은 OrderItem 및 Reservation 수량으로 지원; Campaign ticket 주문은 주문당 1개.
Inventory pool key는 Seller
SKU 및 location이며 판매 채널 구분 없이 재고 공유; channel-specific allocation 정책은 미정.

Seller capacity adjustment와 D-068의 배송 전 부분 환불과 검수 완료 반품 재고 복원은 구현.
Capture/claim 후 direct cancellation은 별도 허용 전이가 아니며, 첫 출고 전은 BR-008/ADR-0013의 환불
출고 후는 수령과 검수 완료 return을 사용.

Provider refund 확인 전 재고 복원과 정산 reversal은 미적용.
남은 정책은 판매 중 capacity adjustment와 재입고 통제.
Location routing은 D-072/FR-011, V6 데이터 전환 안전은 D-055 참조.

**결정(가정):** V1은 채널 구분 없는 공유 pool, 채널별 할당 부재.
바꿀 조건: 같은 SKU의 Campaign이 일반 판매를 소진시켰다는 Seller 신고 또는 채널별 안전 재고 요구.
([ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), D-153)

**Q-003** — 상태

✓ 운영 값 결정(가정); tombstone 정리와 buyer별 live ticket 1개 규칙은 구현(값은 가정)

**Q-003** — 질문과 경계

Seller-SKU 전역 FIFO/K, Campaign별 idempotency 및 ticket TTL, 판매 시작 후 자격 확인은 확정.
전역 K는 Admission 소유 policy로 구성.
K와 ticket TTL 기본값은 코드에 없고 요청이 값 제공.

합성 구매자 모형(구매자 300명, 재고 60)에서 K 5~100 × TTL 30~300초를 실제 `AdmissionService`
`OrderService` 및 PostgreSQL로 측정(칸당 n=5, 100회, 가상 시계): oversell, K 초과와 순번 위반 0.
TTL은 대기 한도이자 slot 획득 뒤 시작 한도이고

`startCheckout` 뒤 slot은 TTL이 아니라 10분 checkout window로 해제.
K 50 이상에서는 접수가 재고에서 시작 후 포기 예약을 뺀 값(평균 47.4~48.0)에 머물고
K 20과 TTL 300초는 56.2로 더 많이 팔지만 대기 만료로 평균 약 98명 손실.

구매자 행동은 가정이라 운영 K/TTL은 미정.
미정: 운영 K/TTL(실제 시간 분포 필요), tombstone 정리, payload 필드, bot/auth
lock timeout/deadlock 복구.

([D-145](../00-governance/decision-log.md), [EXP-086](../03-experiments/EXP-086-admission-k-ttl-and-authorize-window.md)) **결정(가정):** K 기본 50(상한 10, 000), ticket TTL 기본 PT2M(상한 PT2H)
`lock_timeout` 5초, 잠금 실패 503 + Retry-After, ticket payload 9개 필드 유지와 타 구매자 정보 비노출
인증 Buyer만, 요청률은 게이트웨이(주체당 ticket 조회 2회/초와 join 1회/초)

live ticket 1개 규칙과 tombstone 정리(보존 30일, 간격 10분과 batch 500)는 구현했다([ADR-0088](../02-decisions/adr/ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md), [EXP-092](../03-experiments/EXP-092-admission-tombstone-purge-and-live-ticket.md)
[D-158](../00-governance/decision-log.md)): 정리는 주문이 가리키는 ticket을 지우지 않고 속성으로 비활성화하고, live 규칙의 join 지연 비용은 미확인.
가정: EXP-086 구매자 모형.

([ADR-0083](../02-decisions/adr/ADR-0083-admission-operational-values-and-lock-failure.md), [EXP-090](../03-experiments/EXP-090-admission-lock-failure-and-tombstone-size.md), D-149, D-150)

**Q-004** — 질문과 경계

D-025~D-030: PSP 전 hold, AUTHORIZE → CAPTURE, capture 성공 후 재고 claim.
확인된 hold부터 첫 AUTHORIZE 제출까지 합성 10분, 연장 미허용.
PayPal 문서상 authorization은 29일 유효, capture는 3일 honor period 안에 권장([EXP-086](../03-experiments/EXP-086-admission-k-ttl-and-authorize-window.md#문서가-말하는-것)).

Sandbox 3회에서 `expiration_time`은 생성 + 29일(696시간)이고 응답에 honor 필드는 부재.
repo의 10분(checkout window) 및 30분(approval TTL)은 authorization 생성 전 구간이라 honor를 쓰지 않고
결과 불명 복구 window 24시간은 honor 3일 미만(약 48시간 여유, 절대 상한으로는 증명하지 못함).

`expiration_time`은 이제 기록하고 운영자 검토 목록에 보이며
만료와 void된 authorization의 capture는 주문 조회로 확인해 VOIDED로 종결함([D-147](../00-governance/decision-log.md), [ADR-0079](../02-decisions/adr/ADR-0079-paypal-definitive-rejection-and-authorization-expiry.md), 로컬 대역 n=1).
확정 거절 세 규칙은 실제 Sandbox에서 변이 14개와 42건(주문 생성)

authorization 8개(capture 및 void)로 반례 없이 확인했고 일부 capture 뒤 void한 authorization은 422 `AUTH
ORIZATION_VOIDED`여도 capture가 있어 조회 대조가 필수을 확인.
만료 거절 종결은 조회 `expiration_time` 경과 때만([D-160](../00-governance/decision-log.md#d-160), [ADR-0090](../02-decisions/adr/ADR-0090-paypal-rejection-rules-sandbox-evidence-and-expiry-guard.md), [EXP-094](../03-experiments/EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md)).

void는 `PAYMENT.AUTHORIZATION.VOIDED` webhook이 오지만(3회 중 2회, 순서 비보장) 미처리.
reauthorize 및 자동 void는 미다루.
미확인: honor 이후 capture, 실제 만료 뒤 status 및 webhook, 승인 전 order 유효 기간.

운영 TTL/SLO/분포(p50/p95/p99)는 buyer 실측이 없어 미정.
([D-145](../00-governance/decision-log.md), [EXP-086](../03-experiments/EXP-086-admission-k-ttl-and-authorize-window.md)) **결정(가정):** checkout hold 10분 유지(연장 부재), approval 30분
복구 window 24시간(honor 3일 대비 마진 48시간), AUTHORIZE→capture 목표 p50/p95/p99 = 2/5/10초(**목표

측정값 미포함**), capture 확정 24시간 안 99.9%.
([ADR-0084](../02-decisions/adr/ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md), D-151)

**Q-006** — 상태

✓ V1(ID 대조 규칙은 실제 Sandbox 거래 레코드로 교차 검증, CSV 형식은 공식 문서와 fixture 근거).
**Live gate LG-1**(실제 merchant 보고서 dry-run): ADR-0095

**Q-006** — 질문과 경계

PayPal Balance Reconciliation report를 선택.
수동 단일 CSV 업로드, header-driven `RH`/`RD`/`RF` parsing, 단일 파일 footer 및 detail 수 검증.
응답은 Record/Related/Original ID, type/subtype, currency, gross

제공된 fee/net amount와 Transfer ID를 보존.
Sale은 report `Record ID == provider_capture_id`; Refund는 `Record ID == provider_refund_i
d`와 `Related Record ID == refund.capture_id == provider_capture_id`를 exact equality로 대조.

확인된 capture/refund 상태
currency와 signed gross amount까지 일치할 때만 `MATCHED`; top-level Order ID
fuzzy 및 amount-only matching 금지.

누락과 미확정은 `UNMATCHED`
ID/type/parent/amount/currency conflict 또는 ambiguous ID는 `MISMATCH`.
공개 문서는 필드 의미를 설명하지만 보편적 crosswalk을 미보증.

그래서 규칙의 ID 쪽은 실제 Sandbox 거래 기록(Transaction Search `transaction_id`가 capture 및 refund ID와
 같고 환불 기록의 `paypal_reference_id`가 원 capture ID와 같음, 기존 기록 109/109
5/5와 새 결제 7/7과 환불 8/8)으로 교차 검증했고([EXP-103](../03-experiments/EXP-103-balance-report-id-crosswalk-real-sandbox.md)), 공식 샘플 CSV 열 구성(Fees 행의 빈 Record ID 및 총액

`Total Net Fees` 및 `Net Transaction Amount`)을 파서에 반영.
Balance CSV 자체는 이 저장소 자격 증명(REST 앱 키, 구매자 계정)으로 수신 불가(REST 경로 404 5건, 전달은 웹과 SFTP
활성화는 PayPal 지원) V1은 CSV 형식을 공식 문서와 fixture 근거로 유지.

**Live gate LG-1**: 첫 실제 merchant 보고서를 매처에 dry-run으로 넣어 `Sale`
`Refund` 행이 모두 `MATCHED`이거나 provider 기록으로 설명되고 그 밖의 행은 사유 코드가 붙은 `UNMATCHED`이며 `MISMATCH
` 및 `DUPLICATE`가 0일 때 종료(필요한 입력, 기준과 재검토 트리거는 [ADR-0095](../02-decisions/adr/ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md)).

닫히기 전까지 불확실한 행은 `UNMATCHED`로 남고 거짓 `MATCHED` 경로 부재.
내부 attempt/refund ID 및 ledger value 미노출.
`DUPLICATE`는 report 내부 반복 ID, `MISMATCH`는 report 사실 또는 provider facts 충돌.

10 MiB 및 10,000 detail 행 제한; multi-file report와 자동 SFTP 수집은 미지원.
`Transfer ID`만으로 은행 입금 수령 증명 불가.
조회는 provider ID, amount/currency 및 confirmation state에 한정; FX snapshot

settlement 및 ledger 조회와 payment/order/inventory/settlement mutation 금지.
[D-085/D-086/D-087/D-170](../00-governance/decision-log.md), [ADR-0095](../02-decisions/adr/ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [REF-123/124/125/126](../00-governance/reference-register.md)
[PayPal Balance report](https://developer.paypal.com/reports/balance), [DRR](https://developer.paypal.com/platforms/reports/partner-merchant-reconciliation/disbursement-reconciliation-report/)

**Q-007** — 상태

✓ V1 결정: 범용 staff/admin role matrix는 범위 밖; payout operator는 ADR-0092의 per-account 권한

**Q-007** — 질문과 경계

`buyerRef` 및 `sellerId`는 인증 근거에서 제외.
Account당 Buyer identity 1개, Seller profile 여러 개; 신규 onboarding만 owner link 생성
기존 synthetic identity 자동 claim 금지.

Signup
verification 및 reset은 account/email 존재 여부와 무관하게 같은 HTTP status/body(통합 검증); login 전체 경로의
 constant-time은 미보장.

없는 email과 잘못된 password의 실패시간은 n=400씩 비교했고 효과가 3×동일-경로 잡음보다 작았지만 constant-time 비노출 미보장( 0
 ).
24시간 verification token, 30분 reset token

reset 시 refresh family 및 미소비 MFA challenge revoke, 발급 전 row-locked hash 재검증
모든 account의 선택형 TOTP, 5분 challenge 및 10개 단회 recovery code
외부 32-byte Base64 key 기반 AES-GCM.

**DECIDED-OUT:** 범용 staff/admin matrix를 미생성(두 번째 non-payout staff workflow가 없어 권한 집합이 부재
); 대안은 전역 staff role matrix.
**Revisit trigger:** 두 번째 non-payout staff route를 켜거나 Live gate 7을 열 때; acceptance는 rout

e 및 resource별 최소 권한 표와 PostgreSQL 거부 테스트.
Payout operator는 `payout_operator_account`와 per-account JWT 및 TOTP 등록 확인([ADR-0092](../02-decisions/adr/ADR-0092-payout-operator-person-identity-and-maker-checker.md)
D-162); 계정 정지 operator API는 feature flag off일 때 미등록, on일 때 별도 chain.

**Live gate — SMTP delivery:** 외부 SMTP host
port 및 인증 및 수신 mailbox가 제공되면 verification/reset 각각 실제 메일 수신과 token 소비로 완료.
[D-082/D-168](../00-governance/decision-log.md), [ADR-0027](../02-decisions/adr/ADR-0027-account-jwt-authentication.md), [ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), [Issue #206](https://github.com/Neo1228/ATLAS/issues/206)

[Issue #672](https://github.com/Neo1228/ATLAS/issues/672)

**Q-008** — 질문과 경계

아래의 report-only load contract 참조.
합성 traffic profile이며 결과를 SLO 및 운영 traffic 목표로 해석 금지.
**결정(가정):** 세션 10/s(약 60 HTTP RPS), 버스트 3배 60초, 읽기 p95/p99 100/300 ms, checkout 300/1

000 ms, 결제 제출 p95 1.5초, 오류 예산 0.5%, oversell 0
한 Seller-SKU join 50/s.
근거 측정은 EXP-033(원격 러너), 037과 038(개발 머신), 085과 090.

위의 report-only 문구는 목표(가정)를 SLO 약속으로 읽지 말라는 뜻으로 유지.
([ADR-0084](../02-decisions/adr/ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md), D-152)

**Q-009** — 질문과 경계

JDK 25 LTS, CI Temurin 25, Spring Boot 4.1.2, PostgreSQL 18.6
Gradle Wrapper 9.8.2.
Testcontainers 2.0.5와 ArchUnit 1.5.1은 test scope.

Boot 4에서는 `spring-boot-starter-flyway` 사용.
선택 근거는 [결정 로그](../00-governance/decision-log.md) 참조

**Q-010** — 질문과 경계

전체 이커머스 플랫폼.
Buyer-wide Cart, Seller별 주문과 BuyerCheckout(D-071), Seller location(D-072)
per-OrderItem return 및 partial shipment(D-073)

Seller-owned category tree 및 subtree browse(D-077/FR-012)
multi-category product assignment(D-083/FR-012)
Product 전역 판매 상태와 채널별 주문 가능성(D-076/FR-013) 구현.

Global taxonomy, ranking, write-off 및 재검수 등은 V1 제외.
**결정(가정):** 반품 기간 7일(출고별 `delivered_at` 기준, 경계 포함
초과 요청은 409 `RETURN_WINDOW_EXPIRED`)과 검수 기한 5영업일(수령 기준, 월~금과 공휴일 미지원

초과는 표시와 gauge만)은 feature-config 값이며 구현.
순서: 반품 기한 구현 완료, Live 지급 gate, ranking, global taxonomy.
([ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), [ADR-0089](../02-decisions/adr/ADR-0089-return-window-and-inspection-deadline.md), D-155, D-159)

**Q-011** — 질문과 경계

취소와 기한 만료된 Cart 주문의 자동 복원 비지원.
Buyer는 terminal Cart Order에서 명시적 Reorder 실행; source lines는 현재 Catalog 기준 검증.
기존 Cart merge에는 사용자 확인 필요.

(D-063/FR-006)

**Q-012** — 질문과 경계

Reorder idempotency record는 정리하지 않고 영구 보존.
측정(PostgreSQL 18.6, 100만 행 이하 합성 데이터): 행당 약 310 B(36자 key)~1.58 KB(252자 key)
운영 SQL은 PK 조회와 insert 두 문장뿐.

record를 지우면 같은 key 재시도가 Cart에 다시 합산되어 TTL 정리는 별도 만료 규칙이 필요.
100만 행 초과 구간은 미측정이며 테이블 1 GiB 도달, Order 삭제 기능, key 유효 기간 계약 중 하나가 생기면 재검토.
([D-141](../00-governance/decision-log.md), [ADR-0077](../02-decisions/adr/ADR-0077-keep-reorder-idempotency-records.md), [EXP-083](../03-experiments/EXP-083-reorder-idempotency-retention.md))

**Q-013** — 상태

✓ V1 Sandbox 지급
운영자 MFA 세션과 money-moving 4-eyes 종결; 영구 잠금과 정기 회전은 DECIDED-OUT; Live gate 11개는 ADR-0078에서
 종결 유형별 정리, 외부 차단 4건(gate 1, 2, 4과 5)

**Q-013** — 질문과 경계

V1은 flag-off 기본값의 Sandbox, USD payout
allowlist로 검증된 recipient profile만 지원하며 South Korea KRW 자동 환전 미지원.
payout 운영자 권한은 MFA enrollment와 MFA challenge를 거친 session family를 모두 요구(V6

PostgreSQL 통합 테스트: 등록 전 세션 20/20에서 0/20, MFA 재등록 이전 세션 20/20에서 0/20).
`PAYOUT_REQUEUED`, `PROVIDER_REVIEW_PAID/NOT_PAID`
`MANUAL_NO_TRANSFER_CONFIRMED`는 DB trigger 4-eyes를 적용; 취소와 송금 전 실패는 돈이 나가는 조치가 아니므로 단독 허

용.
영구 계정 잠금과 정기 password rotation은 기존 15분 LOGIN limit(틀린 비밀번호 30회 중 한도 뒤 20회는 해시 계산 없이 거절
올바른 비밀번호도 거절)을 유지로 DECIDED-OUT; 재검토: operator 계정 limit 도달 1건 또는 확인된 credential incident.

지급 OAuth scope 결함(실제 Sandbox가 payouts scope 요청 시 403)을 이번에 수정.
보내는 국가(운영 법인 소재국) 적격성은 EXTERNAL-BLOCKED: 지원 국가 표 92행에 South Korea 행이 0이고 발송 불가를 명시한 문장도
없으며 PayPal 본사 페이지는 HTTP 403; PayPal 서면 답변이 필요.

Live payouts는 미개방.
V1 지급은 Seller 요청만이고 자동 일정 부재; Live 초안(최소 USD 10, 주 1회 이하, 건당 앱 상한 USD 5
000)은 가정이며 ADR-0078 gate 6과 9의 재검토 조건 준수([ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), D-156).

Recipient encryption-key rotation은 overlap keyring 절차를 준수.
나머지 Live gate의 인수 기준은 [ADR-0078](../02-decisions/adr/ADR-0078-payout-operator-controls-production-gate.md)에 명시.
([ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [ADR-0092](../02-decisions/adr/ADR-0092-payout-operator-person-identity-and-maker-checker.md), [ADR-0094](../02-decisions/adr/ADR-0094-payout-mfa-session-and-resolution-controls.md), [EXP-102](../03-experiments/EXP-102-payout-sandbox-e2e-and-q013-closure.md)

[D-169](../00-governance/decision-log.md), [Issue #671](https://github.com/Neo1228/ATLAS/issues/671))

### Q-006 1차 내부 캡처 원장 (승인 범위)

2026-11-04 D-066에서 capture gross 원장을 승인. 2026-11-06 D-071에서 BuyerCheckout 결제 1회와 SellerOrder별 allocation으로 범위 확장.

- Gross는 Cart checkout의 전체 Seller OrderItem snapshot 합계 또는 Campaign OrderItem snapshot 합계. KRW 금액만 사용
- Source facts는 `attemptId`; Cart checkout은 `checkoutId`와 각 Seller Order allocation도 기록. 같은 attempt 및 동일 facts replay는 no-op, 다른 payload는 conflict
- Ledger row는 capture 시점의 internal clearing receivable과 Seller payable 기록
- 구분: provider/bank statement 대조 결과와 별개
- 같은 transaction 기록: journal entry, Seller allocation 및 `PAID` PurchaseOrder
- 같은 transaction 기록(계속): 재고 claim 및 초기 fulfillment row
- PaymentAttempt `CAPTURED`: provider 응답 확인 후 commit. 후속 실패는 같은 attempt로 재조정
- 실행 범위: PayPal Sandbox capture/refund는 [D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md)
- 미정: provider/bank reconciliation, fee, reserve, 회계 정정 정책은 Q-006에서 결정

Q-006 관련 기록:

- 결정: [D-066/D-068/D-071/D-075/D-081/D-085/D-086/D-087](../00-governance/decision-log.md)
- 설계: [ADR-0011](../02-decisions/adr/ADR-0011-gross-capture-settlement-ledger.md), [ADR-0013](../02-decisions/adr/ADR-0013-pre-shipment-refund-recording.md), [ADR-0016](../02-decisions/adr/ADR-0016-buyer-wide-cart-multi-seller-checkout.md) 및 [ADR-0020](../02-decisions/adr/ADR-0020-seller-settlement-statement.md)
- 추적: [Issue #115](https://github.com/Neo1228/ATLAS/issues/115) 및 [Issue #163](https://github.com/Neo1228/ATLAS/issues/163)

### Q-008 부하 계약 — 보고 전용

- 기준 입력: D-033이 승인한 합성 workload 10,000 Buyer session/60분(약 2.8 session/s)
- 2× 및 4× 비교 단계는 약 5.6과 11.1 session/s
  - 측정용 workload이며 수요 예측 근거에서 제외
  - 전체 Buyer 흐름과 mixed arrival distribution 사용
- Ingress, completed 및 dropped session/s와 반복 횟수 기록. 단계별 request RPS도 구분하며, DB QPS는 해당 query 범위를 직접 측정한 경우에만 기록
- 완료된 Buyer session만 업무 TPS에 포함. `PENDING`/`UNKNOWN`은 진행 중 또는 backlog로 계산
- 측정 항목
  - 지연: p95/p99 경계
  - 실패와 중단: 오류, 만료와 중단
  - 부하: 대기열과 inventory hold, 자원 포화
  - 정합성: oversell invariant
  - 위 값은 합격 SLO 및 처리 용량 목표에서 제외
- 미정: burst factor 및 duration, arrival curve 및 think time, 단계별 기간
- 미정: concurrency, test environment, data shape

<a id="business-rules-and-domain-invariants"></a>

## 업무 규칙과 도메인 불변조건

상태: `✓ 확정 기준`, `? 미정`. 합성 시나리오 계약과 실험 결과의 구분.

| ID | 규칙과 불변조건 | 상태 | 미정 범위 |
|---|---|---|---|
| BR-001 / INV-002 | 판매 시작 후 자격이 있는 요청만 대기열에 진입. Seller-SKU 순번은 유일하고 작은 번호가 먼저… | ✓ 로컬 기준 | 운영 K/TTL, tombstone 정리, payload 필드, bot/auth, lock… |
| BR-002 / INV-001 | Seller-SKU 공유 재고 pool, reservation당 1개. 확인된 전이 뒤 `available… | ✓ 로컬 기준 | 링크 상세 |
| BR-003 / INV-003 | Inventory hold trước PayPal call. `CAPTURED` 확인 후에만 claim;… | ✓ PayPal Sandbox flow 구현 | Provider deadline, retry/key retention 및… |
| BR-004 | ✓ 확정 | Buyer당 Cart 1개, line identity `(sellerId, skuId)`. Cart 가격은… | 상품 수정과 비활성화 등은 Q-010 |
| INV-004 | ✓ 확정 | Checkout은 Seller 및 SKU 순으로 모든 line을 예약. 하나라도 부족하면 parent… | 분산 보상, 운영 TTL 및 성능 목표 미정 (Q-004/Q-008/Q-010) |
| BR-005 | ✓ 2차 구현 기준 | Reorder 대상은 `CART` source와 terminal Order (`PAID`, `FAILED`… | reorder 후 장기 보존과 주문 내역 조회 UX (Q-010/Q-012) |
| INV-005 | ✓ 2차 구현 기준 | Reorder 전 모든 OrderItem의 현재 Seller-SKU/Product mapping과… | Reorder와 Checkout 사이 stock 상태 변동 가능; checkout에서 재검증 |
| BR-006 | 결제된 SellerOrder당 `OrderFulfillment` summary 1건. Seller가… | ✓ 확정 | [D-065/D-073](../00-governance/decision-log.md) |
| BR-007 | ✓ 확정 | Cart checkout capture는 checkout당 gross journal 1건:… | PSP evidence, fee 및 payout 미정 (Q-006) |
| BR-008 | 배송 전 직접 환불은 `UNFULFILLED`/`IN_PROGRESS`에서만 허용하고 해당 수량만큼 출고… | ✓ PostgreSQL Testcontainers/full check 통과 | [D-068/D-073](../00-governance/decision-log.md) |
| BR-009 | ✓ 확정 | Seller 재고 조정 요청은 유효한 Seller-SKU, nonzero signed delta… | [FR-009](requirements-index.md) |
| INV-006 | ✓ 확정 | `initialCapacity = available + reserved + claimed`. 조정은… | [FR-009](requirements-index.md) |
| BR-010 | PayPal endpoint가 지원하는 경우 provider idempotency key 사용. 지원하지… | ✓ 구현 | [FR-017](requirements-index.md) |
| INV-007 | Provider network call은 DB transaction 밖에서 수행. Provider… | ✓ 구현 | [FR-017](requirements-index.md) |
| BR-011 | ✓ 승인 기준 | Seller PurchaseOrder마다 모든 line의 수량을 충족하는 active Seller… | [FR-011](requirements-index.md) |
| INV-008 | ✓ PostgreSQL Testcontainers 검증 | Location별 `initialCapacity = available + reserved +… | [FR-011](requirements-index.md) |
| BR-012 | Category는 Seller별 소유. `code`는 Seller 안에서 고유와 immutable… | 구현 반영과 PostgreSQL 통합 검증 대기 | [FR-012](requirements-index.md) |
| INV-009 | `Product(seller_id, primary_category_id)`는 같은 Seller의… | 코드와 migration 반영; Testcontainers 초기화 실패로 PostgreSQL 검증 미완료 | [FR-012](requirements-index.md) |
| BR-013 | ✓ 승인 기준 | Product 전역 상태 `ACTIVE`/`INACTIVE`와… | [FR-013](requirements-index.md) |
| BR-014 | ✓ full Gradle check 통과 | SellerSku는 정가와 seller-funded sale window 하나를 소유. Sale… | [BR-015](requirements-index.md) |
| BR-015 | ✓ full Gradle check 통과 (41 suites/212 tests) | Seller-owned reusable fixed-amount coupon, `[startsAt… | [BR-016](requirements-index.md) |
| BR-016 | ✓ full Gradle check 통과 (42 suites/218 tests) | `maxRedemptions`는 optional global cap; `null`은 unlimited.… | [FR-016](requirements-index.md) |
| BR-017 | PayPal operation별 idempotency contract 적용. 응답 불명확 시… | ✓ 구현 | [D-081](../00-governance/decision-log.md) |
| BR-018 | Authentication은 verified account principal로 식별.… | ✓ 실제 handler mapping 96개(기본 설정; 지급 기능 플래그를 켜면 98개) 전수 분류:… | 범용 multi-Buyer persona 및 staff/admin role matrix는 V1 범위… |
| BR-019 | payout 금액은 원장 잔액에서 산출. 운영자 승인과 immutable outbox intent는… | ✓ Sandbox workflow 검증 완료: 실제 Sandbox 앱 전체 지급… | [FR-019/Q-013](requirements-index.md) |
| BR-020 | AI는 선택 기능이며 기본 비활성(`ATLAS_LLM_ENABLED=false`). 쇼핑 비서와 반품 권고 | ✓ 구현 | [FR-021/FR-022](requirements-index.md) |
| INV-010 | ✓ 승인 기준 | 신규 Cart checkout, Reorder 및 Campaign ticket은 Catalog 가용 여부… | [FR-013](requirements-index.md) |
| INV-011 | ✓ full Gradle check 통과 | Checkout은 모든 line에 하나의 `pricingAt`을 적용. OrderItem은 그 시점의… | 링크 상세 |
| INV-013 | ✓ full Gradle check 통과 (42 suites/218 tests) | Capped coupon의 `reserved_count + redeemed_count <=… | [FR-016](requirements-index.md) |
| INV-014 | PaymentAttempt 고정 USD 금액, 통화와 provider 결과의 일치 확인 전 order… | ✓ 구현 | [D-081](../00-governance/decision-log.md) |
| INV-015 | Password는 encoded hash만 저장. 미검증 account는 login 불가. Signup… | 링크 상세 | **External-blocked (proof in EXP-101):** live SMTP 설정이 없고… |
| INV-016 | 각 자동 payout은 provider batch/item identity를 최대 하나만 보유.… | ✓ PostgreSQL/Testcontainers fault matrix 통과; Sandbox E2E 별도 | [FR-019/BR-019/INV-017](requirements-index.md) |
| INV-017 | Provider refund request 전에 refundId/sellerId/amount별… | ✓ PostgreSQL cross-domain race 및 hold replay/posting… | [FR-019/BR-019](requirements-index.md) |

표 상세:

**BR-001 / INV-002** — 규칙과 불변조건

판매 시작 후 자격이 있는 요청만 대기열에 진입.
Seller-SKU 순번은 유일하고 작은 번호가 먼저 처리.
같은 `(sellerId, skuId)`를 쓰는 Campaign은 제한된 FIFO/K 공유.

Queue key/K는 전역, idempotency와 ticket TTL은 Campaign별.
같은 key 및 payload는 기존 ticket 반환; payload가 다르면 거절.
만료 뒤 새 key로 재진입하면 전역 대기열 끝에 배치.

`sellerId`는 인증 경계에서 제외

**BR-001 / INV-002** — 미정 범위

운영 K/TTL, tombstone 정리, payload 필드, bot/auth
lock timeout/deadlock 복구 (Q-003/Q-007)

**BR-002 / INV-001** — 규칙과 불변조건

Seller-SKU 공유 재고 pool, reservation당 1개.
확인된 전이 뒤 `available + reserved + claimed = initial capacity`, 각 값은 0 이상.
Hold는 available에서 reserved로, capture 성공은 reserved에서 claimed로.

비결제와 필요한 authorization void/expiry 확인 뒤에만 release

**BR-002 / INV-001** — 미정 범위

다수량과 channel-specific inventory, 조정과 재입고, claim 후 취소와 환불 (Q-002).
Location별 보존, routing 및 transfer 기준은 [BR-011/INV-008](requirements-index.md#business-rules-and-domain-invariants), [D-072](../00-governance/decision-log.md), [ADR-0017](../02-decisions/adr/ADR-0017-seller-fulfillment-locations.md).
PostgreSQL guarded UPDATE/row lock은 로컬 기준이며 운영 성능 근거로 해석 금지

**BR-003 / INV-003** — 규칙과 불변조건

Inventory hold trước PayPal call.
`CAPTURED` 확인 후에만 claim; `PENDING`/`UNKNOWN`/`VOID_PENDING`은 hold와 같은 attempt reconcilia
tion 유지.

결과 확정 전 새 payment attempt 금지.
확인된 비결제와 void 뒤에만 release

**BR-003 / INV-003** — 미정 범위

Provider deadline
retry/key retention 및 escalation/compensation 세부 정책은 Q-004/Q-005/Q-008 참조.
Seller resource owner는 D-082 기준 검증

**BR-004** — 상태

Buyer당 Cart 1개, line identity `(sellerId, skuId)`.
Cart 가격은 표시용.
Checkout에서 Seller-SKU와 가격 재검증, 상품, SKU, KRW 단가와 quantity snapshot.

`BuyerCheckout` 1건과 Seller별 PurchaseOrder 생성; 결제와 재고 처리는 D-071 경계 적용

**INV-004** — 상태

Checkout은 Seller 및 SKU 순으로 모든 line을 예약.
하나라도 부족하면 parent Checkout, Seller Orders, reservations 및 Cart 변경 전체 rollback.
`available + reserved + claimed = initial capacity`.

Capture unknown/pending이면 모든 child reservation 유지.
Unsubmitted RESERVED checkout만 만료 처리

**BR-005** — 상태

Reorder 대상은 `CART` source와 terminal Order (`PAID`, `FAILED`, `EXPIRED`, `CANCELLED`).
Campaign 및 결제 진행 중 Order 제외.
원본 Order 불변.

취소와 만료 뒤 자동 Cart 복원 비지원; 명시적 Reorder만 지원

**INV-005** — 상태

Reorder 전 모든 OrderItem의 현재 Seller-SKU/Product mapping과 available quantity를 batch 조회.
하나라도 누락, 불충분하면 Cart 및 idempotency record 전체 rollback.
성공 시 기존 Cart를 확인 후 merge; 같은 SKU quantity 합산, 기존 다른 SKU 유지.

Key scope `(sellerId, buyerRef, idempotencyKey)`; 같은 source Order replay는 중복 적용 0건
다른 source 재사용은 conflict.
Reorder는 stock read point-in-time이며 hold/예약과 별도; 새 Checkout transaction이 최종 재고 보장

**BR-006** — 규칙과 불변조건

결제된 SellerOrder당 `OrderFulfillment` summary 1건.
Seller가 `IN_PROGRESS`로 이행을 시작하고 실제 출고마다 `Shipment`를 생성.
여러 Shipment로 OrderItem 수량 분할 가능; line별 출고 누계는 주문 수량에서 배송 전 직접 환불 수량을 뺀 값 이하.

Summary 전이는 `UNFULFILLED`/`IN_PROGRESS`/`PARTIALLY_SHIPPED`/`SHIPPED`/`DELIVERED` 임의 status 변경 금지.
`shipped_at`은 출고 가능 수량 전체 출고 시각, `delivered_at`은 전체 Shipment 배송 완료 시각

**BR-006** — 미정 범위

Carrier 연동, ETA, 배송비와 부분 배송 중 Return 제외; [D-065/D-073](../00-governance/decision-log.md), [ADR-0018](../02-decisions/adr/ADR-0018-seller-order-shipments.md)
[Issue #159](https://github.com/Neo1228/ATLAS/issues/159), [PR #160](https://github.com/Neo1228/ATLAS/pull/160)

**BR-007** — 상태

Cart checkout capture는 checkout당 gross journal 1건: `PSP_CLEARING` 차변과 `SELLER_PAYABLE` 대
변.
Seller별 allocation 합계는 gross와 동일.

`attemptId`로 idempotent, journal, entries, allocations
child Orders 및 inventory는 atomic.
Campaign capture는 기존 Order 기준 유지

**BR-008** — 규칙과 불변조건

배송 전 직접 환불은 `UNFULFILLED`/`IN_PROGRESS`에서만 허용하고 해당 수량만큼 출고 가능 수량 감소.
첫 Shipment dispatch 뒤 직접 환불 금지.
Return-linked 환불은 이미 출고된 수량이므로 shipment 합계에 포함.

출고 가능 수량 전체 배송 뒤 Return 허용; Seller 수령과 OrderItem별 검수 필수.
`PASSED`만 local refund/restock, `FAILED`는 claimed 유지

**BR-008** — 미정 범위

[D-068/D-073](../00-governance/decision-log.md), [ADR-0013](../02-decisions/adr/ADR-0013-pre-shipment-refund-recording.md), [ADR-0016](../02-decisions/adr/ADR-0016-buyer-wide-cart-multi-seller-checkout.md), [ADR-0018](../02-decisions/adr/ADR-0018-seller-order-shipments.md)
[Issue #159](https://github.com/Neo1228/ATLAS/issues/159), [PR #160](https://github.com/Neo1228/ATLAS/pull/160)

**BR-009** — 상태

Seller 재고 조정 요청은 유효한 Seller-SKU, nonzero signed delta, reason, `Idempotency-Key`를 요구.
같은 key 및 같은 요청은 원래 결과를 반환하고 다른 요청의 재사용은 conflict

**BR-009** — 미정 범위

재시도와 감사 가능; [FR-009](requirements-index.md), [D-069](../00-governance/decision-log.md)

**INV-006** — 상태

`initialCapacity = available + reserved + claimed`.
조정은 `reserved` 및 `claimed`를 건드리지 않으며 음수 delta의 절댓값은 available 이하.
pool update와 append-only audit는 한 transaction.

audit 행의 UPDATE, DELETE 및 TRUNCATE는 V11 트리거가 거절

**INV-006** — 미정 범위

재고 보존; [FR-009](requirements-index.md), [ADR-0014](../02-decisions/adr/ADR-0014-seller-inventory-capacity-adjustment.md), [ADR-0105](../02-decisions/adr/ADR-0105-audit-table-append-only-guards.md)

**BR-010** — 규칙과 불변조건

PayPal endpoint가 지원하는 경우 provider idempotency key 사용.
지원하지 않거나 응답이 불명확한 operation은 내부 operation/resource ID로 저장하고 provider 상태 확인 후 재시도.
확인 전 blind retry 금지.

고정 FX 스냅샷의 USD 금액과 통화와 provider 결과 대조

**BR-010** — 미정 범위

[FR-017](requirements-index.md), [D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md)

**INV-007** — 규칙과 불변조건

Provider network call은 DB transaction 밖에서 수행.
Provider operation state와 Order, Inventory 및 Settlement effect를 분리하며, 확인된 결과만 반영.
`PENDING`/`UNKNOWN`은 같은 attempt로 reconciliation; webhook event ID와 ledger posting은 idemp

otent

**INV-007** — 미정 범위

[FR-017](requirements-index.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0029](../02-decisions/adr/ADR-0029-order-payment-recovery-contract.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md)

**BR-011** — 상태

Seller PurchaseOrder마다 모든 line의 수량을 충족하는 active Seller location 하나를 priority 오름차순
동률 UUID 오름차순으로 선택.
Seller 주문의 location 간 분할 금지.

Campaign도 같은 선택 정책을 쓰며 후보가 없으면 Buyer-wide checkout 전체 rollback

**BR-011** — 미정 범위

주소, 지리, carrier 및 channel 최적화 제외; [FR-011](requirements-index.md), [D-072](../00-governance/decision-log.md)
[ADR-0017](../02-decisions/adr/ADR-0017-seller-fulfillment-locations.md), [Issue #157](https://github.com/Neo1228/ATLAS/issues/157)

**INV-008** — 상태

Location별 `initialCapacity = available + reserved + claimed`.
Reservation 및 PurchaseOrder location은 선택 시 저장; claim/release/return-restock에서 재선택 금지.
Reorder location preflight는 모든 line의 적격 location 확인에 한정; checkout에서 재검증.

Transfer는 같은 Seller/SKU의 available만 원자적으로 이동; source/destination capacity 및 available 동시
 조정; audit와 pool update는 단일 transaction.
Same-key/same-facts replay, changed-facts conflict.

Concurrent same-key/same-facts replay는 한 이동과 동일 결과; same-key/changed-facts 경합은 한 이동과 한 c
onflict.
두 경로 모두 capacity 보존.

기존 location 부재 pool의 V16 DEFAULT 매핑

**INV-008** — 미정 범위

[FR-011](requirements-index.md), [D-072](../00-governance/decision-log.md), [ADR-0017](../02-decisions/adr/ADR-0017-seller-fulfillment-locations.md), [Issue #157](https://github.com/Neo1228/ATLAS/issues/157)
[PR #158](https://github.com/Neo1228/ATLAS/pull/158)

**BR-012** — 규칙과 불변조건

Category는 Seller별 소유.
`code`는 Seller 안에서 고유와 immutable, 표시명만 수정.
Product는 같은 Seller의 category 하나 이상에 연결.

`UNCATEGORIZED`는 root이자 단독 지정 category.
생성 시 category 목록 생략과 빈 목록은 `UNCATEGORIZED`; 수정 시 비어 있지 않은 목록 필수.
수정 집합에 현재 primary가 포함되면 유지; 제거되면 UUID 오름차순 첫 Category를 primary로 승격.

중복 ID 및 `UNCATEGORIZED` 혼합은 `INVALID_REQUEST`; 다른 Seller category는 `NOT_FOUND`.
Parent/child는 같은 Seller 소유; self-parent 금지
multi-node cycle은 Seller별 transaction lock과 service validation으로 차단.

Category filter는 지정 category subtree의 primary 및 additional assignment를 포함하고 상품 중복을 제거.
응답 `categoryIds`는 UUID 오름차순

**BR-012** — 미정 범위

삭제/archive 및 global taxonomy 제외; [FR-012](requirements-index.md), [D-077/D-083](../00-governance/decision-log.md), [ADR-0022](../02-decisions/adr/ADR-0022-seller-category-hierarchy.md), [Issue #168](https://github.com/Neo1228/ATLAS/issues/168)
[PR #169](https://github.com/Neo1228/ATLAS/pull/169)

**INV-009** — 규칙과 불변조건

`Product(seller_id
primary_category_id)`는 같은 Seller의 `ProductCategory`를 참조하는 non-null composite FK.
추가 category는 `product_category_assignment`의 `(seller_id, product_id

category_id)` composite PK와 Product 및 Category 양쪽 same-Seller FK로 관리.
Catalog service는 각 Product의 category 하나 이상 유지, 중복과 `UNCATEGORIZED` 혼합 차단.
수정 시 기존 primary가 요청 집합에 남으면 보존; 제거 시 UUID 오름차순 첫 Category를 승격.

Seller-scoped Product row `PESSIMISTIC_WRITE` lock으로 primary 및 assignment 전체 교체 직렬화.
V18은 기본 Category 생성과 기존 Product backfill; V20은 same-Seller hierarchy FK 및 self-parent CH
ECK 추가; V29는 기존 연결을 primary로 유지하고 추가 연결 table 생성.

Multi-node cycle 검사는 transaction 내 service 책임.
Category cursor v4; unfiltered v1/v2/v3 유지, pre-v4 category-filtered cursor 거부

**INV-009** — 미정 범위

[FR-012](requirements-index.md), [D-077/D-083](../00-governance/decision-log.md), [ADR-0022](../02-decisions/adr/ADR-0022-seller-category-hierarchy.md), [Issue #168](https://github.com/Neo1228/ATLAS/issues/168)
[PR #169](https://github.com/Neo1228/ATLAS/pull/169)

**BR-013** — 상태

Product 전역 상태 `ACTIVE`/`INACTIVE`와 `ONLINE_STORE`/`CAMPAIGN`별 가용 여부를 분리.
신규와 기존 Product 기본은 ACTIVE, 두 채널 사용 가능.
INACTIVE는 전체 차단; 채널 비활성은 해당 채널만 차단.

기존 idempotency key는 기존 결과를 재생하고, 신규 구매 진입만 현재 가용 여부로 제한

**BR-013** — 미정 범위

상태 종류, 채널 확장과 관리 권한은 미정; [FR-013](requirements-index.md), [D-076](../00-governance/decision-log.md), [ADR-0021](../02-decisions/adr/ADR-0021-product-orderability-lifecycle.md)

**BR-014** — 상태

SellerSku는 정가와 seller-funded sale window 하나를 소유.
Sale price는 정가 미만과 양수이며 `[startsAt, endsAt)`에서만 effective.
ONLINE_STORE/CAMPAIGN은 같은 SKU effective price 사용

**BR-014** — 미정 범위

SKU 하나당 window 하나; Seller coupon은 [BR-015](requirements-index.md)로 별도 정의하며 active sale price와 stacking 금지.
Channel별 가격과 platform subsidy는 제외; [FR-014](requirements-index.md), [INV-011](requirements-index.md), [D-078](../00-governance/decision-log.md), [ADR-0023](../02-decisions/adr/ADR-0023-seller-sku-time-bounded-sale-price.md)

**BR-015** — 상태

Seller-owned reusable fixed-amount coupon, `[startsAt, endsAt)`, SellerOrder별 1개.
Coupon은 seller-funded, active SKU sale price와 stacking 금지, discount는 subtotal 미만 필수.
정수 비례 배분, remainder 내림차순과 동률 `skuId` 오름차순.

각 unit refund는 양수 필수

**BR-015** — 미정 범위

V1 usage limit/redemption state는 [BR-016](requirements-index.md) 및 [ADR-0025](../02-decisions/adr/ADR-0025-limited-coupon-redemption.md)에서 확장; percentage/platform/shipping discount는
제외; [FR-015](requirements-index.md), [INV-012](requirements-index.md), [D-079](../00-governance/decision-log.md), [ADR-0024](../02-decisions/adr/ADR-0024-seller-coupon-allocation.md)

**BR-016** — 상태

`maxRedemptions`는 optional global cap; `null`은 unlimited.
Seller-scoped GET은 capped coupon의 cap/reserved/redeemed/remaining을 표시하고 unlimited coupon
 usage counts는 null.

Checkout은 SellerOrder별 reserved redemption 1건을 기록.
Confirmed capture만 redeemed로 전환.
Definitive non-capture는 release, pending/unknown/void-pending는 hold.

Refund로 cap 복원 금지.
Per-customer cap은 buyer identity 미정으로 제외

**BR-016** — 미정 범위

[FR-016](requirements-index.md), [INV-013](requirements-index.md), [D-080](../00-governance/decision-log.md), [ADR-0025](../02-decisions/adr/ADR-0025-limited-coupon-redemption.md)
[Issue #189](https://github.com/Neo1228/ATLAS/issues/189)

**BR-017** — 규칙과 불변조건

PayPal operation별 idempotency contract 적용.
응답 불명확 시 provider resource 조회 후 재조정.
Blind retry 금지.

PaymentAttempt 고정 FX 스냅샷의 USD 금액과 통화와 provider 응답 대조.
확인된 capture/refund만 ledger posting

**BR-017** — 미정 범위

[D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0029](../02-decisions/adr/ADR-0029-order-payment-recovery-contract.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md)

**BR-018** — 규칙과 불변조건

Authentication은 verified account principal로 식별.
Client-supplied `buyerRef` 및 `sellerId`는 ownership 판단에서 제외.
Protected operation은 principal-resource ownership 일치 필수이며, 명시되지 않은 route는 default deny

**BR-018** — 상태

✓ 실제 handler mapping 96개(기본 설정; 지급 기능 플래그를 켜면 98개) 전수 분류: 69 ownership route
10 principal-scoped route 및 17 명시 공개 route, 미분류 0; 보호 79개 anonymous 요청은 401
cross-account route는 403.

Disabled account-operator route는 별도 검증

**BR-018** — 미정 범위

범용 multi-Buyer persona 및 staff/admin role matrix는 V1 범위 밖(사유
대안과 revisit trigger는 Q-007); payout operator는 ADR-0092

**BR-019** — 규칙과 불변조건

payout 금액은 원장 잔액에서 산출.
운영자 승인과 immutable outbox intent는 원자적으로 commit하며 provider call은 DB transaction 밖에서 실행.
Payout UUID에서 만든 안정된 sender batch/item ID와 PayPal-Request-Id를 모든 retry에 재사용.

UNKNOWN/UNCLAIMED/PROCESSING은 예약 잔액을 유지하며, provider item의 검증된 성공만 payout journal 1건을 생성.
Refund commitment와 payout dispatch는 같은 seller advisory lock으로 직렬화하고 미전송 payout은 환불이 선점.
Provider가 no-transfer를 증명하지 않는 SENT 이후 일반 실패와 수동 취소는 금지

**BR-019** — 상태

✓ Sandbox workflow 검증 완료: 실제 Sandbox 앱 전체 지급 15/15(`SUCCESS` 9은 journal 1건 차변 = 대변
`UNCLAIMED` 6은 journal 0건과 예약 유지), 승인 재생은 outbox를 미늘리(EXP-102)

**BR-019** — 미정 범위

[FR-019/Q-013](requirements-index.md), [INV-016/INV-017](requirements-index.md), [ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [Issue #456](https://github.com/Neo1228/ATLAS/issues/456)

**BR-020** — 규칙과 불변조건

AI는 선택 기능이며 기본 비활성(`ATLAS_LLM_ENABLED=false`).
쇼핑 비서와 반품 권고는 돈 이동 미발생.
결제는 구매자의 PayPal 승인, 환불은 Seller의 기존 검수 호출이 실행

**BR-020** — 미정 범위

[FR-021/FR-022](requirements-index.md), [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [ADR-0110](../02-decisions/adr/ADR-0110-seller-return-refund-recommendation.md)

**INV-010** — 상태

신규 Cart checkout, Reorder 및 Campaign ticket은 Catalog 가용 여부 확인 뒤에만 쓰기 진행.
비가용 SKU가 하나라도 있으면 신규 Order, reservation, idempotency 및 Cart 변경 0건.
Campaign 주문의 기존 ticket은 unavailable 상태에서 주문 시도 시 slot 해제와 `CHECKOUT_FAILED`를 같은 transact

ion으로 commit한 뒤 HTTP 409; 기존 RESERVED/PAID Order, Inventory
Payment 및 Settlement는 변경 대상에서 제외

**INV-010** — 미정 범위

동시 비활성화 경합의 강한 serialization 비보장; [FR-013](requirements-index.md), [D-076](../00-governance/decision-log.md), [ADR-0021](../02-decisions/adr/ADR-0021-product-orderability-lifecycle.md)

**INV-011** — 상태

Checkout은 모든 line에 하나의 `pricingAt`을 적용.
OrderItem은 그 시점의 effective SKU unit price를 불변 snapshot으로 보존하며 이후 promotion 변경과 capture
refund 및 settlement 금액은 독립

**INV-011** — 미정 범위

`[startsAt, endsAt)` 경계와 full/partial refund, settlement 금액 검증; [FR-014](requirements-index.md), [BR-014](requirements-index.md)
[D-078](../00-governance/decision-log.md), [ADR-0023](../02-decisions/adr/ADR-0023-seller-sku-time-bounded-sale-price.md)

**INV-013** — 상태

Capped coupon의 `reserved_count + redeemed_count <= max_redemptions`.
Counter와 unique SellerOrder redemption ledger는 같은 DB transaction에서 갱신.
Reserve/redeem/release는 idempotent.

Unknown payment capacity held; multi-Seller checkout reservation atomic

**INV-013** — 미정 범위

PostgreSQL concurrency/failure tests 통과; [FR-016](requirements-index.md), [BR-016](requirements-index.md), [D-080](../00-governance/decision-log.md), [ADR-0025](../02-decisions/adr/ADR-0025-limited-coupon-redemption.md)
[EXP-023](../03-experiments/EXP-023-coupon-redemption-capacity.md)

**INV-014** — 규칙과 불변조건

PaymentAttempt 고정 USD 금액, 통화와 provider 결과의 일치 확인 전 order, inventory
coupon 및 ledger 완료 상태 전환 금지.
같은 provider operation/webhook replay에 따른 외부 payment effect 및 내부 posting 중복 금지

**INV-014** — 미정 범위

[D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0029](../02-decisions/adr/ADR-0029-order-payment-recovery-contract.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md)

**INV-015** — 규칙과 불변조건

Password는 encoded hash만 저장.
미검증 account는 login 불가.
Signup

verification 및 reset의 HTTP status/body는 account/email existence를 미노출; 응답 시간 평준화는 미제공.
Verification 및 password-reset token은 hash 저장, 단회 소비, 각각 24시간과 30분 만료.
Password reset은 refresh family와 미소비 MFA challenge를 revoke.

Login은 발급 전 row-locked current password hash 재검증.
Access JWT는 `iss`, `aud`, signature/algorithm 및 `exp` 검증.
Refresh token은 hash 저장과 rotation; consumed token reuse 시 family revoke.

TOTP secret은 external key 기반 AES-GCM ciphertext로 저장; TOTP time step은 account별 단회 소비.
Recovery code는 hash 저장과 단회 소비

**INV-015** — 상태

✓ PostgreSQL/MockMvc 통합 검증 ([EXP-101](../03-experiments/EXP-101-account-authentication-promise-matrix.md))

**INV-015** — 미정 범위

**External-blocked (proof in EXP-101):** live SMTP 설정이 없고 `127.0.0.1:25` 연결은 `Connection
RefusedError`로 실패.
필요한 외부 입력은 SMTP host, port 및 인증과 수신 mailbox; V1 코드는 설정된 SMTP를 사용하고 검증/재설정 token은 단회 소비.

**DECIDED-OUT:** 단일 signing key 교체의 production rotation은 V1 약속에서 제외; 대안은 key ring 기반 ove
rlap 검증.
**Revisit trigger:** production signing key를 처음 교체하기 전; acceptance는 새 key로 발급

전환 기간 old/new verify, 전환 종료 뒤 old key 거절을 실제 배포와 동등한 구성에서 확인

**INV-016** — 규칙과 불변조건

각 자동 payout은 provider batch/item identity를 최대 하나만 보유.
Seller lock 아래 신규 payout 예약액은 `max(0
SELLER_PAYABLE − pending payout − full pending refund commitments)` 이하.

Dispatch 이후 확정되는 refund가 이미 in-flight payout보다 먼저 payable을 줄이면 기존 payout을 취소/실패로 꾸미지 않고
negative payable을 risk metric으로 노출.
payout, amount, USD currency 및 fee facts가 일치하는 item `SUCCESS`와 (응답에 있으면) USD→USD

송금액과 동일한 양쪽 금액, 환율 1인 `currency_conversion` 근거만 `source_payout_id` journal 1건을 생성.
Provider fee/FX expense를 포함한 차변과 대변 합 일치 필요.
UNKNOWN/UNCLAIMED/NEEDS_REVIEW에서 evidence 없이 예약 해제나 새 provider ID 생성 금지

**INV-016** — 미정 범위

[FR-019/BR-019/INV-017](requirements-index.md), [ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [Issue #456](https://github.com/Neo1228/ATLAS/issues/456)

**INV-017** — 규칙과 불변조건

Provider refund request 전에 refundId/sellerId/amount별 full-amount reservation을 Settlement
에 기록.
신규 payout 가능액은 `max(0

SELLER_PAYABLE − pending payout reservations − pending refund reservations)`이며 final ref
und journal은 SELLER_RESERVE를 먼저 소비.
Refund와 payout dispatch는 같은 seller advisory lock으로 직렬화한다: 새 hold는 기존 REQUESTED/APPROVED

payout을 한 번 preempt하며 동일 refundId/facts replay는 이후 net-available payout을 미취소.
`recordRefund`는 facts가 일치하는 기존 RESERVED/POSTED hold만 소비하고 hold 누락과 불일치는 conflict.
Dispatch가 먼저면 refund 진행과 negative payable exposure 관측.

Hold는 provider success/journal 소비 또는 definitive no-transfer 이후에만 정리

**INV-017** — 상태

✓ PostgreSQL cross-domain race 및 hold replay/posting regression 통과

**INV-017** — 미정 범위

[FR-019/BR-019](requirements-index.md), [ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [Issue #456](https://github.com/Neo1228/ATLAS/issues/456)

로컬 복구와 잠금 범위 한정; 운영 환경 주장 제외.

```mermaid
sequenceDiagram
    actor Buyer as 구매자
    participant API as Campaign API
    participant Queue as 대기열 상태
    Buyer->>API: Campaign 접근
    API->>API: 판매 시작 여부 확인
    alt 판매 시작 전
        API->>API: 진입·순번 발급 안 함
    else 판매 시작 후
        API->>API: 자격 확인
        alt 부적격
            API->>API: 대기열 진입 안 함
        else 적격
            API->>Queue: 진입 처리와 서버 순번 발급
            Queue-->>API: ticket과 순번
            API-->>Buyer: ticket과 순번
            opt 활성 ticket에 같은 key로 재요청
                Buyer->>API: key와 payload 재전송
                alt payload 일치
                    API->>Queue: ticket 조회
                    Queue-->>API: 기존 ticket과 순번
                    API-->>Buyer: 기존 ticket과 순번 반환
                else payload 변경
                    API-->>Buyer: 거절, 기존 ticket 유지
                end
            end
            opt 만료 후 재진입
                Buyer->>API: 새 key로 진입
                API->>Queue: 전역 대기열 끝에 새 순번 부여
                Queue-->>API: 새 ticket과 순번
                API-->>Buyer: 새 ticket과 순번 반환
            end
        end
    end
    Note over Queue: (sellerId, skuId) 기준 Campaign 간 순번은 유일. Counter와 ticket은 한 transaction으로 commit하며 commit된 순서는 재시작 후에도 유지. 경합·lock 복구는 미정.
```

```mermaid
stateDiagram-v2
    state "사용 가능" as Available
    state "승인 완료" as Authorized
    state "결과 불명" as Unknown
    state "청구 대기" as CapturePending
    state "청구 거절" as CaptureDeclined
    state "승인 취소 대기" as VoidPending
    state "재고 보유" as Held
    state "재고 확정" as Claimed
    [*] --> Available
    Available --> Held: 예약
    Held --> Available: 만료
    Held --> Authorized: 승인
    Held --> Unknown: 불명
    Authorized --> CapturePending: 청구
    Authorized --> VoidPending: 만료/취소
    CapturePending --> Claimed: 성공
    CapturePending --> CaptureDeclined: 거절
    CapturePending --> Unknown: 불명
    CapturePending --> CapturePending: 대기
    CaptureDeclined --> VoidPending: 승인 유효
    CaptureDeclined --> Available: 비결제
    Unknown --> Claimed: 성공
    Unknown --> CapturePending: 대기
    Unknown --> CaptureDeclined: 거절
    Unknown --> VoidPending: 미청구
    Unknown --> Available: 비결제
    Unknown --> Unknown: 재조회
    VoidPending --> Available: 취소/만료
    VoidPending --> Claimed: 성공
    VoidPending --> Unknown: 불명

```

- Buyer 표시 timer는 첫 AUTHORIZE 제출 시점에 종료
  - 승인 대기 TTL은 `atlas.payment.approval-ttl`(기본 PT30M), 복구 재시도는 24시간 창(`atlas.payment.recovery.max-age`, [ADR-0106](../02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md)/D-185)으로 종료
  - 결제 대조의 SLO 수치는 미정
