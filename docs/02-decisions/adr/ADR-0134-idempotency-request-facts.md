# ADR-0134: idempotency request facts 정책

- 상태: Accepted
- 날짜: 2026-12-07
- 관련:
  - [#1057](https://github.com/Neo1228/ATLAS/issues/1057)
  - [ADR-0050](ADR-0050-idempotency-key-limit.md)
  - [ADR-0124](ADR-0124-hot-sku-admission-queue-and-waiting-ux.md)
  - [ADR-0132](ADR-0132-admission-buyer-turn-fairness.md)

## 배경

- endpoint별 replay 비교 항목의 차이: admission은 buyer, checkout은 cart와 coupon, payment와 refund는 amount, capture, currency
- 같은 key와 다른 request facts의 조용한 첫 결과 반환 가능성
- 공통 fingerprint 추상화의 과설계 위험

## 결정

**domain별 fact 검증을 우선하고, 공통 저장·검증 추상화는 도입하지 않는다.**

| endpoint | key 범위 | replay에서 비교하는 fact | 불일치 결과 |
|---|---|---|---|
| Campaign admission join | `(campaign_id, idempotency_key)` | `sku_id`, `buyer_ref` | `IDEMPOTENCY_PAYLOAD_MISMATCH` |
| 인기 상품 admission join | `(seller_id, sku_id, idempotency_key)` where `campaign_id is null` | `buyer_ref` (DB-backed existence) | `IDEMPOTENCY_PAYLOAD_MISMATCH` |
| buyer checkout | `(buyer_ref, idempotency_key)` | coupon selections, cart item snapshot, request fingerprint(coupon, queue ticket, spending cap) | `CONFLICT` |
| payment refund | owner + `idempotency_key` | amount, capture id, KRW, provider amount·currency | invalid request |
| payment recovery requeue | `(recovery_job_id, idempotency_key)` | actor, reason | `CONFLICT` |
| claim-rejected compensation | order + key prefix | amount, seller, refund item id·quantity | `CONFLICT` |
| expired refund resolution | refund operation id | outcome, evidence, actor | `CONFLICT` |
| reversal credit-back | PayPal transaction id | reversal id, actor | `CONFLICT` |
| order refund | `(order_id, idempotency_key)` | seller, items, quantity, amount | `CONFLICT` |
| shipment, return, profile, report disposition | 각 endpoint의 key | 기존 구현의 immutable fact | `CONFLICT` |

1. **Checkout request fingerprint**: `buyer_checkout.request_fingerprint`에 `couponCodes`, `queueTicketId`, `spendingCapWon`의 SHA-256 저장
   - replay 시 coupon·cart snapshot 비교 후 fingerprint 비교
   - 과거 fingerprint null 행은 기존 fact 비교만 적용
2. **admission 인기 상품 replay**: 인기 상품 표시 해제 뒤에도 같은 key와 buyer는 기존 ticket 반환
3. **오류 코드**: 새 공통 코드 없이 기존 `IDEMPOTENCY_PAYLOAD_MISMATCH`, `CONFLICT` 재사용
4. **감사**: fingerprint 원문은 저장하지 않고 hash만 저장, buyer_ref·key는 기존 column 범위 유지

## 결과

- 같은 checkout key에 다른 queue ticket·spending cap을 보내면 첫 결과 대신 `CONFLICT`
- admission hot replay의 인기 상품 표시 의존 제거
- 공통 추상화 없이 endpoint 소유 fact 검증 유지
- 기존 정상 replay와 과거 null fingerprint 행은 그대로 동작

## 남은 범위

- cross-channel key namespace와 canonical global fingerprint는 후속
- payment·operator replay의 actor 불일치는 이제 `CONFLICT`로 거절
