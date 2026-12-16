# 요구사항 인덱스

ATLAS의 기능, 비기능 요구사항과 업무 규칙, 미결정 질문을 상태, 연결 근거와 함께 모은 색인. 처음 읽는 사람은 표의 `상태`와 `연결` 열로 구현 여부와 결정 기록을 함께 확인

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

- 승인 기준: FR-001/FR-002/NFR-002의 Gate 2 Buyer 흐름. Seller-SKU 공유 재고, 전역 FIFO는 [D-049](../00-governance/decision-log.md), V6 새로 시작 안전 조건은 [D-055](../00-governance/decision-log.md) 참조
- 변경 원칙: Gate 2 기준 소급 변경 금지
- D-060의 단일 Seller Cart는 당시 범위 기록
  - 현재 Buyer-wide Cart, Seller별 주문은 [D-071](../00-governance/decision-log.md) 및 [ADR-0016](../02-decisions/adr/ADR-0016-buyer-wide-cart-multi-seller-checkout.md) 기준
  - Gate 2 baseline은 과거 검증 기준으로 보존
- 미결 정책과 가정은 아래 [Q 목록](#assumptions-and-open-questions)에 기록

FR-001: 기능 / ✓ Gate 2 기준 / 미정

Seller 소유 SKU
Campaign은 Seller-SKU를 참조해 재고, FIFO/K 공유
초기 시나리오는 수량형 SKU, 예약당 1개, 판매 시작 뒤 적격 요청만 대기열 진입

`sellerId`는 데이터 식별자이며 인증 수단으로 사용 금지

연결: [Q-002/Q-003/Q-007/Q-010](#assumptions-and-open-questions), [BR-001/002](#business-rules-and-domain-invariants), [Issue #89](https://github.com/Neo1228/ATLAS/issues/89)

FR-002: 기능 / ✓ PayPal Sandbox 구현 / P1

재고 hold 이후 PayPal buyer approval 및 authorization/capture를 단계별 호출
확인된 capture만 재고 claim
응답이 불명확하면 같은 payment attempt와 hold를 유지하고 provider 상태를 재조정

주문, 정산 원장은 KRW, PayPal 요청은 ADR-0030의 고정 USD 환율 스냅샷 사용
PayPal credential 또는 선택한 환율 provider의 유효한 최신 quote가 없으면 요청 거절
기본 BOK ECOS는 API key가 필요하고, local/Sandbox는 무가입 Frankfurter를 명시적으로 선택하는 옵션 제공

연결: [FR-017/BR-017/INV-014](requirements-index.md), [Q-004/Q-005/Q-008](#assumptions-and-open-questions), [D-081/D-128](../00-governance/decision-log.md),
[ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md), [ADR-0065](../02-decisions/adr/ADR-0065-frankfurter-sandbox-fx-provider.md), [Issue #191](https://github.com/Neo1228/ATLAS/issues/191)

FR-003: 기능 / ✓ 구현 / P1

확인된 `CAPTURED` attempt의 OrderItem snapshot gross KRW를 `PSP_CLEARING` 차변, `SELLER_PAYABLE` 대변으로 기록
Seller는 `recorded_at` 기준 `[from,to)` read-only statement 조회
BuyerCheckout capture는 Seller별 allocation, capture는 양수, local refund reversal은 음수

PSP/bank reconciliation, fee, reserve와 회계 정정 정책은 [Q-006](#assumptions-and-open-questions)에 기록

연결: [Q-006](#assumptions-and-open-questions), [D-066/D-068/D-075/D-081](../00-governance/decision-log.md), [ADR-0011](../02-decisions/adr/ADR-0011-gross-capture-settlement-ledger.md),
[ADR-0013](../02-decisions/adr/ADR-0013-pre-shipment-refund-recording.md), [ADR-0020](../02-decisions/adr/ADR-0020-seller-settlement-statement.md), [Issue #115](https://github.com/Neo1228/ATLAS/issues/115), [Issue #163](https://github.com/Neo1228/ATLAS/issues/163)

FR-004: 기능 / ✓ PR #90 초기 기준; SKU 정책 소유는 D-061로 조정 / 미정

Seller UUID와 V6 clean-start 조건 유지
당시 Seller-SKU 등록이 `initialStock`과 전역 K를 설정했으나, D-061에 따라 Catalog는 Product/SKU를, Admission은 queue K
policy를 소유

V1–V5 application table에 행이 있으면 DDL 전 실패; data mapping/backfill 미수행
`sellerId`는 인증, 인가 수단에서 제외

연결: [D-049/D-055/D-061](../00-governance/decision-log.md), [Q-002/Q-003/Q-007](#assumptions-and-open-questions), [Issue #89](https://github.com/Neo1228/ATLAS/issues/89)

FR-005: 기능 / ✓ 구현, PostgreSQL CI 통과 (PR #150) / PostgreSQL CI 통과

Buyer당 Cart 1개
Line key는 `(sellerId, skuId)`.
Checkout은 `BuyerCheckout` 1건과 Seller별 `PurchaseOrder` 1건씩 생성

현재 가격, 상품 정보를 OrderItem에 snapshot하고 모든 Seller의 재고를 하나의 transaction에서 예약
결제 attempt, capture는 checkout당 1회
Campaign은 별도 경로

연결: [D-060/D-071](../00-governance/decision-log.md), [ADR-0016](../02-decisions/adr/ADR-0016-buyer-wide-cart-multi-seller-checkout.md), [BR-004/INV-004](#business-rules-and-domain-invariants),
[Issue #148](https://github.com/Neo1228/ATLAS/issues/148), [PR #150](https://github.com/Neo1228/ATLAS/pull/150), [Backend CI](https://github.com/Neo1228/ATLAS/actions/runs/42181356177)

FR-006: 기능 / ✓ 2차 구현 기준 / 미정

Buyer는 이전 terminal Cart Order에서 Reorder 허용
원본 Order 불변
현재 Product/SKU와 stock을 일괄 확인하고 Idempotency-Key로 Cart merge 기록

기존 Cart가 비어 있지 않으면 명시적 확인 후 같은 SKU quantity 합산, 다른 line 유지
누락, 판매 불가 SKU가 있으면 Cart 변경 없이 전체 거절
Reorder 자체는 재고 예약 비대상

연결: [Q-011/Q-012](#assumptions-and-open-questions), [BR-005/INV-005](#business-rules-and-domain-invariants), [D-063](../00-governance/decision-log.md), [Issue #113](https://github.com/Neo1228/ATLAS/issues/113)

FR-007: 기능 / ✓ 구현, PostgreSQL Testcontainers/full check 통과 / PostgreSQL Testcontainers
대상 57 tests; 전체 Gradle check 154 tests/0 failures; bootJar 통과
GitHub CI 별도 확인

결제 완료된 모든 PurchaseOrder에 `OrderFulfillment` 1건 생성
결제, 재고 claim transaction에서 `UNFULFILLED`로 시작하고 Seller가 이행을 시작하면 `IN_PROGRESS`.
실제 출고마다 `Shipment`를 기록하며 여러 Shipment로 OrderItem 수량 분할 허용

line별 `출고 누계 + 배송 전 직접 환불 수량 <= 주문 수량`.
OrderItem seller와 PurchaseOrder seller는 V17 composite FK, service가 일치 검증
Summary는 `UNFULFILLED → IN_PROGRESS → PARTIALLY_SHIPPED → SHIPPED → DELIVERED`; 각 Shipment는 `SHIPPED → DELIVERED`.

외부 carrier 연동 미지원

연결: [D-065/D-073](../00-governance/decision-log.md), [ADR-0010](../02-decisions/adr/ADR-0010-order-fulfillment-lifecycle.md), [ADR-0018](../02-decisions/adr/ADR-0018-seller-order-shipments.md),
[Issue #117](https://github.com/Neo1228/ATLAS/issues/117), [PR #118](https://github.com/Neo1228/ATLAS/pull/118)

FR-008: 기능 / ✓ 구현, PostgreSQL 동시성 통합 테스트 및 PR CI 통과 (PR #153) / PostgreSQL
Testcontainers 통합 테스트, PR CI 통과

Pre-shipment refund는 기존 경계 유지
Delivered return은 Seller receipt 후 OrderItem별 PASSED/FAILED 검수
PASSED 수량만 local refund/restock, FAILED 수량은 claimed 유지

Idempotent; 재검수, write-off, 임의 return window 미지원

연결: [D-068/D-071](../00-governance/decision-log.md), [ADR-0013](../02-decisions/adr/ADR-0013-pre-shipment-refund-recording.md), [ADR-0016](../02-decisions/adr/ADR-0016-buyer-wide-cart-multi-seller-checkout.md),
[Issue #148](https://github.com/Neo1228/ATLAS/issues/148), [PR #150](https://github.com/Neo1228/ATLAS/pull/150), [Issue #151](https://github.com/Neo1228/ATLAS/issues/151), [PR #153](https://github.com/Neo1228/ATLAS/pull/153)

FR-009: 기능 / ✓ 구현, PostgreSQL CI 통과 (PR #130) / PostgreSQL CI 통과

Seller는 SKU별 signed capacity delta와 reason으로 재고를 정정
Same idempotency key/same facts는 replay, key 재사용/다른 facts는 conflict
Audit와 pool 변경은 atomic

연결: [BR-009/INV-006](#business-rules-and-domain-invariants), [D-069](../00-governance/decision-log.md), [ADR-0014](../02-decisions/adr/ADR-0014-seller-inventory-capacity-adjustment.md),
[Issue #126](https://github.com/Neo1228/ATLAS/issues/126), [PR #128](https://github.com/Neo1228/ATLAS/pull/128), [PR #130](https://github.com/Neo1228/ATLAS/pull/130), [Backend CI](https://github.com/Neo1228/ATLAS/actions/runs/41976338756)

FR-010: 기능 / 대체됨, 역사 기록 / —

초기 payment-operation progression 요구사항
현재 PayPal Sandbox provider, recovery 계약의 기준: [FR-002/FR-017](requirements-index.md), [D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md)

연결: [D-070](../00-governance/decision-log.md), [ADR-0015](../02-decisions/adr/ADR-0015-initial-payment-progression.md), [Issue #127](https://github.com/Neo1228/ATLAS/issues/127),
[PR #129](https://github.com/Neo1228/ATLAS/pull/129), [PR #131](https://github.com/Neo1228/ATLAS/pull/131)

FR-011: 기능 / ✓ 구현, PostgreSQL Testcontainers 통합 검증 / PostgreSQL Testcontainers 통합 테스트
7건, 실패 0건
동시 same-key/same-facts replay, changed-facts conflict, capacity 보존 확인

Seller 소유 fulfillment location의 code/name, non-negative priority, active flag 관리
Seller PurchaseOrder와 Campaign 주문은 모든 line을 충족하는 active location 하나를 priority ASC,
UUID ASC로 선택; Seller 주문 분할 금지

기존 재고의 V16 DEFAULT 매핑
Reservation과 PurchaseOrder에 선택 location을 저장해 payment, release, return-restock에 재사용
Reorder의 location 적합성 사전 확인과 checkout 재검증

같은 Seller/SKU 간 available-only transfer는 atomic, idempotent, capacity-conserving하게 이전

연결: [D-072](../00-governance/decision-log.md), [ADR-0017](../02-decisions/adr/ADR-0017-seller-fulfillment-locations.md), [BR-011/INV-008](#business-rules-and-domain-invariants),
[Issue #157](https://github.com/Neo1228/ATLAS/issues/157), [PR #158](https://github.com/Neo1228/ATLAS/pull/158)

FR-012: 기능 / ✓ 구현, PostgreSQL 통합 검증 완료 / PostgreSQL Testcontainers `ProductCategoryHierarchyIntegrationTest` 2/2, category
migration integration tests 3/3, catalog category service/product tests 18/18; latest
full Gradle check passed

Seller는 Seller-owned single-parent `ProductCategory` tree 관리
Seller별 `code`는 고유하고 immutable이며, `name` 수정 허용
Product는 같은 Seller의 category 하나 이상에 연결; 생성 시 category 미지정, 빈 목록은 `UNCATEGORIZED` 단독 지정

수정 요청은 비어 있지 않은 목록 필수; 중복, `UNCATEGORIZED` 혼합은 거절
응답의 `categoryIds`는 UUID 오름차순
Seller-scoped filter는 지정 category와 descendants 중 하나라도 연결된 상품을 한 번만 반환하며 기존 visibility,

name query, UUID order 유지
V20 계층과 cursor v4 계약 유지; V29는 기존 category를 primary로 보존
Global taxonomy, tag, archive,

ranking, ML, stock filter 제외

연결: [D-077/D-083](../00-governance/decision-log.md), [BR-012/INV-009/Q-010](#business-rules-and-domain-invariants), [ADR-0022](../02-decisions/adr/ADR-0022-seller-category-hierarchy.md),
[Issue #168](https://github.com/Neo1228/ATLAS/issues/168), [PR #169](https://github.com/Neo1228/ATLAS/pull/169), [D-074](../00-governance/decision-log.md), [ADR-0019 이력](../02-decisions/adr/ADR-0019-seller-product-categories.md)

FR-013: 기능 / ✓ PostgreSQL Testcontainers/full Gradle check 통과: 38 suites, 196 tests, 0
failures/errors/skips; `bootJar` 성공 / PostgreSQL Testcontainers + 전체 Gradle check: 38 suites,
196 tests, 0 failures/errors/skips; bootJar 성공

Catalog Product는 전역 `ACTIVE`/`INACTIVE`와 `ONLINE_STORE`/`CAMPAIGN`별 가용 여부를 관리
새 Product와 V19 이전 Product는 ACTIVE이고, 두 채널 사용 대상
공개 목록, 상세와 일반 구매는 ONLINE_STORE만, Campaign 생성,

오픈, 대기열 진입, 주문은 CAMPAIGN만 확인
비가용 신규 요청은 부작용 없이 거절; 기존 ticket은 주문 시도에서 slot 해제, terminal 실패
기존 Order, 예약은 유지

연결: [Q-010](#assumptions-and-open-questions), [BR-013/INV-010](#business-rules-and-domain-invariants), [D-076](../00-governance/decision-log.md),
[ADR-0021](../02-decisions/adr/ADR-0021-product-orderability-lifecycle.md), [Issue #165](https://github.com/Neo1228/ATLAS/issues/165), [PR #166](https://github.com/Neo1228/ATLAS/pull/166)

FR-014: 기능 / ✓ local PostgreSQL Testcontainers/full Gradle check 통과: 42 suites, 207
tests, 0 failures/errors/skips; `bootJar` 성공 / 미정

Seller는 SKU별 기간 한정 sale price 설정, 교체, 취소
Cart는 현재 effective price 표시; Checkout은 하나의 pricing time으로 Catalog 가격을 재검증하고 OrderItem에
실제 단가 snapshot

Refund, settlement는 이 snapshot 사용

연결: [BR-014/INV-011](requirements-index.md), [D-078](../00-governance/decision-log.md), [ADR-0023](../02-decisions/adr/ADR-0023-seller-sku-time-bounded-sale-price.md),
[Issue #183](https://github.com/Neo1228/ATLAS/issues/183), [PR #184](https://github.com/Neo1228/ATLAS/pull/184)

FR-015: 기능 / ✓ 구현 / JDK 25 + local PostgreSQL Testcontainers full Gradle check 통과: 41
suites, 212 tests, 0 failures/errors/skips; `bootJar` 성공

Seller는 기간 한정 fixed-amount coupon을 관리
Checkout은 SellerOrder별 최대 1개를 적용하고 할인액을 line에 배분
Order snapshot 기준 partial refund, settlement

연결: [BR-015/INV-012](requirements-index.md), [D-079](../00-governance/decision-log.md), [ADR-0024](../02-decisions/adr/ADR-0024-seller-coupon-allocation.md), [Issue #186](https://github.com/Neo1228/ATLAS/issues/186)

FR-016: 기능 / ✓ 구현 / JDK 25 + local PostgreSQL Testcontainers full Gradle check 통과: 42
suites, 218 tests, 0 failures/errors/skips; `bootJar` 성공
Local k6 비교: [EXP-023](../03-experiments/EXP-023-coupon-redemption-capacity.md); 운영 용량으로 해석 금지

Seller는 선택적으로 전체 사용 한도를 설정하고 예약, 사용 완료, 잔여 횟수를 조회
사용량 제한 쿠폰은 Checkout 중 예약하고, capture 확정 후에만 사용 완료로 전환
비결제가 확정된 경우에만 예약 해제; 결제 결과가 불명확하면 대조 완료까지 예약 유지

연결: [BR-016/INV-013](requirements-index.md), [D-080](../00-governance/decision-log.md), [ADR-0025](../02-decisions/adr/ADR-0025-limited-coupon-redemption.md), [Issue #189](https://github.com/Neo1228/ATLAS/issues/189)

FR-017: 기능 / ✓ 구현 / P1

PayPal Sandbox buyer approval, authorization/capture/void/refund, KRW 원장과 USD 요청 간 고정
FX 스냅샷, provider 금액 대사, webhook signature verification과 unknown-result reconciliation
Settlement ledger는 확인된 외부 결과만 반영

연결: [BR-017/INV-014](requirements-index.md), [D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md),
[ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md), [Issue #191](https://github.com/Neo1228/ATLAS/issues/191)

FR-018: 기능 / ✓ 구현, PostgreSQL 통합 검증 완료 / P1

Buyer, Seller account email verification, password login, 10분 JWT
access, 7일 opaque refresh token, 30일 family expiry,
rotation, reuse revocation

Password reset은 30분 단기 token, 기존 session revoke
선택형 TOTP MFA와 5분 login challenge, 단회 recovery code
모든 protected operation에서 authenticated account의 Buyer/Seller ownership 검증

약속별 test assertion과 route census는 [EXP-101](../03-experiments/EXP-101-account-authentication-promise-matrix.md)

연결: [BR-018/INV-015](#업무-규칙과-도메인-불변조건), [Q-007](#가정과-미결정-사항), [D-082/D-168](../00-governance/decision-log.md),
[ADR-0027](../02-decisions/adr/ADR-0027-account-jwt-authentication.md), [Issue #206](https://github.com/Neo1228/ATLAS/issues/206) (최초 구현, 닫힘), [Issue #672](https://github.com/Neo1228/ATLAS/issues/672)

FR-019: 기능 / ✓ 로컬 `check`, PostgreSQL, 실제 PayPal Sandbox 앱 전체 E2E 검증 완료(지급 15/15 기대 종결,
EXP-102) / P1

Seller는 active verified account와 operator-reviewed 국가의 payout profile로 지급을 요청하며, 금액은
원장 잔액에서만 산출
승인과 durable PostgreSQL outbox는 원자적이며 provider call은 transaction 밖에서 실행

UNKNOWN/UNCLAIMED/미확정 refund는 예약을 유지하고, refund는 미전송 payout보다 우선
Provider item 성공과 수령 통화 근거를 검증한 경우만 balanced payout journal을 만들며 1% FX rounding cap을
넘는 소액은 자동 미전송

V1은 feature-off Sandbox, USD, 지원 profile 한정, audited manual fallback 허용; 정기
지급, KRW 자동 환전, payout webhook 소비는 제외
Live 지급은 열지 않는다: 보내는 국가 적격성, Payouts 활성화, funding, 계약 수수료가 외부 입력을 기다리는 외부 차단 gate([ADR-0078](../02-decisions/adr/ADR-0078-payout-operator-controls-production-gate.md))

연결: [BR-019/INV-016/INV-017](#business-rules-and-domain-invariants), [Q-013](#assumptions-and-open-questions), [ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [Issue #456](https://github.com/Neo1228/ATLAS/issues/456)

FR-020: 기능 / ✓ 구현 / 미정

상품 관련도 검색 `GET /api/products/search`.
DB의 LC_CTYPE에 의존하지 않는 n-gram 방식으로 검색
선택 구성(기본 꺼짐): 공개 검색 Redis read cache([EXP-161](../03-experiments/EXP-161-catalog-search-redis-cache.md), [EXP-165](../03-experiments/EXP-165-catalog-cache-singleflight.md)), 이벤트로 채우는 검색 read model(운영 전환 기각, [D-222](../00-governance/decision-log.md), [ADR-0168](../02-decisions/adr/ADR-0168-catalog-search-read-model-event-sync.md))

연결: [D-188](../00-governance/decision-log.md), [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md)

FR-021: 기능 / ✓ 구현(선택 기능, 기본 꺼짐) / 미정

Buyer 대화형 쇼핑 비서 `POST /api/buyers/{buyerRef}/assistant/turns`.
서버가 정한 도구 6개만 실행하고, 구매자 지출 상한(`PUT /api/buyers/{buyerRef}/assistant/spending-cap`)과 구매자 확인 아래에서만 장바구니와 PayPal 승인 링크를 실행

연결: [BR-020](#업무-규칙과-도메인-불변조건), [D-188](../00-governance/decision-log.md), [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md)

FR-022: 기능 / ✓ 구현(LLM 검토 층은 기본 꺼짐) / 미정

Seller 반품 권고 `POST /api/sellers/{sellerId}/orders/{orderId}/returns/{returnId}/recommendation`.
결정 규칙이 줄별로 판정하고 권고는 읽기 전용
환불은 Seller의 기존 검수 호출만 실행

연결: [BR-020](#업무-규칙과-도메인-불변조건), [D-189](../00-governance/decision-log.md), [ADR-0110](../02-decisions/adr/ADR-0110-seller-return-refund-recommendation.md)

FR-023: 기능 / ✓ 구현 / P1

PayPal 쪽에서 시작된 환불, capture 역전은 기존 환불 분개로 Seller에게서 공제
capture 거절은 돈을 움직이지 않고 검토로 유지
분쟁 중에는 분쟁 금액만큼 Seller 송금을 보류하고, 판매자 패소(`RESOLVED_BUYER_FAVOUR`)일 때만 돌려준 금액을 공제

연결: [D-191](../00-governance/decision-log.md), [D-196](../00-governance/decision-log.md), [ADR-0111](../02-decisions/adr/ADR-0111-provider-originated-refunds-and-disputes.md), [ADR-0115](../02-decisions/adr/ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md)

FR-024: 기능 / ✓ 구현 / P1

정지, 폐쇄된 Seller는 판매, 결제 제출, 지급 송금이 차단
결제 완료 주문은 운영자가 Seller 환불 경로로 반환

연결: [D-192](../00-governance/decision-log.md), [ADR-0112](../02-decisions/adr/ADR-0112-seller-suspension-stops-sales-and-holds-payouts.md)

FR-025: 기능 / ✓ 구현 / 미정

Buyer 한 명의 미결 checkout은 1건, 예약 수량 합은 50개로 제한
서버가 cart 잠금 아래에서 확인
만료시킨 hold와, 30분 안에 합 5분 넘게 잡았다가 취소한 hold의 SKU는 30분 동안 재점유 불가

연결: [D-193](../00-governance/decision-log.md), [D-196](../00-governance/decision-log.md), [ADR-0113](../02-decisions/adr/ADR-0113-buyer-checkout-hold-limits.md), [ADR-0115](../02-decisions/adr/ADR-0115-dispute-payout-hold-expired-refund-operator-and-cancel-cooldown.md)

FR-027: 기능 / ✓ 구현(PostgreSQL 통합 검증) / 미정

Seller는 광고 캠페인, 소재, 일일 예산과 입찰 CPM을 관리하고 OpenRTB 2.x 부분집합 입찰로 노출 광고를 집행
입찰 성공 시 같은 transaction에서 예산 예약, 경매 결과(승리, 패배)와 노출, 클릭, 전환 이벤트를 상태 전이로 반영
노출 과금은 예약 원장에서 한 번만 차감하고, 원장, 예산 버킷, 예약 합계를 대조 조회
일일 예산 버킷은 캠페인, 날짜별 N개 샤드로 분산하며 합계 한도와 예약 소유 샤드를 유지

연결: [ADR-0171](../02-decisions/adr/ADR-0171-ad-openrtb-bidding-and-budget-ledger.md), [ADR-0172](../02-decisions/adr/ADR-0172-ad-budget-bucket-sharding.md), [D-264](../00-governance/decision-log.md), [D-265](../00-governance/decision-log.md), [#1283](https://github.com/Neo1228/ATLAS/issues/1283), [#1285](https://github.com/Neo1228/ATLAS/issues/1285)

FR-028: 기능 / ✓ 구현(PostgreSQL 통합 검증) / 미정

광고 소재는 catalog에서 실제 판매 가능한 Seller SKU와 상품에 연결되고 OpenRTB 랜딩이 실제 상품 API를 가리킴
전환 이벤트는 `OrderService`의 PAID 주문과 판매자, 상품 일치, 선행 클릭과 last-click 귀속 창을 검증한 뒤 bid당 1건만 수용
같은 OpenRTB `request_id`와 `imp_id` 재시도는 다중 인스턴스에서 중복 예약 없이 no-bid 응답

연결: [ADR-0173](../02-decisions/adr/ADR-0173-ad-retail-media-order-attribution.md), [D-266](../00-governance/decision-log.md), [#1287](https://github.com/Neo1228/ATLAS/issues/1287)

FR-029: 기능 / ✓ 구현(PostgreSQL·Redis 통합 검증) / 미정

캠페인은 `ASAP`·`EVEN` pacing을 선택하고 `EVEN`은 UTC 하루 경과 비율만큼 샤드 예산을 예약
캠페인은 사용자 빈도 상한과 창을 설정하고 Redis sorted set sliding window Lua로 인스턴스 간 공유
전환은 일치하는 PAID 주문 항목 금액을 전환 가치로 귀속하고 `/stats`에 전환 금액과 ROAS를 제공

연결: [ADR-0174](../02-decisions/adr/ADR-0174-ad-pacing-frequency-cap-value.md), [D-267](../00-governance/decision-log.md), [#1289](https://github.com/Neo1228/ATLAS/issues/1289)

FR-030: 기능 / ✓ 구현(PostgreSQL 통합 검증) / 미정

광고 클릭 token이 장바구니 항목, checkout, 주문 항목까지 보존되고 commerce는 ad 모듈에 의존하지 않음
전환 API는 주문 항목 token이 예약 token과 일치할 때만 수용하고, 서버 reconciliation 작업자가 PAID 주문 전환을 멱등 기록

연결: [ADR-0175](../02-decisions/adr/ADR-0175-ad-click-attribution-token-reconciliation.md), [D-268](../00-governance/decision-log.md), [#1291](https://github.com/Neo1228/ATLAS/issues/1291)

> 다주문 귀속 후보 [#1338](https://github.com/Neo1228/ATLAS/issues/1338): [EXP-223](../03-experiments/EXP-223-ad-multi-order-attribution.md)은 **실행하지 않음**. FR-030의 기존 검증은 같은 토큰에 여러 주문이 연결된 경우까지 입증하지 않는다. 기본값은 `legacy`다.

FR-031: 기능 / ✓ 구현(PostgreSQL 통합 검증) / 미정
FR-032: 기능 / ✓ 구현(PostgreSQL 통합 검증) / 미정
FR-033: 기능 / ✓ 구현(PostgreSQL 통합 검증) / 미정
FR-034: 기능 / ✓ 구현(PostgreSQL 통합 검증) / 미정
FR-035: 기능 / ✓ 구현(PostgreSQL 통합 검증) / 미정
FR-036: 기능 / ✓ 구현(단위·계약 검증, 통합 CI 대기) / [도메인별 처리 순서와 조회 최신성](../02-decisions/domain-ordering-and-freshness.md), [ADR-0190](../02-decisions/adr/ADR-0190-domain-ordering-freshness-and-terminology.md)
FR-037: 기능 / ✓ 구현(설정·회귀 테스트, 통합 검증) / [플랫폼 설정·관측·복구 경로](../02-decisions/adr/ADR-0191-platform-config-recovery-and-observability.md), [운영 가이드](../operations-guide.md)
FR-038: 기능 / ✓ 구현(단위·설정 검증, CI 대기) / [프로토콜·통신 경계](../02-decisions/protocol-communication-boundaries.md), [ADR-0192](../02-decisions/adr/ADR-0192-infra-data-structures-and-protocol-boundaries.md), [EXP-213](../03-experiments/EXP-213-infra-data-structures-and-protocol-verification.md)

광고 전환은 일치 주문 항목별 금액 스냅숏과 함께 bid당 1건만 기록되고 원 전환 이벤트는 DB에서 불변
완료된 주문 환불은 원 전환을 수정하지 않고 멱등 `RETRACT` 보정으로 기록되며 `/stats` 전환 가치·ROAS는 원 전환과 보정 합계의 순액
PENDING·FAILED 환불은 보정 0건, 완료 전환 뒤 다음 reconciliation에서 한 번 반영되고 광고 장애는 환불 완료를 막지 않음

연결: [ADR-0183](../02-decisions/adr/ADR-0183-ad-conversion-refund-adjustment.md), [D-276](../00-governance/decision-log.md), [#1308](https://github.com/Neo1228/ATLAS/issues/1308)

NFR-001: 비기능 / ✓ 구현 / P1

Authenticated Buyer, Seller 간 데이터, 권한 격리
`buyerRef`, `sellerId`, resource UUID만으로 접근 허용 금지

연결: [BR-018/INV-015](#업무-규칙과-도메인-불변조건), [Q-007](#가정과-미결정-사항), [ADR-0027](../02-decisions/adr/ADR-0027-account-jwt-authentication.md), [Issue #206](https://github.com/Neo1228/ATLAS/issues/206)

NFR-002: 비기능 / ✓ Gate 2 보고 profile / 미정

전체 Buyer 흐름의 60분 합성 session 10,000건 기준 부하와 2배, 4배 비교 부하 기록
보고 전용이며 운영 SLO, 합격 기준에서 제외
metric 계약은 Q-008 기준

연결: [Q-008](#assumptions-and-open-questions), [Issue #66](https://github.com/Neo1228/ATLAS/issues/66)

FR-026: 기능 / ✓ 구현 / 미정

출고 전 split location 주문에서 Seller가 order item과 fulfillment location 단위로 수량을 취소
`POST /api/sellers/{sellerId}/orders/{orderId}/cancellations`는 location별 할당량과 기존 취소 수량을 검증하고, 환불 확정 시 지정 location에만 재입고
기존 refund, settlement, payment 경로와 Seller ownership, Idempotency-Key 규칙 재사용

연결: [ADR-0158](../02-decisions/adr/ADR-0158-location-scoped-seller-cancellation.md), [EXP-177](../03-experiments/EXP-177-split-location-remote-e2e.md), [운영 가이드](../operations-guide.md#위치별-출고-전-부분-취소-adr-0158), [Issue #1163](https://github.com/Neo1228/ATLAS/issues/1163)

NFR-003: 비기능 / ✓ 구현(local filter 기본 켜짐, 2-replica global gate 기본 꺼짐) / 미정

HTTP 진입에서 priority(`CRITICAL`, `HIGH`, `NORMAL`, `LOW`, `BACKGROUND`)별 in-flight 상한을 적용하고, 초과 요청은 queue 없이 503 `LOAD_SHED`와 `Retry-After`로 거절
2 replica 이상에서는 Redis global budget으로 CRITICAL, HIGH를 제한
인기 상품 critical-limit 8~36의 효과와 한계는 [EXP-181](../03-experiments/EXP-181-hot-sku-4a-shed-limit.md)

연결: [ADR-0157](../02-decisions/adr/ADR-0157-prioritized-load-shedding.md), [ADR-0159](../02-decisions/adr/ADR-0159-global-load-shedding-concurrency.md), [EXP-158](../03-experiments/EXP-158-prioritized-load-shedding.md), [EXP-159](../03-experiments/EXP-159-two-replica-global-load-shedding.md), [운영 가이드](../operations-guide.md#과부하-load-shedding-adr-0157)

<!-- markdownlint-disable MD033 -->

<a id="project-context-and-scope"></a>

## 프로젝트 배경과 범위

목표, 경계, 성공 기준

### 목적과 장기 범위 — 목표 확정, 후속 업무 상세·순서 미정

- 목적: **PayPal AI Hackathon** 참가용 full e-commerce platform. Catalog / 구매 / 결제 / fulfillment 흐름과 transaction 정합성까지 구현하고 검증
- 현재 구현: Catalog/category/channel availability, Buyer-wide Cart와 multi-Seller Order
- 현재 구현(계속): Campaign admission, location inventory, PayPal Sandbox, account/JWT
- 현재 구현(계속): shipment/return, internal settlement ledger와 statement
- 상세 계약: 아래 FR/BR/INV 항목
- 미정 정책과 확장 순서: [Q-002](#assumptions-and-open-questions), [Q-003](#assumptions-and-open-questions), [Q-006](#assumptions-and-open-questions), [Q-010](#assumptions-and-open-questions)

| 영역 | 대표 흐름 | 구현 상태, 남은 정책 |
|---|---|---|
| Catalog, Seller | Product/SKU, category, channel, price, coupon | 핵심 흐름 구현. taxonomy, multi-category, ranking은 Q-010 |
| 구매, Order | Catalog, Buyer Cart, checkout, Reorder, payment | 일반 구매 흐름 구현. 다수량, channel inventory는 Q-002 |
| Campaign, Admission | FIFO queue, ticket, checkout slot, idempotency | 핵심 흐름 구현. 운영 K/TTL, tombstone은 Q-003 |
| Inventory | Location routing, reservation, transfer, capacity | 기본 흐름 구현. 재입고, 판매 중 조정 정책은 Q-002 |
| Order 이후 | Shipment, Return, refund, ledger, statement | 핵심 흐름 구현. return 기간, write-off, 재검수는 Q-006/Q-010 |

장기 범위와 현재 경계:

- 결제 provider는 PayPal Sandbox; provider operation / order / fulfillment 상태는 분리. 확정 결과만 내부 ledger와 재고에 반영 ([D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0029](../02-decisions/adr/ADR-0029-order-payment-recovery-contract.md))

확정된 경계:

- `buyerRef`, `sellerId`는 resource ID이며 인증 정보로 사용 금지. Account principal과 Buyer/Seller ownership 검사 ([D-082](../00-governance/decision-log.md), [ADR-0027](../02-decisions/adr/ADR-0027-account-jwt-authentication.md))
- 최초 판매 모델은 수량형 SKU. 지정 좌석, 시간대 판매는 Q-002/Q-010에서 추가 정책 결정
- 성능 profile은 Q-008의 합성 workload와 해당 data shape에 한정해 해석

제안된 성공 기준:

- 정책, 불변조건을 검증 가능한 시나리오에 연결
- 장애, 경합, 복구 절차와 한계를 기록
- 성능, 복구 주장은 환경을 명시한 반복 측정 근거 필수
- SLO, RPS, p95/p99 목표는 미정

<a id="assumptions-and-open-questions"></a>

## 가정과 미결정 사항

상태: `✓ 해결`, `? 미정`, `△ 가정`(측정 근거 없음). 기준 해결과 세부 경계 확정은 별도

Q-002: ✓ V1 결정: 공유 pool 유지(가정)

Cart 다수량 주문은 OrderItem, Reservation 수량으로 지원; Campaign ticket 주문은 주문당 1개
Inventory pool key는 Seller, SKU, location이며 판매 채널 구분 없이 재고 공유; channel-specific
allocation 정책은 미정

Seller capacity adjustment와 D-068의 배송 전 부분 환불, 검수 완료 반품 재고 복원은 구현
Capture/claim 후 direct cancellation은 별도 허용 전이가 아니며, 첫 출고 전은 BR-008/ADR-0013의 환불, 출고 후는
수령, 검수 완료 return을 사용

Provider refund 확인 전 재고 복원, 정산 reversal은 미적용
남은 정책은 판매 중 capacity adjustment와 재입고 통제
Location routing은 D-072/FR-011, V6 데이터 전환 안전은 D-055 참조

**결정(가정):** V1은 채널 구분 없는 공유 pool, 채널별 할당 부재
바꿀 조건: 같은 SKU의 Campaign이 일반 판매를 소진시켰다는 Seller 신고 또는 채널별 안전 재고 요구
([ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), D-153)

Q-003: ✓ 운영 값 결정(가정); tombstone 정리, buyer별 live ticket 1개 규칙은 구현(값은 가정)

Seller-SKU 전역 FIFO/K, Campaign별 idempotency, ticket TTL, 판매 시작 후 자격 확인은 확정
전역 K는 Admission 소유 policy로 구성
K와 ticket TTL 기본값은 코드에 없고 요청이 값 제공

합성 구매자 모형(구매자 300명, 재고 60)에서 K 5~100 × TTL 30~300초를 실제 `AdmissionService`, `OrderService`, PostgreSQL로 측정(칸당
n=5, 100회, 가상 시계): oversell, K
초과, 순번 위반 0

TTL은 대기 한도이자 slot 획득 뒤 시작 한도이고, `startCheckout` 뒤 slot은 TTL이 아니라 10분 checkout window로 해제
K 50 이상에서는 접수가 재고에서 시작 후 포기 예약을 뺀 값(평균 47.4~48.0)에 머물고, K 20, TTL 300초는 56.2로 더 많이 팔지만
대기 만료로 평균 약 98명 손실

구매자 행동은 가정이라 운영 K/TTL은 미정
미정: 운영 K/TTL(실제 시간 분포 필요), tombstone 정리, payload 필드,
bot/auth, lock timeout/deadlock 복구

([D-145](../00-governance/decision-log.md), [EXP-086](../03-experiments/EXP-086-admission-k-ttl-and-authorize-window.md)) **결정(가정):** K 기본 50(상한 10,000), ticket TTL 기본 PT2M(상한
PT2H), `lock_timeout` 5초, 잠금 실패 503 + Retry-After, ticket payload 9개 필드
유지, 타 구매자 정보 비노출, 인증 Buyer만, 요청률은 게이트웨이(주체당 ticket 조회

2회/초, join 1회/초), live ticket 1개 규칙과 tombstone 정리(보존 30일, 간격
10분, batch 500)는 구현했다([ADR-0088](../02-decisions/adr/ADR-0088-admission-tombstone-purge-and-live-ticket-limit.md), [EXP-092](../03-experiments/EXP-092-admission-tombstone-purge-and-live-ticket.md), [D-158](../00-governance/decision-log.md)): 정리는 주문이 가리키는 ticket을 지우지 않고 속성으로
비활성화하고, live 규칙의 join 지연 비용은 확인 0건

가정: EXP-086 구매자 모형
([ADR-0083](../02-decisions/adr/ADR-0083-admission-operational-values-and-lock-failure.md), [EXP-090](../03-experiments/EXP-090-admission-lock-failure-and-tombstone-size.md), D-149, D-150)

Q-004: ✓ 목표 결정(가정); 실측 p50/p95/p99는 부재

D-025~D-030: PSP 전 hold, AUTHORIZE → CAPTURE, capture 성공 후 재고 claim
확인된 hold부터 첫 AUTHORIZE 제출까지 합성 10분, 연장 미허용
PayPal 문서상 authorization은 29일 유효, capture는 3일 honor period 안에 권장([EXP-086](../03-experiments/EXP-086-admission-k-ttl-and-authorize-window.md#문서가-말하는-것))

Sandbox 3회에서 `expiration_time`은 생성 + 29일(696시간)이고 응답에 honor 필드는 부재
repo의 10분(checkout window), 30분(approval TTL)은 authorization 생성 전 구간이라 honor를 쓰지 않고,
결과 불명 복구 window 24시간은 honor 3일 미만(약 48시간 여유, 절대 상한으로는 증명하지 못함)

`expiration_time`은 이제 기록하고 운영자 검토 목록에 보이며, 만료, void된 authorization의 capture는 주문 조회로 확인해 VOIDED로 종결함([D-147](../00-governance/decision-log.md),
[ADR-0079](../02-decisions/adr/ADR-0079-paypal-definitive-rejection-and-authorization-expiry.md), 로컬 대역 n=1)
확정 거절 세 규칙은 실제 Sandbox에서 변이 14개, 42건(주문 생성), authorization 8개(capture, void)로 반례 없이

확인했고 일부 capture 뒤 void한 authorization은 422 `AUTHORIZATION_VOIDED`여도 capture가 있어 조회 대조가 필수을 확인
만료 거절 종결은 조회 `expiration_time` 경과 때만([D-160](../00-governance/decision-log.md#d-160), [ADR-0090](../02-decisions/adr/ADR-0090-paypal-rejection-rules-sandbox-evidence-and-expiry-guard.md), [EXP-094](../03-experiments/EXP-094-paypal-sandbox-rejection-rules-and-authorization-webhooks.md))
void는 `PAYMENT.AUTHORIZATION.VOIDED` webhook이 오지만(3회 중 2회, 순서 비보장) 미처리

reauthorize, 자동 void는 미다루
확인 0건: honor 이후 capture, 실제 만료 뒤 status, webhook, 승인 전 order 유효 기간
운영 TTL/SLO/분포(p50/p95/p99)는 buyer 실측이 없어 미정

([D-145](../00-governance/decision-log.md), [EXP-086](../03-experiments/EXP-086-admission-k-ttl-and-authorize-window.md)) **결정(가정):** checkout hold 10분 유지(연장 부재), approval 30분, 복구 window 24시간(honor 3일 대비
마진 48시간), AUTHORIZE→capture 목표 p50/p95/p99 = 2/5/10초(**목표, 측정값 미포함**), capture 확정 24시간
안 99.9%

([ADR-0084](../02-decisions/adr/ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md), D-151)

Q-006: ✓ V1(ID 대조 규칙은 실제 Sandbox 거래 레코드로 교차 검증, CSV 형식은 공식 문서, fixture 근거)
**Live gate LG-1**(실제 merchant 보고서 dry-run): ADR-0095

PayPal Balance Reconciliation report를 선택
수동 단일 CSV 업로드, header-driven `RH`/`RD`/`RF` parsing, 단일 파일 footer, detail 수 검증
응답은 Record/Related/Original ID, type/subtype, currency,

gross, 제공된 fee/net amount와 Transfer ID를 보존
Sale은 report `Record ID == provider_capture_id`; Refund는 `Record ID == provider_refund_id`와 `Related Record ID == refund.capture_id == provider_capture_id`를 exact equality로 대조
확인된 capture/refund 상태, currency와 signed gross amount까지 일치할 때만 `MATCHED`; top-level Order ID,

fuzzy, amount-only matching 금지
누락, 미확정은 `UNMATCHED`, ID/type/parent/amount/currency conflict 또는 ambiguous ID는 `MISMATCH`.
공개 문서는 필드 의미를 설명하지만 보편적 crosswalk을 미보증

그래서 규칙의 ID 쪽은 실제 Sandbox 거래 기록(Transaction Search `transaction_id`가 capture, refund ID와 같고 환불 기록의 `paypal_reference_id`가 원
capture ID와 같음, 기존 기록 109/109, 5/5와 새 결제 7/7, 환불 8/8)으로 교차 검증했고([EXP-103](../03-experiments/EXP-103-balance-report-id-crosswalk-real-sandbox.md)
), 공식 샘플 CSV 열 구성(Fees 행의 빈 Record ID, 총액,

`Total Net Fees`, `Net Transaction Amount`)을 파서에 반영
Balance CSV 자체는 이 저장소 자격 증명(REST 앱 키, 구매자 계정)으로 수신 불가(REST 경로 404 5건, 전달은 웹,
SFTP, 활성화는 PayPal 지원) V1은 CSV 형식을 공식 문서, fixture 근거로 유지

**Live gate LG-1**: 첫 실제 merchant 보고서를 매처에 dry-run으로 넣어 `Sale`, `Refund` 행이 모두 `MATCHED`이거나 provider 기록으로
설명되고 그 밖의 행은 사유 코드가 붙은 `UNMATCHED`이며 `MISMATCH`, `DUPLICATE`가 0일 때 종료(필요한 입력, 기준, 재검토 트리거는 [ADR-0095](../02-decisions/adr/ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md))
닫히기 전까지 불확실한 행은 `UNMATCHED`로 남고 거짓 `MATCHED` 경로 부재

내부 attempt/refund ID, ledger value 미노출
`DUPLICATE`는 report 내부 반복 ID, `MISMATCH`는 report 사실 또는 provider facts 충돌
10 MiB, 10,000 detail 행 제한; multi-file report와 자동 SFTP 수집은 미지원

`Transfer ID`만으로 은행 입금 수령 증명 불가
조회는 provider ID, amount/currency, confirmation state에 한정; FX snapshot,
settlement, ledger 조회와 payment/order/inventory/settlement mutation 금지

[D-085/D-086/D-087/D-170](../00-governance/decision-log.md), [ADR-0095](../02-decisions/adr/ADR-0095-balance-report-id-crosswalk-evidence-and-live-gate.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md),
[REF-123/124/125/126](../00-governance/reference-register.md), [PayPal Balance report](https://developer.paypal.com/reports/balance), [DRR](https://developer.paypal.com/platforms/reports/partner-merchant-reconciliation/disbursement-reconciliation-report/)

Q-007: ✓ V1 결정: 범용 staff/admin role matrix는 범위 밖; payout operator는 ADR-0092의
per-account 권한

`buyerRef`, `sellerId`는 인증 근거에서 제외
Account당 Buyer identity 1개, Seller profile 여러 개; 신규 onboarding만 owner link 생성, 기존
synthetic identity 자동 claim 금지

Signup, verification, reset은 account/email 존재 여부와 무관하게 같은 HTTP status/body(통합 검증);
login 전체 경로의 constant-time은 미보장
없는 email과 잘못된 password의 실패시간은 n=400씩 비교했고 효과가 3×동일-경로 잡음보다 작았지만 constant-time 비노출 미보장([EXP-101](../03-experiments/EXP-101-account-authentication-promise-matrix.md)

)
24시간 verification token, 30분 reset token, reset 시 refresh family, 미소비 MFA challenge
revoke, 발급 전 row-locked hash 재검증, 모든 account의 선택형 TOTP, 5분

challenge, 10개 단회 recovery code, 외부 32-byte Base64 key 기반 AES-GCM
**DECIDED-OUT:** 범용 staff/admin matrix를 미생성(두 번째 non-payout staff workflow가 없어 권한 집합이
부재); 대안은 전역 staff role matrix

**Revisit trigger:** 두 번째 non-payout staff route를 켜거나 Live gate 7을 열 때; acceptance는
route, resource별 최소 권한 표와 PostgreSQL 거부 테스트
Payout operator는 `payout_operator_account`와 per-account JWT, TOTP 등록 확인([ADR-0092](../02-decisions/adr/ADR-0092-payout-operator-person-identity-and-maker-checker.md), D-162); 계정 정지 operator API는 feature

flag off일 때 미등록, on일 때 별도 chain
**Live gate — SMTP delivery:** 외부 SMTP host, port, 인증 및 수신 mailbox가 제공되면
verification/reset 각각 실제 메일 수신과 token 소비로 완료

[D-082/D-168](../00-governance/decision-log.md), [ADR-0027](../02-decisions/adr/ADR-0027-account-jwt-authentication.md), [ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md),
[Issue #206](https://github.com/Neo1228/ATLAS/issues/206), [Issue #672](https://github.com/Neo1228/ATLAS/issues/672)

Q-008: ✓ 단일 노드 데모 목표 결정(가정); 목표값으로 직접 재측정은 부재

아래의 report-only load contract 참조
합성 traffic profile이며 결과를 SLO, 운영 traffic 목표로 해석 금지
**결정(가정):** 세션 10/s(약 60 HTTP RPS), 버스트 3배 60초, 읽기 p95/p99 100/300 ms, checkout

300/1,000 ms, 결제 제출 p95 1.5초, 오류 예산
0.5%, oversell 0, 한 Seller-SKU join 50/s
근거 측정은 EXP-033(원격 러너), 037, 038(개발 머신),

085, 090
위의 report-only 문구는 목표(가정)를 SLO 약속으로 읽지 말라는 뜻으로 유지
([ADR-0084](../02-decisions/adr/ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md), D-152)

Q-009: ✓ 로컬, CI 스택 확정

JDK 25 LTS, CI Temurin 25, Spring Boot 4.1.2, PostgreSQL
18.6, Gradle Wrapper 9.8.2
Testcontainers 2.0.5와 ArchUnit 1.5.1은 test scope

Boot 4에서는 `spring-boot-starter-flyway` 사용
선택 근거는 [결정 로그](../00-governance/decision-log.md) 참조

Q-010: ✓ V1 cut-line 결정(가정); 구현은 순서대로 적용

전체 이커머스 플랫폼
Buyer-wide Cart, Seller별 주문, BuyerCheckout(D-071), Seller
location(D-072), per-OrderItem return, partial shipment(D-073), Seller-owned category

tree, subtree browse(D-077/FR-012), multi-category product assignment(D-083/FR-012),
Product 전역 판매 상태, 채널별 주문 가능성(D-076/FR-013) 구현
Global taxonomy, ranking, write-off, 재검수 등은 V1 제외

**결정(가정):** 반품 기간 7일(출고별 `delivered_at` 기준, 경계 포함, 초과 요청은 409 `RETURN_WINDOW_EXPIRED`)과 검수 기한 5영업일(수령 기준,
월~금, 공휴일 미지원, 초과는 표시, gauge만)은 feature-config 값이며 구현
순서: 반품 기한 구현 완료 → Live 지급 gate

→ ranking
→ global taxonomy
([ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), [ADR-0089](../02-decisions/adr/ADR-0089-return-window-and-inspection-deadline.md), D-155, D-159)

Q-011: ✓ 해결

취소, 기한 만료된 Cart 주문의 자동 복원 비지원
Buyer는 terminal Cart Order에서 명시적 Reorder 실행; source lines는 현재 Catalog 기준 검증
기존 Cart merge에는 사용자 확인이 요구

(D-063/FR-006)

Q-012: ✓ 해결

Reorder idempotency record는 정리하지 않고 영구 보존
측정(PostgreSQL 18.6, 100만 행 이하 합성 데이터): 행당 약 310 B(36자 key)~1.58 KB(252자 key), 운영 SQL은
PK 조회와 insert 두 문장뿐

record를 지우면 같은 key 재시도가 Cart에 다시 합산되어 TTL 정리는 별도 만료 규칙이 요구
100만 행 초과 구간은 `설계상 제외`(실험 범위 100만 행 이하)이며 테이블 1 GiB 도달, Order 삭제 기능, key 유효 기간 계약 중 하나가 생기면 재검토
([D-141](../00-governance/decision-log.md), [ADR-0077](../02-decisions/adr/ADR-0077-keep-reorder-idempotency-records.md), [EXP-083](../03-experiments/EXP-083-reorder-idempotency-retention.md))

Q-013: ✓ V1 Sandbox 지급, 운영자 MFA 세션, money-moving 4-eyes 종결; 영구 잠금, 정기 회전은 DECIDED-OUT;
Live gate 11개는 ADR-0078에서 종결 유형별 정리, 외부 차단 4건(gate 1, 2,
4, 5)

V1은 flag-off 기본값의 Sandbox, USD payout, allowlist로 검증된 recipient profile만 지원하며 South
Korea KRW 자동 환전 미지원
payout 운영자 권한은 MFA enrollment와 MFA challenge를 거친 session family를 모두 요구(V6, PostgreSQL

통합 테스트: 등록 전 세션 20/20 → 0/20, MFA 재등록 이전 세션 20/20
→ 0/20)
`PAYOUT_REQUEUED`, `PROVIDER_REVIEW_PAID/NOT_PAID`, `MANUAL_NO_TRANSFER_CONFIRMED`는 DB trigger 4-eyes를 적용; 취소와 송금 전 실패는 돈이 나가는 조치가 아니므로 단독 허용

영구 계정 잠금과 정기 password rotation은 기존 15분 LOGIN limit(틀린 비밀번호 30회 중 한도 뒤 20회는 해시 계산 없이
거절, 올바른 비밀번호도 거절)을 유지로 DECIDED-OUT; 재검토: operator 계정 limit 도달 1건 또는 확인된 credential
incident

지급 OAuth scope 결함(실제 Sandbox가 payouts scope 요청 시 403)을 이번에 수정
보내는 국가(운영 법인 소재국) 적격성은 EXTERNAL-BLOCKED: 지원 국가 표 92행에 South Korea 행이 0이고 발송 불가를 명시한
문장도 없으며 PayPal 본사 페이지는 HTTP 403이므로 PayPal 서면 답변이 요구

Live payouts는 미개방
V1 지급은 Seller 요청만이고 자동 일정 부재; Live 초안(최소 USD 10, 주 1회 이하, 건당 앱 상한 USD 5,000)은 가정이며
ADR-0078 gate 6, 9의 재검토 조건 준수([ADR-0085](../02-decisions/adr/ADR-0085-v1-scope-channel-operator-and-payout-decisions.md), D-156)

Recipient encryption-key rotation은 overlap keyring 절차를 준수
나머지 Live gate의 인수 기준은 [ADR-0078](../02-decisions/adr/ADR-0078-payout-operator-controls-production-gate.md)에 명시
([ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [ADR-0092](../02-decisions/adr/ADR-0092-payout-operator-person-identity-and-maker-checker.md), [ADR-0094](../02-decisions/adr/ADR-0094-payout-mfa-session-and-resolution-controls.md),

[EXP-102](../03-experiments/EXP-102-payout-sandbox-e2e-and-q013-closure.md), [D-169](../00-governance/decision-log.md), [Issue #671](https://github.com/Neo1228/ATLAS/issues/671))

### Q-006 1차 내부 캡처 원장 (승인 범위)

2026-11-04 D-066에서 capture gross 원장을 승인. 2026-11-06 D-071에서 BuyerCheckout 결제 1회와 SellerOrder별 allocation으로 범위 확장

- Gross는 Cart checkout의 전체 Seller OrderItem snapshot 합계 또는 Campaign OrderItem snapshot 합계. KRW 금액만 사용
- Source facts는 `attemptId`; Cart checkout은 `checkoutId`와 각 Seller Order allocation도 기록. 같은 attempt, 동일 facts replay는 no-op, 다른 payload는 conflict
- Ledger row는 capture 시점의 internal clearing receivable과 Seller payable 기록
- 구분: provider/bank statement 대조 결과와 별개
- 같은 transaction 기록: journal entry, Seller allocation, `PAID` PurchaseOrder
- 같은 transaction 기록(계속): 재고 claim, 초기 fulfillment row
- PaymentAttempt `CAPTURED`: provider 응답 확인 후 commit. 후속 실패는 같은 attempt로 재조정
- 실행 범위: PayPal Sandbox capture/refund는 [D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md)
- 미정: provider/bank reconciliation, fee, reserve, 회계 정정 정책은 Q-006에서 결정

Q-006 관련 기록:

- 결정: [D-066/D-068/D-071/D-075/D-081/D-085/D-086/D-087](../00-governance/decision-log.md)
- 설계: [ADR-0011](../02-decisions/adr/ADR-0011-gross-capture-settlement-ledger.md) ,  [ADR-0013](../02-decisions/adr/ADR-0013-pre-shipment-refund-recording.md) ,  [ADR-0016](../02-decisions/adr/ADR-0016-buyer-wide-cart-multi-seller-checkout.md) ,  [ADR-0020](../02-decisions/adr/ADR-0020-seller-settlement-statement.md)
- 추적: [Issue #115](https://github.com/Neo1228/ATLAS/issues/115) ,  [Issue #163](https://github.com/Neo1228/ATLAS/issues/163)

### Q-008 부하 계약 — 보고 전용

- 기준 입력: D-033이 승인한 합성 workload 10,000 Buyer session/60분(약 2.8 session/s)
- 2×, 4× 비교 단계는 약 5.6, 11.1 session/s
  - 측정용 workload이며 수요 예측 근거에서 제외
  - 전체 Buyer 흐름과 mixed arrival distribution 사용
- Ingress, completed, dropped session/s와 반복 횟수 기록. 단계별 request RPS도 구분하며, DB QPS는 해당 query 범위를 직접 측정한 경우에만 기록
- 완료된 Buyer session만 업무 TPS에 포함. `PENDING`/`UNKNOWN`은 진행 중 또는 backlog로 계산
- 측정 항목
  - 지연: p95/p99 경계
  - 실패, 중단: 오류, 만료, 중단
  - 부하: 대기열, inventory hold, 자원 포화
  - 정합성: oversell invariant
  - 위 값은 합격 SLO, 처리 용량 목표에서 제외
- 미정: burst factor / duration / arrival curve / think time / 단계별 기간
- 미정: concurrency, test environment, data shape

## 근거 보강

- 주장: Q-008 부하 계약은 단일 노드 데모 목표 — 세션 10/s(약 60 HTTP RPS), 버스트 3배 60초, 읽기 p95/p99 100/300 ms, checkout 300/1,000 ms, 결제 제출 p95 1.5초, 오류 예산 0.5%, oversell 0, 한 Seller-SKU join 50/s
- 측정 환경: report-only, 근거 실험 EXP-033(원격 러너) / 037 / 038(개발 머신) / 085 / 090, concurrency / test environment / data shape는 미정, 목표값 직접 재측정 부재
- 가정/가설: 10,000 session/60분 = 2.78 session/s, 2× / 4× = 5.56 / 11.11 session/s, 세션 10/s → 60 RPS는 세션당 HTTP 6건 가정, SLO / RPS / p95/p99 목표는 운영 약속이 아닌 가정
- 공식/재계산: `10,000 ÷ 3,600 = 2.78`, `2.78 × 2 = 5.56`, `2.78 × 4 = 11.11`, `10 × 6 = 60 RPS`, 버스트 `10 × 3 = 30 session/s`(60초), 전부 입력 가정에서 유도된 값이며 측정 아님
- 신뢰도: 목표(가정), 합격 SLO / 처리 용량 목표에서 제외, oversell 0 / join 50/s는 목표값이며 실측 아님, 시나리오 `S1`(DAU 100,000, 463 RPS) / `S2`(5,000 RPS, 50 TPS)와 다른 축이므로 같은 표 비교 금지
- 링크: [capacity-claim-register.md](../02-decisions/capacity-claim-register.md), [capacity-model.md](../02-decisions/capacity-model.md) §2, [sizing-envelope.md](../02-decisions/sizing-envelope.md) §2–§3.1, [ADR-0084](../02-decisions/adr/ADR-0084-checkout-ttl-authorize-slo-and-load-contract.md)

<a id="business-rules-and-domain-invariants"></a>

## 업무 규칙과 도메인 불변조건

상태: `✓ 확정 기준`, `? 미정`. 합성 시나리오 계약과 실험 결과의 구분

BR-001 / INV-002: ✓ 로컬 기준

판매 시작 후 자격이 있는 요청만 대기열에 진입
Seller-SKU 순번은 유일하고 작은 번호가 먼저 우선순위
같은 `(sellerId, skuId)`를 쓰는 Campaign은 제한된 FIFO/K 공유

Queue key/K는 전역, idempotency와 ticket TTL은 Campaign별
같은 key, payload는 기존 ticket 반환; payload가 다르면 거절
만료 뒤 새 key로 재진입하면 전역 대기열 끝에 배치

`sellerId`는 인증 경계에서 제외

미정 범위: 운영 K/TTL, tombstone 정리, payload 필드,
bot/auth, lock timeout/deadlock 복구 (Q-003/Q-007)

BR-002 / INV-001: ✓ 로컬 기준

Seller-SKU 공유 재고 pool, reservation당 1개
확인된 전이 뒤 `available + reserved + claimed = initial capacity`, 각 값은 0 이상
Hold는 available→reserved, capture 성공은

reserved→claimed
비결제와 필요한 authorization void/expiry 확인 뒤에만 release

미정 범위: 다수량, channel-specific inventory, 조정,
재입고, claim 후 취소, 환불 (Q-002)
Location별 보존, routing, transfer 기준은 [BR-011/INV-008](requirements-index.md#business-rules-and-domain-invariants),

[D-072](../00-governance/decision-log.md), [ADR-0017](../02-decisions/adr/ADR-0017-seller-fulfillment-locations.md)
PostgreSQL guarded UPDATE/row lock은 로컬 기준이며 운영 성능 근거로 해석 금지

BR-003 / INV-003: ✓ PayPal Sandbox flow 구현

Inventory hold trước PayPal call
`CAPTURED` 확인 후에만 claim; `PENDING`/`UNKNOWN`/`VOID_PENDING`은 hold와 같은 attempt reconciliation 유지
결과 확정 전 새 payment attempt 금지

확인된 비결제, void 뒤에만 release

미정 범위: Provider deadline, retry/key retention, escalation/compensation 세부 정책은
Q-004/Q-005/Q-008 참조
Seller resource owner는 D-082 기준 검증

BR-004: ✓ 확정

Buyer당 Cart 1개, line identity `(sellerId, skuId)`.
Cart 가격은 표시용
Checkout에서 Seller-SKU와 가격 재검증, 상품, SKU, KRW

단가, quantity snapshot
`BuyerCheckout` 1건과 Seller별 PurchaseOrder 생성; 결제, 재고 처리는 D-071 경계 적용

미정 범위: 상품 수정, 비활성화 등은 Q-010

INV-004: ✓ 확정

Checkout은 Seller, SKU 순으로 모든 line을 예약
하나라도 부족하면 parent Checkout, Seller Orders, reservations, Cart 변경 전체 rollback
`available + reserved + claimed = initial capacity`.

Capture unknown/pending이면 모든 child reservation 유지
Unsubmitted RESERVED checkout만 만료 만료 대상

미정 범위: 분산 보상, 운영 TTL, 성능 목표 미정 (Q-004/Q-008/Q-010)

BR-005: ✓ 2차 구현 기준

Reorder 대상은 `CART` source와 terminal Order (`PAID`, `FAILED`, `EXPIRED`, `CANCELLED`)
Campaign, 결제 진행 중 Order 제외
원본 Order 불변

취소, 만료 뒤 자동 Cart 복원은 전용하지 않으며, 명시적 Reorder만 전용

미정 범위: reorder 후 장기 보존과 주문 내역 조회 UX (Q-010/Q-012)

INV-005: ✓ 2차 구현 기준

Reorder 전 모든 OrderItem의 현재 Seller-SKU/Product mapping과 available quantity를 batch 조회
하나라도 누락, 불충분하면 Cart, idempotency record 전체 rollback
성공 시 기존 Cart를 확인 후 merge; 같은 SKU quantity 합산, 기존 다른 SKU 유지

Key scope `(sellerId, buyerRef, idempotencyKey)`; 같은 source Order replay는 중복 적용 0건, 다른 source 재사용은 conflict
Reorder는 stock read point-in-time이며 hold/예약과 별도; 새 Checkout transaction이 최종 재고 보장

미정 범위: Reorder와 Checkout 사이 stock 상태 변동 가능; checkout에서 재검증

BR-006: ✓ 확정

결제된 SellerOrder당 `OrderFulfillment` summary 1건
Seller가 `IN_PROGRESS`로 이행을 시작하고 실제 출고마다 `Shipment`를 생성
여러 Shipment로 OrderItem 수량 분할 가능; line별 출고 누계는 주문 수량에서 배송 전 직접 환불 수량을 뺀 값 이하

Summary 전이는 `UNFULFILLED` → `IN_PROGRESS`
→ `PARTIALLY_SHIPPED`
→ `SHIPPED`

→ `DELIVERED`; 임의 status 변경 금지
`shipped_at`은 출고 가능 수량 전체 출고 시각, `delivered_at`은 전체 Shipment 배송 완료 시각

미정 범위: Carrier 연동, ETA, 배송비, 부분 배송 중 Return 제외;
[D-065/D-073](../00-governance/decision-log.md), [ADR-0018](../02-decisions/adr/ADR-0018-seller-order-shipments.md), [Issue #159](https://github.com/Neo1228/ATLAS/issues/159), [PR #160](https://github.com/Neo1228/ATLAS/pull/160)

BR-007: ✓ 확정

Cart checkout capture는 checkout당 gross journal 1건: `PSP_CLEARING` 차변, `SELLER_PAYABLE` 대변
Seller별 allocation 합계는 gross와 동일
`attemptId`로 idempotent, journal, entries,

allocations, child Orders, inventory는 atomic
Campaign capture는 기존 Order 기준 유지

미정 범위: PSP evidence, fee, payout 미정 (Q-006)

BR-008: ✓ PostgreSQL Testcontainers/full check 통과

배송 전 직접 환불은 `UNFULFILLED`/`IN_PROGRESS`에서만 허용하고 해당 수량만큼 출고 가능 수량 감소
첫 Shipment dispatch 뒤 직접 환불 금지
Return-linked 환불은 이미 출고된 수량이므로 shipment 합계에 포함

출고 가능 수량 전체 배송 뒤 Return 허용; Seller 수령, OrderItem별 검수 필수
`PASSED`만 local refund/restock, `FAILED`는 claimed 유지

미정 범위: [D-068/D-073](../00-governance/decision-log.md), [ADR-0013](../02-decisions/adr/ADR-0013-pre-shipment-refund-recording.md), [ADR-0016](../02-decisions/adr/ADR-0016-buyer-wide-cart-multi-seller-checkout.md),
[ADR-0018](../02-decisions/adr/ADR-0018-seller-order-shipments.md), [Issue #159](https://github.com/Neo1228/ATLAS/issues/159), [PR #160](https://github.com/Neo1228/ATLAS/pull/160)

BR-009: ✓ 확정

Seller 재고 조정 요청은 유효한 Seller-SKU, nonzero signed delta, reason, `Idempotency-Key`를 요구
같은 key, 같은 요청은 원래 결과를 반환하고 다른 요청의 재사용은 conflict

미정 범위: 재시도, 감사 가능; [FR-009](requirements-index.md), [D-069](../00-governance/decision-log.md)

INV-006: ✓ 확정

`initialCapacity = available + reserved + claimed`.
조정은 `reserved`, `claimed`를 건드리지 않으며 음수 delta의 절댓값은 available 이하
pool update와 append-only audit는 한 transaction

audit 행의 UPDATE, DELETE, TRUNCATE는 V11 트리거가 거절

미정 범위: 재고 보존; [FR-009](requirements-index.md), [ADR-0014](../02-decisions/adr/ADR-0014-seller-inventory-capacity-adjustment.md), [ADR-0105](../02-decisions/adr/ADR-0105-audit-table-append-only-guards.md)

BR-010: ✓ 구현

PayPal endpoint가 지원하는 경우 provider idempotency key 사용
지원하지 않거나 응답이 불명확한 operation은 내부 operation/resource ID로 저장하고 provider 상태 확인 후 재시도
확인 전 blind retry 금지

고정 FX 스냅샷의 USD 금액, 통화와 provider 결과 대조

미정 범위: [FR-017](requirements-index.md), [D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md)

INV-007: ✓ 구현

Provider network call은 DB transaction 밖에서 실행
Provider operation state와 Order, Inventory, Settlement effect를 분리하며, 확인된 결과만 반영
`PENDING`/`UNKNOWN`은 같은 attempt로 reconciliation; webhook event ID와 ledger posting은 idempotent

미정 범위: [FR-017](requirements-index.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0029](../02-decisions/adr/ADR-0029-order-payment-recovery-contract.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md)

BR-011: ✓ 승인 기준

Seller PurchaseOrder마다 모든 line의 수량을 충족하는 active Seller location 하나를 priority 오름차순, 동률
UUID 오름차순으로 선택
Seller 주문의 location 간 분할 금지

Campaign도 같은 선택 정책을 쓰며 후보가 없으면 Buyer-wide checkout 전체 rollback

미정 범위: 주소, 지리, carrier, channel 최적화 제외;
[FR-011](requirements-index.md), [D-072](../00-governance/decision-log.md), [ADR-0017](../02-decisions/adr/ADR-0017-seller-fulfillment-locations.md), [Issue #157](https://github.com/Neo1228/ATLAS/issues/157)

INV-008: ✓ PostgreSQL Testcontainers 검증

Location별 `initialCapacity = available + reserved + claimed`.
Reservation, PurchaseOrder location은 선택 시 저장; claim/release/return-restock에서 재선택 금지
Reorder location preflight는 모든 line의 적격 location 확인에 한정; checkout에서 재검증

Transfer는 같은 Seller/SKU의 available만 원자적으로 이동; source/destination capacity, available
동시 조정; audit와 pool update는 단일 transaction
Same-key/same-facts replay, changed-facts conflict

Concurrent same-key/same-facts replay는 한 이동, 동일 결과; same-key/changed-facts 경합은 한 이동, 한
conflict
두 경로 모두 capacity 보존

기존 location 부재 pool의 V16 DEFAULT 매핑

미정 범위: [FR-011](requirements-index.md), [D-072](../00-governance/decision-log.md), [ADR-0017](../02-decisions/adr/ADR-0017-seller-fulfillment-locations.md),
[Issue #157](https://github.com/Neo1228/ATLAS/issues/157), [PR #158](https://github.com/Neo1228/ATLAS/pull/158)

BR-012: 구현 반영, PostgreSQL 통합 검증 대기

Category는 Seller별 소유
`code`는 Seller 안에서 고유, immutable, 표시명만 수정
Product는 같은 Seller의 category 하나 이상에 연결

`UNCATEGORIZED`는 root이자 단독 지정 category
생성 시 category 목록 생략, 빈 목록은 `UNCATEGORIZED`; 수정 시 비어 있지 않은 목록 필수
수정 집합에 현재 primary가 포함되면 유지; 제거되면 UUID 오름차순 첫 Category를 primary로 승격

중복 ID, `UNCATEGORIZED` 혼합은 `INVALID_REQUEST`; 다른 Seller category는 `NOT_FOUND`.
Parent/child는 같은 Seller 소유; self-parent 금지, multi-node cycle은 Seller별 transaction
lock과 service validation으로 차단

Category filter는 지정 category subtree의 primary, additional assignment를 포함하고 상품 중복을 제거
응답 `categoryIds`는 UUID 오름차순

미정 범위: 삭제/archive, global taxonomy 제외; [FR-012](requirements-index.md), [D-077/D-083](../00-governance/decision-log.md),
[ADR-0022](../02-decisions/adr/ADR-0022-seller-category-hierarchy.md), [Issue #168](https://github.com/Neo1228/ATLAS/issues/168), [PR #169](https://github.com/Neo1228/ATLAS/pull/169)

INV-009: 코드, migration 반영; PostgreSQL 검증은 `운영 게이트`(Testcontainers 초기화 실패, 환경 복구 뒤 검증 통과가 수용 기준)

`Product(seller_id, primary_category_id)`는 같은 Seller의 `ProductCategory`를 참조하는 non-null composite FK
추가 category는 `product_category_assignment`의 `(seller_id, product_id, category_id)` composite PK와 Product, Category 양쪽 same-Seller FK로 관리
Catalog service는 각 Product의 category 하나 이상 유지, 중복, `UNCATEGORIZED` 혼합 차단

수정 시 기존 primary가 요청 집합에 남으면 보존; 제거 시 UUID 오름차순 첫 Category를 승격
Seller-scoped Product row `PESSIMISTIC_WRITE` lock으로 primary, assignment 전체 교체 직렬화
V18은 기본 Category 생성, 기존 Product backfill; V20은 same-Seller hierarchy FK, self-parent

CHECK 추가; V29는 기존 연결을 primary로 유지하고 추가 연결 table 생성
Multi-node cycle 검사는 transaction 내 service 책임
Category cursor v4; unfiltered v1/v2/v3 유지, pre-v4 category-filtered cursor 거부

미정 범위: [FR-012](requirements-index.md), [D-077/D-083](../00-governance/decision-log.md), [ADR-0022](../02-decisions/adr/ADR-0022-seller-category-hierarchy.md),
[Issue #168](https://github.com/Neo1228/ATLAS/issues/168), [PR #169](https://github.com/Neo1228/ATLAS/pull/169)

BR-013: ✓ 승인 기준

Product 전역 상태 `ACTIVE`/`INACTIVE`와 `ONLINE_STORE`/`CAMPAIGN`별 가용 여부를 분리
신규, 기존 Product 기본은 ACTIVE이고, 두 채널 사용 대상
INACTIVE는 전체 차단; 채널 비활성은 해당 채널만 차단

기존 idempotency key는 기존 결과를 재생하고, 신규 구매 진입만 현재 가용 여부로 제한

미정 범위: 상태 종류, 채널 확장, 관리 권한은 미정; [FR-013](requirements-index.md),
[D-076](../00-governance/decision-log.md), [ADR-0021](../02-decisions/adr/ADR-0021-product-orderability-lifecycle.md)

BR-014: ✓ full Gradle check 통과

SellerSku는 정가와 seller-funded sale window 하나를 소유
Sale price는 정가 미만, 양수이며 `[startsAt, endsAt)`에서만 effective
ONLINE_STORE/CAMPAIGN은 같은 SKU effective price 사용

미정 범위: SKU 하나당 window 하나; Seller coupon은 [BR-015](requirements-index.md)로 별도 정의하며 active sale price와 stacking 금지
Channel별 가격, platform subsidy는 제외; [FR-014](requirements-index.md), [INV-011](requirements-index.md),
[D-078](../00-governance/decision-log.md), [ADR-0023](../02-decisions/adr/ADR-0023-seller-sku-time-bounded-sale-price.md)

BR-015: ✓ full Gradle check 통과 (41 suites/212 tests)

Seller-owned reusable fixed-amount coupon, `[startsAt, endsAt)`, SellerOrder별 1개
Coupon은 seller-funded, active SKU sale price와 stacking 금지, discount는 subtotal 미만 필수
정수 비례 배분, remainder 내림차순, 동률 `skuId` 오름차순

각 unit refund는 양수 필수

미정 범위: V1 usage limit/redemption state는 [BR-016](requirements-index.md), [ADR-0025](../02-decisions/adr/ADR-0025-limited-coupon-redemption.md)에서 확장; percentage/platform/shipping
discount는 제외; [FR-015](requirements-index.md), [INV-012](requirements-index.md), [D-079](../00-governance/decision-log.md), [ADR-0024](../02-decisions/adr/ADR-0024-seller-coupon-allocation.md)

BR-016: ✓ full Gradle check 통과 (42 suites/218 tests)

`maxRedemptions`는 optional global cap; `null`은 unlimited
Seller-scoped GET은 capped coupon의 cap/reserved/redeemed/remaining을 표시하고 unlimited
coupon usage counts는 null

Checkout은 SellerOrder별 reserved redemption 1건을 기록
Confirmed capture만 redeemed로 전환
Definitive non-capture는 release, pending/unknown/void-pending는 hold

Refund로 cap 복원 금지
Per-customer cap은 buyer identity 미정으로 제외

미정 범위: [FR-016](requirements-index.md), [INV-013](requirements-index.md), [D-080](../00-governance/decision-log.md),
[ADR-0025](../02-decisions/adr/ADR-0025-limited-coupon-redemption.md), [Issue #189](https://github.com/Neo1228/ATLAS/issues/189)

BR-017: ✓ 구현

PayPal operation별 idempotency contract 적용
응답 불명확 시 provider resource 조회 후 재조정
Blind retry 금지

PaymentAttempt 고정 FX 스냅샷의 USD 금액, 통화와 provider 응답 대조
확인된 capture/refund만 ledger posting

미정 범위: [D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0029](../02-decisions/adr/ADR-0029-order-payment-recovery-contract.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md)

BR-018: ✓ 실제 handler mapping 96개(기본 설정; 지급 기능 플래그를 켜면 98개) 전수 분류: 69 ownership route,
10 principal-scoped route, 17 명시 공개 route, 미분류 0; 보호 79개 anonymous 요청은 401,
cross-account route는 403

Disabled account-operator route는 별도 검증

Authentication은 verified account principal로 식별
Client-supplied `buyerRef`, `sellerId`는 ownership 판단에서 제외
Protected operation은 principal-resource ownership 일치 필수이며, 명시되지 않은 route는 default deny

미정 범위: 범용 multi-Buyer persona 및 staff/admin role matrix는 V1 범위 밖(사유, 대안, revisit
trigger는 Q-007); payout operator는 ADR-0092

BR-019: ✓ Sandbox workflow 검증 완료: 실제 Sandbox 앱 전체 지급 15/15(`SUCCESS` 9은 journal 1건 차변 = 대변, `UNCLAIMED` 6은
journal 0건, 예약 유지), 승인 재생은 outbox를 미늘리(EXP-102)

payout 금액은 원장 잔액에서 산출
운영자 승인과 immutable outbox intent는 원자적으로 commit하며 provider call은 DB transaction 밖에서 실행
Payout UUID에서 만든 안정된 sender batch/item ID와 PayPal-Request-Id를 모든 retry에 재사용

UNKNOWN/UNCLAIMED/PROCESSING은 예약 잔액을 유지하며, provider item의 검증된 성공만 payout journal 1건을
생성
Refund commitment와 payout dispatch는 같은 seller advisory lock으로 직렬화하고 미전송 payout은 환불이

선점
Provider가 no-transfer를 증명하지 않는 SENT 이후 일반 실패, 수동 취소는 금지

미정 범위: [FR-019/Q-013](requirements-index.md), [INV-016/INV-017](requirements-index.md), [ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [Issue #456](https://github.com/Neo1228/ATLAS/issues/456)

BR-020: ✓ 구현

AI는 선택 기능이며 기본 비활성(`ATLAS_LLM_ENABLED=false`)
쇼핑 비서와 반품 권고는 돈 이동 미발생
결제는 구매자의 PayPal 승인, 환불은 Seller의 기존 검수 호출이 실행

미정 범위: [FR-021/FR-022](requirements-index.md), [ADR-0109](../02-decisions/adr/ADR-0109-shopping-assistant-and-ctype-independent-search.md), [ADR-0110](../02-decisions/adr/ADR-0110-seller-return-refund-recommendation.md)

INV-010: ✓ 승인 기준

신규 Cart checkout, Reorder, Campaign ticket은 Catalog 가용 여부 확인 후 쓰기
비가용 SKU가 하나라도 있으면 신규 Order, reservation, idempotency, Cart 변경 0건
Campaign 주문의 기존 ticket은 unavailable 상태에서 주문 시도 시 slot 해제와 `CHECKOUT_FAILED`를 같은 transaction으로 commit한 뒤

HTTP 409; 기존 RESERVED/PAID Order, Inventory, Payment, Settlement는 변경 대상에서 제외

미정 범위: 동시 비활성화 경합의 강한 serialization 비보장; [FR-013](requirements-index.md), [D-076](../00-governance/decision-log.md), [ADR-0021](../02-decisions/adr/ADR-0021-product-orderability-lifecycle.md)

INV-011: ✓ full Gradle check 통과

Checkout은 모든 line에 하나의 `pricingAt`을 적용
OrderItem은 그 시점의 effective SKU unit price를 불변 snapshot으로 보존하며 이후 promotion 변경과
capture, refund, settlement 금액은 독립

미정 범위: `[startsAt, endsAt)` 경계, full/partial refund 및 settlement 금액 검증; [FR-014](requirements-index.md), [BR-014](requirements-index.md),
[D-078](../00-governance/decision-log.md), [ADR-0023](../02-decisions/adr/ADR-0023-seller-sku-time-bounded-sale-price.md)

INV-013: ✓ full Gradle check 통과 (42 suites/218 tests)

Capped coupon의 `reserved_count + redeemed_count <= max_redemptions`.
Counter와 unique SellerOrder redemption ledger는 같은 DB transaction에서 갱신
Reserve/redeem/release는 idempotent

Unknown payment capacity held; multi-Seller checkout reservation atomic

미정 범위: PostgreSQL concurrency/failure tests 통과; [FR-016](requirements-index.md), [BR-016](requirements-index.md), [D-080](../00-governance/decision-log.md),
[ADR-0025](../02-decisions/adr/ADR-0025-limited-coupon-redemption.md), [EXP-023](../03-experiments/EXP-023-coupon-redemption-capacity.md)

INV-014: ✓ 구현

PaymentAttempt 고정 USD 금액, 통화와 provider 결과의 일치 확인 전 order, inventory,
coupon, ledger 완료 상태 전환 금지
같은 provider operation/webhook replay에 따른 외부 payment effect, 내부 posting 중복 금지

미정 범위: [D-081](../00-governance/decision-log.md), [ADR-0026](../02-decisions/adr/ADR-0026-paypal-sandbox-payments.md), [ADR-0029](../02-decisions/adr/ADR-0029-order-payment-recovery-contract.md), [ADR-0030](../02-decisions/adr/ADR-0030-paypal-currency-boundary.md)

INV-015: ✓ PostgreSQL/MockMvc 통합 검증 ([EXP-101](../03-experiments/EXP-101-account-authentication-promise-matrix.md))

Password는 encoded hash만 저장
verification 전 account는 login 불가
Signup, verification, reset의 HTTP status/body는 account/email existence를 미노출; 응답 시간

평준화는 미제공
Verification, password-reset token은 hash 저장, 단회 소비, 각각
24시간, 30분 만료

Password reset은 refresh family와 미소비 MFA challenge를 revoke
Login은 발급 전 row-locked current password hash 재검증
Access JWT는 `iss`, `aud`, signature/algorithm, `exp` 검증

Refresh token은 hash 저장, rotation; consumed token reuse 시 family revoke
TOTP secret은 external key 기반 AES-GCM ciphertext로 저장; TOTP time step은 account별 단회 소비
Recovery code는 hash 저장, 단회 소비

미정 범위: **External-blocked (proof in EXP-101):** live SMTP 설정이 없고 `127.0.0.1:25` 연결은 `ConnectionRefusedError`로 실패
필요한 외부 입력은 SMTP host, port, 인증과 수신 mailbox; V1 코드는 설정된 SMTP를 사용하고 검증/재설정 token은 단회 소비
**DECIDED-OUT:** 단일 signing key 교체의 production rotation은 V1 약속에서 제외; 대안은 key ring 기반

overlap 검증
**Revisit trigger:** production signing key를 처음 교체하기 전; acceptance는 새 key로 발급, 전환 기간
old/new verify, 전환 종료 뒤 old key 거절을 실제 배포와 동등한 구성에서 확인

INV-016: ✓ PostgreSQL/Testcontainers fault matrix 통과; Sandbox E2E 별도

각 자동 payout은 provider batch/item identity를 최대 하나만 보유
Seller lock 아래 신규 payout 예약액은 `max(0, SELLER_PAYABLE − pending payout − full pending refund commitments)` 이하
Dispatch 이후 확정되는 refund가 이미 in-flight payout보다 먼저 payable을 줄이면 기존 payout을 취소/실패로 꾸미지

않고 negative payable을 risk metric으로 노출
payout, amount, USD currency, fee facts가 일치하는 item `SUCCESS`와 (응답에 있으면)
USD→USD, 송금액과 동일한 양쪽 금액, 환율 1인 `currency_conversion` 근거만 `source_payout_id` journal 1건을 생성

Provider fee/FX expense를 포함한 차변, 대변 합은 일치 필수
UNKNOWN/UNCLAIMED/NEEDS_REVIEW에서 evidence 없이 예약 해제나 새 provider ID 생성 금지

미정 범위: [FR-019/BR-019/INV-017](requirements-index.md), [ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [Issue #456](https://github.com/Neo1228/ATLAS/issues/456)

INV-017: ✓ PostgreSQL cross-domain race, hold replay/posting regression 통과

Provider refund request 전에 refundId/sellerId/amount별 full-amount reservation을
Settlement에 기록
신규 payout 가능액은 `max(0, SELLER_PAYABLE − pending payout reservations − pending refund reservations)`이며 final refund journal은 SELLER_RESERVE를 먼저 소비

Refund와 payout dispatch는 같은 seller advisory lock으로 직렬화한다: 새 hold는 기존
REQUESTED/APPROVED payout을 한 번 preempt하며 동일 refundId/facts replay는 이후 net-available
payout을 미취소

`recordRefund`는 facts가 일치하는 기존 RESERVED/POSTED hold만 소비하고 hold 누락, 불일치는 conflict
Dispatch가 먼저면 refund 진행과 negative payable exposure 관측
Hold는 provider success/journal 소비 또는 definitive no-transfer 이후에만 정리

미정 범위: [FR-019/BR-019](requirements-index.md), [ADR-0057](../02-decisions/adr/ADR-0057-financial-operation-outbox-and-payout-reconciliation.md), [Issue #456](https://github.com/Neo1228/ATLAS/issues/456)

로컬 복구, 잠금 범위 한정; 운영 환경 주장 제외

```mermaid
sequenceDiagram
    actor Buyer as 구매자
    participant API as Campaign API
    participant Queue as 대기열 상태
    Buyer->>API: Campaign 접근
    API->>API: 판매 시작 여부 확인
    alt 판매 시작 전
        API->>API: 진입, 순번 발급 안 함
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
    Note over Queue: (sellerId, skuId) 기준 Campaign 간 순번은 유일. Counter와 ticket은 한 transaction으로 commit하며 commit된 순서는 재시작 후에도 유지. 경합, lock 복구는 미정.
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
  - 승인 대기 TTL은 `atlas.payment.approval-ttl`(기본 PT30M), 복구 재시도는 24시간 window(`atlas.payment.recovery.max-age`, [ADR-0106](../02-decisions/adr/ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md)/D-185)으로 종료
  - 결제 대조의 SLO 수치는 미정

## 검증 상태

- 요구사항 연결: FR/INV별 코드, migration, 테스트 근거를 해당 절에 표기
- INV-009 PostgreSQL 검증: `운영 게이트`, Testcontainers 초기화 실패가 차단 원인이며 환경 복구 뒤 검증 통과가 수용 기준
- Q-012 보존 비용: `측정`(PostgreSQL 18.6, 100만 행 이하 합성), 100만 행 초과는 `설계상 제외`
- SLO/RPS/p95 / p99 상한: `가정` 또는 미정 상태로 유지, 달성 증거 아님
- 본문 수치의 환경 / 표본: 각 Q/INV 절과 링크된 EXP 조건에 한정

## 용량·saga 기준

- 용량 프로필: [capacity-profiles.md](capacity-profiles.md)
- 산식과 서비스 분리 경계: [ADR-0160](../02-decisions/adr/ADR-0160-capacity-model-and-saga-boundaries.md)
- 검증: [EXP-162](../03-experiments/EXP-162-capacity-model-validation.md)

| 흐름 | offered | 측정 capacity | SLO | 근거 |
|---|---:|---:|---|---|
| catalog search cache off | 30/s | 9.9/s | p95 300ms 미달 | EXP-161 |
| catalog search cache on | 30/s | 30.0/s | p95 16.3ms | EXP-161 |
| 인기 상품 단일 row | 1,000/s | 772.7/s | p95 2.7s, drop 4,548 | EXP-131 |
| 2-replica global gate | 12 critical VU | limit 4 동시 | shed 3,203 | EXP-159 |
| Kafka pause20 | 100 event/s | lost 0, duplicate 5.4% | first-delivery 위반 0 | EXP-155 |

- offered와 capacity는 같은 dataset, 같은 SLO에서만 비교
- `limit=4`는 초당 4건이 아니라 동시 4건
- cache hit ratio와 miss p95는 항상 함께 기록
- 서비스 분리는 데이터 소유권, transaction, 실패 격리, 운영 비용 네 조건 중 둘 이상일 때만 후보로 올린
- 결제 서비스 분리는 ADR-0075의 in-process 결정을 유지; 조건 충족 전 분리 0건
