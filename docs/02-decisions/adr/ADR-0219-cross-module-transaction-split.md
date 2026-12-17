# ADR-0219: 교차 모듈 transaction 분리

- 상태: 채택
- 날짜: 2026-12-18
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [ADR-0213](ADR-0213-refund-preparation-transaction-split.md), [ADR-0215](ADR-0215-checkout-prepare-and-sku-pool-transaction-split.md)
- 관련 결정: [D-307](../../00-governance/decision-log.md)

## 측정 결과

| 모듈 | 변경 전 | 변경 후 |
|---|---|---|
| order | 14영역 | 4영역(응답 record 접근자 false positive) |
| application | 13영역 | 4영역(`PayoutDispatchApprovalCommitService`, settlement 단일 모듈 조립) |
| catalog | 1영역 | 0영역(`registerSku`가 outbox 행만 기록하고 commit 뒤 즉시 처리, flag 삭제) |

## 결정

1. 취소 경로의 capture 금지 fence(`prohibitNewOrderCapture`, `prohibitNewCheckoutCapture`)를 주문 transaction 밖 payment transaction으로 이동
   - 전파 방식을 `MANDATORY`에서 `REQUIRED`로 변경, fence는 단조 증가이고 멱등
   - 주문 상태는 transaction 안에서 잠금 아래 재확인
2. `startCheckout`을 단계 분리: 기존 주문 확인, slot 확보, 카탈로그 확인, admission 시작, 주문 insert, 재고 예약, 위치 기록
   - 단계 사이 crash는 같은 ticket 재시도 또는 만료 sweep이 회수
3. 환불 예약을 단계 분리: 주문 transaction은 요청과 `refund_payment_preparation` 행만 기록하고 payment 준비와 settlement 예약은 별도 단계
   - preparation worker 상시 기동, flag 삭제
   - provider adjustment와 reversal credit-back은 멱등 키 순차 호출, POSTED 기록은 마지막 단계
4. application의 `SellerOnboardingService`, `SellerPayoutProfileService`, webhook과 reconciliation의 transaction wrapper를 제거하거나 읽기를 transaction 앞으로 이동

## 한계

- `createSeller` 단계 사이 crash는 소유 계정 없는 seller 행을 남김, 회수 경로 0건
- `compensateOwned`의 `markOwnerApplied` 실패는 finalizer가 재호출하지 않음, payment 복구 job이 `APPLY` 상태로 유지
- 신용 반영 불가 시 provider adjustment는 `REVIEW`로 남고 예외, 해당 경우의 시험 0건
