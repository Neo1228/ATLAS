# ADR-0207: 주문 결제 결과 적용 process manager

- 상태: 채택
- 날짜: 2026-12-17
- 관련: [#1362](https://github.com/Neo1228/ATLAS/issues/1362), [ADR-0206](ADR-0206-eda-transition-program-and-boundaries.md), [ADR-0180](ADR-0180-external-io-transaction-boundary.md), [ADR-0184](ADR-0184-lease-clock-and-relay-fencing.md), [EDA 전환 배경과 기준선](../eda-transition-boundaries.md)
- 관련 결정: [D-294](../../00-governance/decision-log.md)

## 문제

- `OrderServiceImpl.applyPayment` 한 transaction 안의 주문 잠금, settlement 원장 기록, inventory claim·release, admission slot release, fulfillment 초기화, payment owner 적용
- settlement와 inventory의 local write가 주문 transaction에 묶인 경계 결합과 lock 보유 시간
- 외부 PayPal 호출은 transaction 밖이지만 결과 적용 transaction은 여러 경계 service 호출 포함
- crash나 lease 만료 뒤 같은 결제 결과 재적용 시 단계 중복·순서 문제 가능성

## 결정

1. `order_payment_process` table을 주문 경계의 영속 process manager로 추가
   - key는 `order_id`, 대상은 적용 중인 `attempt_id`와 목표 `outcome(PAID, CANCELLED, FAILED)`
   - `required_steps`, `completed_steps` 비트마스크로 단계 진행 기록
   - `lease_token`, `lease_until`, `attempts`, `next_attempt_at`, `last_error_code`로 fencing과 재시도 관리
   - 이미 예약된 process의 `outcome`은 바꾸지 않고 `attempt_id`는 NULL에서만 채우며 `required_steps`는 합집합으로 늘리기만 함
   - `claim`은 `next_attempt_at <= now`인 PENDING 행만 claim해 backoff 우회 차단
2. 단계는 `PROVIDER_VOID`, `SETTLEMENT`, `INVENTORY`, `ADMISSION`, `FINALIZE`, `OWNER_APPLIED`로 분리
   - `PROVIDER_VOID`는 취소·실패로 닫는 활성 authorization을 provider에서 해제하고 pending이면 `PROVIDER_VOID_PENDING` defer로 재시도
   - `PROVIDER_VOID` 실행 중 캡처가 이미 확정됐으면 완료 단계 0인 process를 `PAID`로 다시 계획
   - 각 단계는 owning 모듈의 공개 계약을 자기 transaction에서 호출
   - `FINALIZE`만 주문 local transaction으로 주문 상태와 fulfillment 갱신
   - settlement는 `(orderId, attemptId)` 멱등 계약, inventory는 reservation 상태 전이 멱등, admission은 slot release 멱등, owner 적용은 attempt 상태 확인으로 반복 실행 흡수
3. `OrderServiceImpl`은 항상(과거 flag `atlas.order.payment-process.enabled=true`는 [ADR-0218](ADR-0218-process-manager-cutover-gate-result.md)에서 삭제) 결제 결과를 process manager에 예약하고 즉시 한 번 실행
   - 기본값 `true`, `false`로 되돌리면 기존 단일 transaction 경로 사용
   - terminal이 아닌 결제 상태는 기존처럼 주문 local 상태만 갱신
   - process 단계는 lease를 잡은 작업자만 완료 가능, lease 변경 시 완료 표시 거부
4. `OrderPaymentProcessScheduler`가 주기적으로 due PENDING 행 재개
   - 최대 시도 횟수 초과 시 `FAILED` 상태로 정지, 무한 자동 재시도 금지
   - 지표로 pending 수, 재개 수, poll 결과 노출

## 조건과 한계

| 조건 | 동작 |
|---|---|
| process 활성화 + 정상 결제 | settlement, inventory, admission, finalize, owner 적용 순서 실행 후 DONE 기록 |
| 단계 예외 | PENDING과 lease 해제, 지수 backoff로 다음 시도 예약 |
| lease 상실 | 다른 작업자 claim 후 기존 작업자 완료 표시 거부 |
| 결제 시도가 있는 취소 | `PROVIDER_VOID`에서 provider void, pending이면 defer, voided 뒤 inventory, admission, finalize |
| 취소·실패 중 캡처 확정 | 완료 단계 0인 process를 `PAID`로 다시 계획 |
| 최대 시도 초과 | FAILED로 남기고 운영 확인 대상 |
| 이미 DONE이거나 다른 outcome으로 재예약 | 기존 outcome과 단계 완료 기록 유지, 덮어쓰기 차단 |
| flag false | 기존 단일 transaction 경로 사용 |

## 외부 사례 검토

- [Azure Saga pattern](https://learn.microsoft.com/en-us/azure/architecture/patterns/saga): 단계별 local transaction, retryable idempotent transaction, 보상과 모니터링 요구
- [Temporal idempotency](https://temporal.io/blog/idempotency-and-durable-execution): at-least-once activity 재시도에서 business idempotency key와 unique operation table 요구
- [Microservices.io transactional outbox](https://microservices.io/patterns/data/transactional-outbox.html): outbox relay 중복 전달과 consumer 멱등 요구
- 적용: PayPal capture 이전은 보상 가능 단계, capture는 pivot, capture 뒤는 idempotent retryable 단계
- 각 단계는 효과 뒤 `complete_step` 전 crash 시에도 재실행 필요
- process key와 outcome은 idempotency key처럼 고정

- 주문 단일 결제 결과의 `OrderServiceImpl.applyPayment` 경로 대상
- 기본 활성화는 `BuyerFlowIntegrationTest`와 `OrderPaymentProcessIntegrationTest`에서 검증
- checkout 다중 주문 결제는 기존 경로 유지
- checkout 다중 주문 결제, 환불, payment command outbox와 Kafka consumer 전환은 후속 P2 작업
- 결제 시도가 있는 주문 취소 provider void 경계 포함, provider 결과 불명은 `PROVIDER_VOID_PENDING`과 복구 job으로 수렴
- 공유 transaction 제거의 첫 단계이며, 이벤트 버스 기본 경로 승격이나 물리 DB 분리 의미 아님

## 대안

| 대안 | 기각 이유 |
|---|---|
| 기존 단일 transaction 유지 | P2의 공유 transaction 제거 목표 충돌 |
| Kafka를 먼저 기본 경로로 전환 | 공유 transaction 잔존 상태에서 broker 장애만 추가 |
| 각 service 호출을 REQUIRES_NEW로 감싸기 | 호출자 transaction과 잠금 의미 불명확, crash 복구 상태 부재 |

## 검증

- `OrderPaymentProcessIntegrationTest`: capture 정상 완료와 멱등 재호출, backoff 중 재진입 차단, 완료 표시 상실 가정 재실행의 원장 중복 0, outcome 덮어쓰기 차단, 단계 실패 후 PENDING 복구, 취소 시 inventory 해제와 finalize 검증
- `OrderCancelProviderVoidIntegrationTest`: provider void pending defer와 재개, 캡처 확정 경쟁에서 PAID 재계획 검증
- `BuyerFlowIntegrationTest`: 결제 제출·재조정과 기존 주문 흐름 회귀 검증
- `./gradlew :Atlas-order:compileJava :atlas-application:compileJava :Atlas-order:checkstyleMain :atlas-application:checkstyleMain` 통과
- 전체 회귀와 장애·부하 검증은 PR CI와 후속 P2 회차에서 기록
