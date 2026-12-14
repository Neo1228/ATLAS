# ADR-0008: Catalog·Cart·Order 경계

- 상태: ✓ 확정, 일부 대체됨(Cart와 주문 cardinality는 ADR-0016)
- 날짜: 2026-11-04
- 담당자: Project Owner
- 관련 결정: [D-058~D-063, D-071](../../00-governance/decision-log.md)

## 배경

- ATLAS 목표: 전체 이커머스 플랫폼
- 기존 Buyer 경로: Campaign, queue을 거치는 한정판매 한정
- 일반 상품, 장바구니, 주문 흐름 부재
- 기존 `campaign-module`은 Seller와 Seller-SKU까지 소유
- 당시 독립 상품 구매 흐름 부재 ([ADR-0003/D-054](ADR-0003-gradle-module-boundaries.md))
- 일반 Catalog, Cart 흐름 승인으로 해당 경계 재분할 조건 발생
- 기존 `Order`는 Campaign/Ticket 필수 저장, Inventory reservation은 주문당 SKU 1종, 수량 1
- 일반 구매의 route 추가만으로 기존 모델 재사용 불가

## 근거와 대안

| 선택 | 장점 | 비용, 위험 |
|---|---|---|
| Product/Cart를 Campaign/Order에 추가 | 초기 모듈 추가 0개 | Catalog가 판매 방식에 종속, Cart와 Order lifecycle 혼합 |
| Product, Cart를 별도 Gradle 모듈로 분리 — 선택 | Seller 상품·mutable Cart 소유권 명확, Campaign은 판매 채널 하나로 유지 | 공개 계약, 의존성, Flyway schema 갱신 필요 |
| 독립 서비스, DB로 분리 | 독립 배포, 확장 가능 | 별도 요구나 측정 근거 부재, network failure와 분산 transaction 도입 |

## 결정

- 단일 Spring modular monolith와 PostgreSQL database 유지
- 새 도메인은 실제 업무 lifecycle에 맞춰 모듈 구분

| 모듈 | 소유 책임 | 의존 방향 |
|---|---|---|
| `atlas-catalog` | Seller, Product, seller-owned Seller-SKU, 현재 가격 | `atlas-inventory`의 재고 pool 생성 계약 |
| `cart-module` | Buyer당 하나의 Cart와 `(sellerId, skuId)` line을 가진 CartItem | `atlas-catalog`의 SKU 유효성, 표시 계약 |
| `campaign-module` | Campaign 생성, 상태, 판매 자격 | `atlas-catalog`의 Seller-SKU 계약 |
| `atlas-admission` | FIFO ticket, 전역 sequence, SKU별 `maxActiveCheckouts` policy | Campaign, Catalog 계약 |
| `atlas-inventory` | Seller-SKU stock pool, 주문별 여러 SKU reservation | 독립 계약 |
| `atlas-order` | BuyerCheckout, PurchaseOrder/OrderItem, 결제 조정, fulfillment | Admission, Catalog, Cart, Inventory, Payment contracts |
| `atlas-payment` | PaymentAttempt, provider operation, resource state, adapter | 독립 계약 |

