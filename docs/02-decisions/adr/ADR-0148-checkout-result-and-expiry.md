# ADR-0148: Checkout result·expiry 분리

- 상태: 철회, ADR-0150
- 날짜: 2026-12-08
- 관련:
  - [#1128](https://github.com/Neo1228/ATLAS/issues/1128)
  - [ADR-0106](ADR-0106-payment-db-sync-replication.md)

## 맥락

`CheckoutPaymentServiceImpl` 841줄은 결제 승인, 취소 흐름, 결과 반영, 응답 조립, 만료 sweep을 함께 담고 있었다. 결과 반영과 만료 sweep은 각각 독립 변경 이유가 있다.

## 결정

- `CheckoutPaymentResultApplier` package-private class
  - payment result 반영, settlement/claim 상태 전이
  - checkout 응답 조립
  - remote cancellation 마무리
- `CheckoutExpirySweeper` package-private class
  - 만료 checkout candidate, one-replica lock, 시간 예산
  - 만료·원격 취소 callback
- `CheckoutPaymentServiceImpl`은 공개 API, owner/lease fence, provider orchestration, 취소 검증을 소유
- transaction, lease, owner lock, provider HTTP 경계 변경 0건

## 결과

- `CheckoutPaymentServiceImpl`: 841 -> 573줄
- `CheckoutPaymentResultApplier`: 328줄
- `CheckoutExpirySweeper`: 102줄
- 공개 API, 결제 상태 전이, remote claim, refund 계약 변경 0건
- 기존 order tests 92건 통과

## 대안

| 대안 | 판정 |
|---|---|
| nested class | 파일 841줄 유지, 변경 이유 분리 이득과 비용 비교 필요 |
| expiry를 scheduler로 이동 | transaction·repository 결합, module 경계 이득 0 |
| public interface | 구현 교체 요구 0, 계약만 증가 |

## 검증

- `./gradlew :Atlas-order:test`
- `./gradlew :Atlas-order:checkstyleMain :Atlas-order:checkstyleTest`
- `CheckoutCaptureFencePostgresIntegrationTest`, `CheckoutCancelWithoutAttemptIntegrationTest`
- 한계: 성능 측정 아님, 구조 분리
