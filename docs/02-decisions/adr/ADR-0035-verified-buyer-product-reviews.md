# ADR-0035: 배송 완료 구매자 상품 리뷰

- 상태: 채택
- 날짜: 2026-11-16
- 관련 이슈: [#287](https://github.com/Neo1228/ATLAS/issues/287)
- 관련 결정: D-086, D-092, D-093

## 맥락

- ATLAS: 상품 catalog, 주문, 배송 흐름 존재, 구매 경험 반영 review/rating 기능 부재
- 공개 review의 구매 사실 검증 부재 시 상품 평점 신뢰 손상
- 결제 완료만으로 실제 상품 수령 미증명
- 기존 배송 상태: 구매 자격 기준 필수

## 결정

1. **서버가 자격을 확인**
   - 인증된 JWT account가 buyerRef를 소유해야 함
   - 요청은 productId/rating/body만 제공, buyer identity, order ownership, delivery status 지정 불가
2. **배송된 상품만 review 허용**
   - Order 모듈 public service 조회: `purchase_order.buyer_ref`, `order_item.product_id`, `order_shipment_item`, `order_shipment.status = DELIVERED`
   - 반환값: 실제 delivered OrderItem ID
   - 미배송, 다른 buyer, 다른 product는 review 생성 거부
3. **구매 근거 연결**
   - review row: productId와 verified `order_item_id` 보존
   - `(buyer_ref, product_id)` unique 제약으로 buyer/product당 하나
   - `order_item_id` unique/FK로 같은 구매 line 재사용 차단
4. **한 번 작성하는 검증 리뷰**
   - rating은 1–5 정수, body는 trim 후 1–2,000자
   - POST 후 수정, 삭제, seller reply는 미제공
   - 사진, 투표, moderation도 별도 결정까지 미제공
   - duplicate는 HTTP 409
5. **읽기 전용 public catalog API**
   - GET product reviews: 공개 상품 detail 경계, 평균 rating, review count
   - createdAt/reviewId 내림차순의 제한된 페이지 반환
   - buyerRef/orderId/orderItemId는 공개 응답에서 제외
6. **금전 상태 불변**
   - review create/read는 payment, refund, order state 변경 미적용
   - shipment, inventory, settlement journal도 변경 미적용
   - create는 기존 Order 모듈에서 delivered-purchase 사실만 조회

## 결과

- 구매 전 고객의 참고 대상: 실제 배송을 받은 구매자의 평점과 텍스트
- 한 구매자가 같은 상품을 여러 번 구매해도 review는 하나만 보존
- 별도 수정 API 부재로 rating/text 변경은 새 issue/decision 대상
- buyerRef는 공개 응답 비노출, review body는 작성자 입력 plain text
- UI의 HTML 렌더링 시 escape 필요, abuse moderation은 본 결정 범위 밖
- Order public contract에 delivered product purchase lookup 추가
- application adapter가 review write eligibility 조정
- JPA entity/repository는 모듈 밖 비노출

## 데이터 흐름

```mermaid
flowchart LR
    A[JWT account + buyerRef route] --> B[AccountOwnershipInterceptor]
    B --> C[Review API]
    C --> D[OrderService delivered-purchase lookup]
    D --> E{buyer + product + DELIVERED shipment item?}
    E -->|yes| F[Review row with orderItemId]
    E -->|no| G[409 verified delivery required]
    H[Public product review GET] --> I[Rating aggregate + bounded page]
    F -. no writes .-> J[Payment/refund/order/shipment/inventory/ledger state]
```

## 검증 기준

- Order integration test: 미배송 paid order의 eligible item 0건, 배송 후 일치 item 1건
- Order integration test: wrong buyer와 product evidence 0건
- PostgreSQL tests: review에 verified order item 필수
- PostgreSQL tests: missing, duplicate, invalid review data 거절
- PostgreSQL tests: aggregate와 page 결과 정확
- Ownership tests: 인증 account 소유가 아닌 buyerRef 거절
- Ownership tests: public product GET은 read-only
- Full application/order migration, module boundary, checkstyle, Markdown validation 통과

## 근거 보강

- **주장**: 인증 account 소유 buyerRef와 `DELIVERED` shipment item이 일치하는 OrderItem만 review 생성 허용, `(buyer_ref, product_id)`당 1건 / `order_item_id`당 1건, public GET은 read-only 평균 / 건수 / 제한 페이지
- **측정 환경/표본**: 측정 0건; review 생성률, 평균 집계 / 페이지 조회 지연, row 수, index 크기 기록 부재; 근거는 Order/PostgreSQL integration test의 eligible item 0건 / 1건 단언
- **가정/가설**: `DELIVERED` shipment가 실제 상품 수령의 충분 증거라는 전제; 수정 / 삭제 / seller reply / moderation 부재를 별도 결정까지 유지
- **공식/재계산**: 용량 공식 미해당; 자격 predicate는 buyer 일치 ∧ product 일치 ∧ shipment `DELIVERED`, 제약상 buyer / product 조합당 review 수 ≤ 1, `order_item_id` 재사용 0건
- **신뢰도/한계**: 기능 / 계약 근거; review 폭증 시 집계 / 페이지 비용, abuse moderation, HTML escape는 범위 외이며 성능 수치 측정 0건
- **정본 링크**: [capacity-claim-register](../capacity-claim-register.md) §5 용량 주장 미등록, [sizing-envelope](../sizing-envelope.md) §3.5 캐시 / 읽기 판단

## 검증 상태

- `측정`: Order/PostgreSQL integration test의 eligible item 0건/1건 단언
- `계산`: 자격 predicate = buyer 일치 ∧ product 일치 ∧ shipment `DELIVERED`, `(buyer_ref, product_id)`당 1건
- `설계상 제외`: review 폭증 시 집계 / 페이지 비용, abuse moderation, HTML escape(성능 수치 측정 0건)
- `가정`: `DELIVERED` shipment가 실제 상품 수령의 충분 증거