- `SellerSku`는 하나 이상의 SKU variant를 가진 Seller Product 소속
- 현재 단순 필드만 지원, 옵션 조합, promotion, 가격 이력 미추가
- D-078/ADR-0023는 이 범위 부분 확장, SellerSku별 seller-funded 기간 한정 sale price 1개 추가
- Coupon, stacking, 전체 가격 이력은 계속 제외
- `maxActiveCheckouts`는 상품 속성이 아닌 Admission policy
- Catalog schema에서 제거, Admission 소유 `(sellerId, skuId)` 정책 관리
- 모든 Campaign은 같은 SKU policy 공유
- 당시 Cart는 `(buyerRef, sellerId)` 기준, Seller 간 미합치
- 현재 Buyer-wide Cart와 주문 cardinality는 [D-071/ADR-0016](ADR-0016-buyer-wide-cart-multi-seller-checkout.md)에서 대체
- Cart 가격은 안내용
- Checkout에서 Catalog 현재 가격 재확인, OrderItem에 상품명과 SKU, unit price(KRW), quantity snapshot 저장
- Checkout은 Cart row lock, 모든 SKU 재고의 일관된 순서 확인·예약
- 하나라도 부족 시 Order, reservation, Cart 변경 전체 rollback
- 당시 idempotency replay는 단일 Seller Order 반환
- 현재 replay 대상은 BuyerCheckout과 SellerOrder 집합 ([D-071/ADR-0016](ADR-0016-buyer-wide-cart-multi-seller-checkout.md))
- Confirmed inventory hold부터 첫 AUTHORIZE 제출까지 10분, 연장 미허용 (Q-004)
- 현재 provider는 PayPal Sandbox (D-081/ADR-0026)
- Provider call은 DB transaction 밖 실행
- V7 migration은 V6 fresh-start schema에 신규 구조 추가
- 예상치 못한 기존 row 자동 reset·mapping 미수행
- Reorder는 terminal `CART` Order만 허용, Campaign과 진행 중 Order 제외
- 원본 Order 미변경
- 취소, 만료 후 Cart 자동 복원 배제
- Buyer의 `POST /api/orders/{orderId}/reorder` 명시 호출
- Reorder에서 현재 Seller-SKU/Product와 available quantity batch 확인
- 일부라도 판매 불가 시 Cart 변경 전체 rollback
- 위 확인은 point-in-time, 재고 hold 미해당; 새 Checkout이 atomic reservation 담당
- 기존 Cart 비어 있지 않으면 merge confirmation 필수
- 같은 SKU quantity 합산, 다른 SKU 유지
- Current Catalog 가격, 상품명 사용
- `(sellerId, buyerRef, idempotencyKey)` 재시도는 같은 source Order에 1회만 적용
- 다른 source Order 재사용 시 conflict
- V8은 Order 소유 Reorder idempotency 기록만 추가
- Cleanup/retention 정책은 [Q-012](../../01-requirements/requirements-index.md#assumptions-and-open-questions)에서 결정 전

## 결과와 한계

- Product, Cart, Order, Inventory multi-line 계약과 migration은 하나의 Buyer journey로 구현·검증
- Campaign/FIFO/K 정책은 D-049/ADR-0005, PayPal Sandbox operation은 D-081/ADR-0026 기준
- Seller-SKU 등록은 Catalog, queue K policy는 Admission 소유 (D-061)
- `buyerRef`는 Buyer resource ID, 인증 증거 미해당
- Protected operation은 Account principal ownership 확인 (D-082/ADR-0027)
- Fulfillment, partial shipment, return 계약은 D-065/D-068/D-071/D-073에서 확장
- 같은 계약은 ADR-0010/0013/0016/0018/0020에서 확장
- refund, settlement 계약도 같은 결정과 ADR에서 확장
- Redis, broker, distributed lock, microservice 추가 0건
- PostgreSQL baseline에서 재현 가능한 병목 확인 후에만 고도화 검토
- terminal Cart Order 명시 재주문 사용자 흐름 추가
- Existing Cart merge, current price, available stock 확인은 같은 PostgreSQL transaction에서 검증
- idempotent retry, all-or-nothing 실패도 같은 transaction에서 검증

## 판단 근거

- PostgreSQL 18, [Explicit Locking](https://www.postgresql.org/docs/18/explicit-locking.html): row lock 수명과 deadlock 위험 ([REF-056](../../00-governance/reference-register.md))
- SQL semantics 설명, Cart/Order 구현 대체 미해당
- Shopify Engineering, [Inventory reservations with MySQL](https://shopify.engineering/scaling-inventory-reservations): transaction 중심 reservation 사례 ([REF-070](../../00-governance/reference-register.md))
- MySQL, Shopify 부하, ATLAS 용량이나 PostgreSQL 실행 계획 근거 미해당
- Meituan, [Order database sharding](https://tech.meituan.com/2016/11/18/dianping-order-db-sharding.html): 측정된 DB 한계 이후의 분할 절충 ([REF-108](../../00-governance/reference-register.md))
- Architecture type은 원문에 명시되지 않아 비-MSA 근거로 분류 배제
- MySQL 사례와 운영 수치 복제 미실시
- Ordering.co의 Reorder 자료는 원본 주문 재현 미보장, Cart 충돌에 사용자 선택 요구
- Optimizely는 saved-order restore를 별도 동작으로 제공
- Shopify cancellation의 inventory restock 옵션은 Cart 복원과 별도
- 사례별 상이, Reorder 정책은 [D-063](../../00-governance/decision-log.md) 프로젝트 결정 ([REF-109~REF-111](../../00-governance/reference-register.md))

## 재검토 조건

- 실제 buyer/product variant 요구가 합성 범위 초과 시 product attributes, multi-currency 검토
- 병목 후보: DB lock, connection occupancy, reservation lag (k6/Toxiproxy scenario)
- 위 병목이 반복 재현될 때만 인프라, 추가 기술 대안 비교
- Reorder idempotency record 보존/정리 기준은 source Order 보존 기간과 저장량 관찰 후 검토 ([Q-012](../../01-requirements/requirements-index.md#assumptions-and-open-questions))
- 독립 release/team/data ownership 근거 전에는 모듈의 별도 서비스 분리 미실시
