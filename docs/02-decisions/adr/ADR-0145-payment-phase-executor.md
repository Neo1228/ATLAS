# ADR-0145: Payment phase executor 분리

- 상태: 철회, ADR-0150
- 날짜: 2026-12-08
- 관련:
  - [#1128](https://github.com/Neo1228/ATLAS/issues/1128)
  - [ADR-0106](ADR-0106-payment-db-sync-replication.md)

## 맥락

`PaymentServiceImpl` 919줄은 세 변경 이유를 함께 담고 있었다.

| 변경 이유 | 예 |
|---|---|
| 공개 결제 API와 owner lock | prepare, submit, reconcile, void, find |
| phase 상태 전이와 provider 호출 | reservePhase, finalizePhase, performPhase |
| 환불·webhook 위임 | PaymentRefundWorkflow, PaymentWebhookProcessor |

공개 API는 유지하면서 provider 호출과 phase 전이만 분리하는 것으로 충분했다. refund·webhook은 이미 별도 협력자에 위임돼 있어 줄일 코드가 없었다.

## 결정

- `PaymentPhaseExecutor`를 `service.impl` package-private class로 추가
- executor 책임
  - phase 예약, DB claim, provider 요청 생성
  - provider 호출, 결과 확정, FX snapshot
  - authorization, capture, void 결과 전이
- `PaymentServiceImpl` 책임
  - 공개 `PaymentService` method
  - owner lock
  - attempt 준비와 응답 변환
  - refund, webhook: 기존 협력자
- transaction·lock 경계: 변경 0건
  - owner lock: `PaymentServiceImpl`
  - DB transaction: executor 내부 `TransactionTemplate`
  - provider HTTP: transaction 밖
- 새 helper 소속: owner module `service.impl`, interface 0건

## 결과

- `PaymentServiceImpl`: 919 -> 555줄
- `PaymentPhaseExecutor`: 427줄
- 공개 API, 상태 전이, 복구 cursor, claim TTL 변경 0건
- 테스트 factory와 기존 결제 test는 동일 계약으로 통과

## 대안

| 대안 | 판정 |
|---|---|
| nested class | 파일 919줄 유지, 변경 이유 분리 이득과 비용 비교 필요 |
| refund/webhook 추가 분리 | 기존 협력자와 중복, 줄 감소 0 |
| `PaymentService` interface 변경 | 계약 변경 이유 0, 호출자 영향 |
| phase를 별도 module로 | transaction·lock 결합, module 경계 이득 0 |

## 검증

- `./gradlew :atlas-payment:test`
- `./gradlew :atlas-payment:checkstyleMain :atlas-payment:checkstyleTest`
- `PaymentCaptureCancellationFenceTest`: capture 예약·취소 fence
- `PaymentServiceImplWebhookLockTest`: owner lock 적용
- `PaymentWebhookProcessorAuthorizationEventTest`: authorization webhook
- 한계: 성능 측정 아님, 구조 분리

## 외부 기준

- Martin Fowler, [Large Class](https://refactoring.com/catalog/extractClass.html): class가 여러 변경 이유를 가질 때 extract
- Spring, [TransactionTemplate](https://docs.spring.io/spring-framework/reference/data-access/transaction/programmatic.html): provider 호출을 transaction 밖에 두는 경계
