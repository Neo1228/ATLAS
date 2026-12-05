# ADR-0046: Payment recovery workflow 확장

- 상태: Accepted — 구현 추적: [#409](https://github.com/Neo1228/ATLAS/issues/409)
- 날짜: 2026-11-19
- 관련 결정: [ADR-0029](ADR-0029-order-payment-recovery-contract.md), [ADR-0038](ADR-0038-durable-payment-recovery-workflow.md)

## 맥락

- 주문/checkout/refund 업무 상태, PayPal side effect의 동일 DB transaction 배치 불가
- 현재 외부 호출의 transaction 밖 실행, DB connection provider 지연 비결합
- 프로세스 종료 복구 durable workflow 부재
- 단일 주문: `PAYMENT_SUBMITTED` commit 후 `payments.submitInitial` 호출(`OrderServiceImpl.submitPaymentLocked`, 171–197행)
- buyer-wide checkout: checkout/order 상태 commit 후 `payments.submitCheckout` 호출(`CheckoutPaymentServiceImpl.submit`, 87–126행)
- 환불 요청: order-side refund record commit 후 `payments.refundOrder/refundCheckout` 호출(`OrderRefundServiceImpl.refund`, 108–128행)
- Payment/refund provider terminal 상태, `payment_recovery_job=COMPLETED`의 order/inventory/settlement transaction 선행 durable
- Recovery worker terminal shortcut의 owner effects 미적용, 작업 종료
- 결제 시도/환불 operation 없는 pending 업무 잔존
- provider 자금 이동 완료, 주문/재고/fulfillment/settlement 미반영
- 일반적 throughput 가정 아닌 코드 실제 commit 경계 확인 복구 불능

## 결정

1. 별도 order outbox/queue, broker 미추가, 기존 PostgreSQL `payment_recovery_job` 확장
   - 단일 durable workflow: intent, provider operation, owner application 3단계
   - `work_stage`: `PROVIDER` 또는 `APPLY`
   - 기존 job의 provider operation별 1개 유지
2. `PaymentService`의 DB-only `prepare` 동작 분리
   - Order/checkout transaction의 owner state, `PaymentAttempt`, `PROVIDER/PENDING` recovery job 동시 commit
   - PSP HTTP 호출의 commit 이후 한정
   - attempt ID의 owner record 동일 transaction 기록
3. Refund reservation transaction 동시 commit 대상
   - refund request/items, idempotent `PaymentRefundOperation`, recovery job
   - order-refund-to-operation link/payment status
   - PSP refund 호출의 commit 이후 실행
4. Provider payment/refund terminal 시에도 job 완료 처리 0건
   - Payment/refund operation 동일 transaction의 job `APPLY/PENDING` 전환
   - Buyer approval 대기의 `PROVIDER/WAITING_FOR_BUYER` 유지, callback/webhook 재개
5. Order/checkout/refund service의 `payments.markOwnerApplied(...)` 호출
   - transaction 내 inventory claim/release/restoration, fulfillment
   - settlement journal, owner status 적용
   - 그 호출의 `APPLY` 단계 job 완료
   - DB commit 전 종료 시 업무 변경, completion 동시 rollback, 재전달
   - commit 후 종료 시 둘 다 반영
6. Recovery worker의 `PROVIDER` 한정 PayPal operation 실행/대조, `APPLY`의 저장 결과 owner 반영
   - Terminal operation skip, 완료 처리 배제
   - Retry/lease의 기존 bounded `FOR UPDATE SKIP LOCKED`, lease token, capped jittered backoff, `NEEDS_REVIEW` 사용
7. 신규 외부 스택 미도입
   - 같은 PostgreSQL transaction 경계, 현재 DB queue 보유, 별도 broker의 원자성 미향상, relay/replay/운영 복잡성 추가
   - 실제 queue age/DB contention 측정의 수평 worker, CDC/broker 이전 근거

## SSOT와 실패 처리

- PayPal 실제 승인/capture/환불 금액, provider IDs: `payment_attempt`/`payment_refund_operation`, 검증된 webhook/provider 응답
- 주문/checkout/refund 상태, 재고/fulfillment/settlement: 각 도메인 테이블
  - Settlement source ID, inventory state transition의 반복 적용 멱등 유지
- `payment_recovery_job`: 실행 의도, stage, retry/lease만 기록
  - 업무 사실, payment 상태 대체 SSOT 아님
  - payload 금액/개인정보 미복제
- intent commit 전/rollback: 업무 상태, attempt/operation, job 모두 미생성
- intent commit 후 PSP 호출 전 종료: `PROVIDER/PENDING` job의 같은 attempt/operation dispatch
- PSP 응답/프로세스 종료 후 local application 전: terminal result의 `APPLY/PENDING` 잔존
- worker의 order/refund effects 적용
- local application 중 종료: 업무 effects, job completion의 한 transaction, 모두 rollback
  - 재전달의 같은 provider result, owner key 재사용
- application commit 후 acknowledgement 전 종료: acknowledgement 동일 transaction, 중간 상태 부재
- timeout/UNKNOWN: 같은 phase/refund 저장 PayPal request ID 조회, 재사용
  - Provider idempotency 보장 기간 초과 ambiguous operation의 새 side effect 무작정 전송 배제, `NEEDS_REVIEW` 보존
- Declined payment 활성 authorization 잔존 시 업무 완료 배제
  - 필요한 void의 provider 단계 완료 후 owner application 완료

## 동시성·확장·운영

- DB queue의 bounded batch, `FOR UPDATE SKIP LOCKED` 기반 다중 replica 무경쟁 claim
- lease token의 stale worker completion fencing
- Provider 요청의 DB transaction 밖 위치, phase별 고정 request ID 사용
- lease 만료 후 중복 delivery 동일 operation 수렴
- Job의 provider call 전체 exactly-once 실행 주장 배제
- 관측 대상: stage별 pending/waiting/needs-review count, oldest due age
- provider terminal→owner application latency, retry/backoff
- lease takeover/stale token
- payment owner attempt/job 부재 pending orphan, terminal operation 미적용 상태
- DB connection acquisition/wait
- 구현 지표: `atlas.payment.recovery.jobs{status}`(전체), `atlas.payment.recovery.stage.jobs{work_stage,status}`
- `atlas.payment.recovery.stage.oldest_due_age_seconds{work_stage}`, `atlas.payment.recovery.duration{operation_type,work_stage}`
- `work_stage=APPLY` pending count, due age의 provider terminal 이후 owner 적용 대기
- 별도 latency histogram 없는 기존 lease/backoff 구조 관측
- 실제 처리 지연 분포 필요 시 histogram 추가
- Bounded batch, connection budget 준수, DB 스펙 증설 배제
- `NEEDS_REVIEW` 작업 자동 삭제 배제, 제한된 operator requeue 복구

- `payment_recovery_job`의 거래별 단일 row, provider stage/owner application stage 같은 attempt/refund operation 연결
- Backfill의 missing owner attempt/job, missing refund operation/link/job
- terminal provider result와 unresolved owner idempotent 식별
- Facts 모호 refund의 금액 이동 자동 재시도 배제, migration 전 operator review 요건
- 완료/증빙 테이블 retention, unresolved job retention 분리

## 검증

- Crash injection: order/checkout/refund intent commit 후 provider call 전
- provider terminal persistence 후 local application 전, local application 중간
- 구현 회귀 테스트: `PaymentWorkflowCrashWindowIntegrationTest`
  - (1) checkout intent commit 후 provider dispatch 전 종료 spy 주입, job same attempt 검증
  - (2) capture 결과만 저장 상태 worker owner 적용 1회 실행
    - inventory claim, fulfillment 초기화, settlement 1건
    - job `APPLY/COMPLETED` 종료 검증
  - 두 번째 시나리오 worker 2회 추가 실행, 중복 side effect 부재 확인
- `PaymentRecoveryIntegrationTest`: 동시 claim fencing, lease 만료 재획득, `WAITING_FOR_BUYER` 전환, operator requeue 상한/멱등 검증
- Repeated API/webhook, concurrent replicas, lease expiry/stale worker
- provider timeout/UNKNOWN, refund result loss, approval callback race
- Declined-with-active-authorization → void
- void success → cancellation/inventory release
- capture → inventory/fulfillment/settlement
- refund → inventory restoration/settlement reversal
- 재시작 후 같은 provider operation, owner transaction 수렴
- settlement/inventory side effect 비중복 확인
- Stage별 backlog age, `NEEDS_REVIEW` alert 확인

## ADR-0029와의 관계

- ADR-0029의 당시 worker/outbox 필요 정당화 unresolved-operation 증거 부족
- client replay/provider retry 선택
- 이번 결정의 실재 commit 사이 유실 경계, terminal recovery shortcut 증거 기반 범위 대체
- 기존 SSOT, provider idempotency, inventory-release, ambiguous-state 계약 유지
- PSP 호출의 DB transaction 밖 계속 실행

## 검증 상태

- `측정`: `PaymentWorkflowCrashWindowIntegrationTest` 2 시나리오, 중복 side effect 0
- `측정`: `PaymentRecoveryIntegrationTest`, claim fencing과 lease 재획득 통과
- `가정`: provider idempotency와 작업 단위 재전달이 중복 효과 0
- `설계상 제외`: 실제 broker / CDC 이전, queue age와 DB contention 수평 worker
