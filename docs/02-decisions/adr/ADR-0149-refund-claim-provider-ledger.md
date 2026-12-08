# ADR-0149: Refund claim 보조 분리

- 상태: 채택
- 날짜: 2026-12-08
- 관련:
  - [#1128](https://github.com/Neo1228/ATLAS/issues/1128)
  - [ADR-0116](ADR-0116-settlement-ledger-order.md)

## 맥락

`OrderRefundServiceImpl` 814줄은 환불 예약·확정, claim 거절 보상, provider adjustment, 확정 원장 반영을 함께 가졌다. 각 영역은 독립 변경 이유를 가진다.

## 결정

- `ClaimRejectedRefundService` package-private
  - claim 거절 보상 예약, 재시도, 상태 조회
- `ProviderAdjustmentService` package-private
  - provider adjustment 반영, reversal credit-back, dispute hold
- `RefundLedgerApplier` package-private
  - 확정 환불의 재고, 원장, refund summary 반영
- `OrderRefundServiceImpl`은 공개 API, 환불 예약·확정, 반품 검수, idempotency를 소유
- transaction, idempotency key, ledger 순서 변경 0건

## 결과

- `OrderRefundServiceImpl`: 814 -> 579줄
- `ClaimRejectedRefundService`: 188줄
- `ProviderAdjustmentService`: 94줄
- `RefundLedgerApplier`: 126줄
- 공개 API, 환불 상태, settlement 순서, claim 보상 계약 변경 0건
- 기존 `atlas-order` tests 92건 통과

## 대안

| 대안 | 판정 |
|---|---|
| nested class | 파일 814줄 유지, 변경 이유 분리 이득과 비용 비교 필요 |
| refund 전체를 별도 module로 | transaction, payment, settlement 결합, module 경계 이득 0 |
| public interface | 구현 교체 요구 0, 계약만 증가 |

## 검증

- `./gradlew :atlas-order:test`
- `./gradlew :atlas-order:checkstyleMain :atlas-order:checkstyleTest`
- claim compensation, provider adjustment, refund ledger tests
- 한계: 성능 측정 아님, 구조 분리
