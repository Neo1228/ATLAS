# ADR-0023: Seller SKU 기간 한정 판매가

- 상태: 구현
- 결정: D-078
- 요구사항: FR-014
- 추적: [Issue #183](https://github.com/Neo1228/ATLAS/issues/183), [PR #184](https://github.com/Neo1228/ATLAS/pull/184)
- 검증: JDK 25, Testcontainers full Gradle check 통과
- 결과: 42 suites, 207 tests, 0 failures/errors/skips
- 기존 범위: [ADR-0008](ADR-0008-catalog-cart-order-boundaries.md)는 당시 promotion, 가격 이력 미지원 기록
- 본 ADR: SKU 가격에 제한된 판매가 규칙 추가
- 전체 가격 이력과 할인 엔진은 미도입

## 배경

`SellerSku`가 정가 소유, Cart는 안내 가격 표시, Checkout에서 Catalog의 현재 가격 재확인. `OrderItem`에는 구매 시점 단가 snapshot 저장. Seller 운영 할인과 기간 한정 판매가는 미지원

- 일반 할인 엔진 범위
  - 상품, 주문, 배송 discount 조합
  - 다중 할인 우선순위, 주문 단위 할인 allocation
  - partial refund 금액 배분
- 현재 필요 범위 초과, 금전 정책 결정 전

## 결정

- `SellerSku`마다 sale-price window 1건 저장
- 정가 유지, sale price와 `[startsAt, endsAt)` 구간 추가
- 유효 조건
  - `0 < salePriceWon < regularPriceWon`
  - `startsAt < endsAt`
  - 시작 시각 포함, 종료 시각 제외
- 한 SKU에 동시 window 1건만 허용
- Seller의 새 설정: 기존 window 교체 또는 취소
- Seller-funded 단가 할인
- effective price: `startsAt <= pricingAt < endsAt`이면 sale price, 그 외 정가
- V1은 `ONLINE_STORE`와 `CAMPAIGN`에 같은 SellerSku effective price 적용
- Channel별 가격 차등 미적용
- 범위 제외
  - Coupon code, 주문 단위 discount
  - stacking, platform-funded discount
  - 배송비, 세금 계산, 전체 price history
- 후속 결정: SellerOrder coupon은 [ADR-0024](ADR-0024-seller-coupon-allocation.md)에서 별도 범위 추가
- SKU sale-price 규칙과 coupon no-stacking 유지
- Cart 조회: 현재 effective price 안내
- Checkout: 모든 line에 하나의 `pricingAt` 적용, Catalog 가격 재확인
- `OrderItem`에 실제 단가 snapshot 저장
- Settlement capture와 refund: 기존 OrderItem snapshot 기준
- Promotion 변경, 만료는 기존 주문 가격에 무영향

## 흐름

```mermaid
sequenceDiagram
    participant S as Seller
    participant C as Catalog
    participant B as Buyer/Cart
    participant O as Order
    participant L as Settlement
    S->>C: SKU sale price + time window 설정
    B->>C: 상품/Cart 가격 조회
    C-->>B: 정가와 현재 effective price
    B->>O: Checkout
    O->>C: Checkout 시각 기준 effective price 확인
    O->>O: OrderItem 단가 snapshot
    O->>L: Capture posting (snapshot 금액)
    O-->>B: 주문 결과
```

## 근거와 대안

- Coupon/stacking engine
  - 상품, 주문, 배송 간 결합과 부분 환불 allocation 제공 가능성
  - 할인 우선순위, 동일 주문 분배, 쿠폰 재사용/반환 정책 추가 필요성
  - 후속 범위
- Channel별 promotion
  - 판매 채널별 가격 제어 수단
  - buyer 가격과 seller 관리 복잡도 증가로 보류
- 즉시 sale price 단독 범위
  - 기간 경계 단순, 예약 promotion 제외
  - window 1건 제한으로 제한된 시간 정책 선택

## 결과와 한계

- Catalog: 정가와 sale window의 단일 소유자
- Order, Settlement: effective price 계산 미복제, snapshot만 사용
- Base price 변경으로 기존 sale price가 정가 이상이면 해당 변경 거부
- Seller의 sale window 선취소, 수정 필수
- 검증 범위
  - 시간 경계, 다중 line 일관 가격
  - cart 조회와 checkout 재가격
  - 기존 주문 refund/settlement 보존
- 검증 수단: PostgreSQL 통합 테스트
- 별도 결정 대상
  - Buyer별 coupon eligibility
  - platform-funded discount, external promotion 연동
  - channel별 가격 정책과 price history
- Coupon allocation 기준: [ADR-0024](ADR-0024-seller-coupon-allocation.md)
- Catalog: PostgreSQL에 price window 저장
- Checkout: 적용 가격을 OrderItem snapshot으로 보존

## 참고 자료

- [Taobao Open Platform — 주문 금액 구성](https://developer.alibaba.com/docs/doc.htm?articleId=108471&docType=1&treeId=796): 상품별 할인과 주문 단위 할인 구분
  - V1을 SKU 단위 할인으로 제한하는 비교 기준
- [Shopify — Discount combinations](https://help.shopify.com/en/manual/discounts/discount-combinations): 상품, 주문, 배송 할인 조합 및 제한
  - Stacking 제외 근거
- [「退一件，到底该退多少钱？」](https://www.woshipm.com/operate/6414206.html): user-contributed product analysis
  - Order-level discount allocation과 coupon lifecycle의 partial refund 영향 보조 사례
  - 기술 규칙의 단독 근거로 미사용
