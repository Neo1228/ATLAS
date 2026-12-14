# ADR-0010: 주문 이행·배송 상태 관리

- 상태: ✓ 확정
- 날짜: 2026-11-04
- 담당자: Project Owner
- 관련 결정: [D-065/D-071](../../00-governance/decision-log.md)
- 관련 Issue: [Issue #117](https://github.com/Neo1228/ATLAS/issues/117)

## 배경

- ATLAS는 Seller-SKU 구매 흐름을 결제 성공까지 구현
- 다음 단계: 결제 완료 주문의 Seller 처리와 Buyer 수령 상태 추적
- 현재 `OrderState.PAID`는 terminal 상태, Reorder 적격성에도 사용
- 주문·결제 lifecycle에 배송 상태 결합 시 결제 완료 의미와 배송 진행 의미 혼재

## 근거와 대안

| 선택 | 장점 | 비용, 위험 |
|---|---|---|
| 배송 상태를 `OrderState`에 추가 | 새 테이블, 엔티티 불요 | `PAID` terminal 의미 변경, Reorder, 취소, 결제 처리 충돌 가능 |
| Order별 fulfillment record를 별도로 관리 — 선택 | 주문, 결제 상태와 이행 상태 독립 유지. 주문당 1건 제약을 DB에서 보장 | 테이블, 조회 API 추가. 동일 트랜잭션 생성 필요 |
| 여러 shipment, 부분 수량, 운송사 연동을 한 번에 도입 | 위치별, 부분 이행과 실제 운송 상태 표현 | 현재 확정 범위 초과, 배송 위치, 분할, 외부 연동 정책 결정 전 |

## 결정

- `atlas-order` 안에서 주문, 결제와 분리된 fulfillment lifecycle 관리
- 새 Gradle 모듈이나 별도 서비스 미추가
- 모든 `PAID` Order에 fulfillment record 1건
- `CART`와 `CAMPAIGN` 주문 모두 대상
- V9 migration은 기존 `PAID` Order를 `UNFULFILLED`로 backfill
- Order, inventory 데이터 미변경
- 결제 성공 시 inventory claim, `OrderState.PAID`, 초기 fulfillment row를 같은 PostgreSQL transaction에 저장
- `OrderState.PAID`와 기존 terminal/Reorder 규칙 유지
- 배송 단위는 Order당 1건, 부분 배송·복수 shipment 제외
- 상태 순서: `UNFULFILLED`, `IN_PROGRESS`, `SHIPPED`, `DELIVERED`
- 다음 상태로만 전이
  - 이미 현재 상태인 재요청은 timestamp 유지
  - 상태 건너뛰기, 역행은 conflict
- Seller 상태 변경은 Order의 `sellerId` 일치 여부 확인
- `sellerId` 검사는 인증, 인가 미해당
- Buyer 조회: `GET /api/orders/{orderId}/fulfillment`
- Seller 작업: `PUT /api/sellers/{sellerId}/orders/{orderId}/fulfillment`와 `status` 요청값 사용
- `DELIVERED`는 외부 운송사 확인이 아닌 local simulation의 수동 기록

```mermaid
sequenceDiagram
    actor Buyer
    actor Seller as 합성 Seller
    participant API
    participant Order as Order·Payment
    participant Inventory
    participant Fulfillment
    Buyer->>API: Checkout 및 Payment
    API->>Order: Payment capture 결과 적용
    Order->>Inventory: reservation claim
    Order->>Order: OrderState = PAID
    Order->>Fulfillment: UNFULFILLED row 생성
    Note over Order,Fulfillment: 한 PostgreSQL transaction
    Seller->>API: IN_PROGRESS → SHIPPED → DELIVERED
    API->>Fulfillment: 현재 상태 잠금·순차 전이
    Buyer->>API: GET fulfillment
    API-->>Buyer: 상태·전이 시각 반환
```

## 현재 적용 범위와 연관 결정

> [!NOTE]
> 이 ADR은 Fulfillment 상태와 Order/Payment 상태 분리의 초기 기준. Shipment, location, return, identity는 후속 결정으로 확장

| 흐름 | 현재 기준 |
|---|---|
| Shipment, 부분 출고 | SellerOrder별 여러 Shipment와 OrderItem 수량 분할: [D-073](../../00-governance/decision-log.md), [ADR-0018](ADR-0018-seller-order-shipments.md) |
| Inventory location | SellerOrder마다 모든 line을 처리할 active location 하나 선택: [D-072](../../00-governance/decision-log.md), [ADR-0017](ADR-0017-seller-fulfillment-locations.md) |
| Return, refund | Delivered 이후 Seller receipt와 OrderItem inspection 기준: [D-071](../../00-governance/decision-log.md), [ADR-0013](ADR-0013-pre-shipment-refund-recording.md), [ADR-0026](ADR-0026-paypal-sandbox-payments.md) |
| Identity, ownership | Buyer/Seller resource 권한은 authenticated account로 검증: [D-082](../../00-governance/decision-log.md), [ADR-0027](ADR-0027-account-jwt-authentication.md) |

## 검증

- fulfillment 상태의 주문, 결제 상태 변경 0건
- `order_fulfillment.order_id` PK/FK로 주문당 fulfillment 1건 강제
- 현재 상태와 단계별 시각만 저장
- Event sourcing이나 별도 transition history 미추가
- Testcontainers PostgreSQL에서 PAID transaction 초기화, 기존 PAID order backfill, 순차 전이 검증
- 중복, 역행 전이, Seller 소유 일치, Buyer 조회 검증
- 사용자, 업무 경계 자동화는 synthetic API 시나리오
- 실제 carrier, 인증 구현 해석 미해당

## 판단 근거

- 美团技术团队, [美团外卖订单中心的演进](https://tech.meituan.com/2016/09/09/mt-waimai-order-evolution.html): 결제-판매자 처리-배송-수령-사후 처리로 이어지는 주문 여정 설명
  - 결제 뒤 이행을 별도 상태로 관리하는 업무 순서만 참고
  - 2016년 대규모 음식 배달 사례이므로 아키텍처, SLO, 용량 수치는 ATLAS에 적용 배제
- Shopify Help Center, [Fulfilling your own orders individually](https://help.shopify.com/en/manual/fulfillment/fulfilling-orders/single-fulfillment): manual `In progress`/`Fulfilled` states, carrier tracking constraints for `Delivered`
- Multiple fulfillment examples
- ATLAS accepts idempotent retries of the same state
- Manual local delivery and one shipment per order apply
- Shopify shipment/carrier policies are not adopted

## 재검토 조건

- 한 Order에 여러 위치, 분할 수량 필요 구매 시나리오 승인 시 partial fulfillment 검토
- 실제 carrier 연동이나 인증은 별도 요구, 위협 모델, 업무 정책 승인 이후 검토
- Return and inspection after `DELIVERED` are defined by [D-071/ADR-0016](../../00-governance/decision-log.md) and [ADR-0016](ADR-0016-buyer-wide-cart-multi-seller-checkout.md)
- Partial outbound shipments and carrier integration remain deferred
