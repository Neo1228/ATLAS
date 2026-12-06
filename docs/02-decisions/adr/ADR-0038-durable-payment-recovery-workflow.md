# ADR-0038: 결제·환불 복구 워크플로우

- 상태: Accepted(구현 완료)
- 날짜: 2026-11-16
- 추적: [Issue #293](https://github.com/Neo1228/ATLAS/issues/293)
- 갱신: 시도 한도 기본값(8 → 202), 버려진 claim 한도(8)는 [ADR-0106](ADR-0106-payment-recovery-retry-budget-and-distributed-candidates.md) 변경
  - 아래 "8회"는 이 ADR 당시 값
  - 8회는 backoff 합 약 83~116초로 24시간 window, 15분 상한 미달 ([EXP-117](../../03-experiments/EXP-117-distributed-upgrade-candidates-reproduction.md) H1)

## 맥락

- `PaymentAttempt`, `PaymentRefundOperation`의 provider 요청 식별자와 `PENDING`/`UNKNOWN` 상태 DB 보존
- worker 부재 시 API 프로세스의 provider 요청 전후 종료, 구매자 재조정 요청이나 별도 운영 조치가 복구 시작
- 결제 미확정 상태의 TTL 실패 처리 배제, 재고 예약 보존 계약 유지 ([ADR-0029](ADR-0029-order-payment-recovery-contract.md))
- 영속 webhook 재시도 큐의 책임은 들어오는 webhook 이벤트 상관관계 재시도 ([ADR-0032](ADR-0032-paypal-webhook-retry-queue.md))
- 결제, 환불 provider operation 복구 작업은 다른 상태, idempotency 경계로 별도 모델
- Scheduler는 webhook retry worker와 같은 bounded scheduler 정책 ([ADR-0031](ADR-0031-bounded-application-scheduler.md))

## 결정

### 영속 작업과 진실의 원천

- `payment_recovery_job`은 `PAYMENT_ATTEMPT`, `PAYMENT_REFUND` 지시 단일 작업 행
- `(payment_attempt_id)`, `(payment_refund_operation_id)` unique constraint의 operation별 작업 중복 차단, FK/CHECK constraint의 잘못된 참조/종류 조합 차단
- 결제/환불 aggregate의 진실의 원천과 queue row의 재실행 일정, lease, 시도 횟수, 마지막 안전 오류 코드만 보유
- 작업 claim 시 매번 현재 payment/refund 상태 재조회
- payment attempt/refund operation provider 호출 단계 전환과 동일 DB transaction enqueue. "상태 미확정, 재시도 의도 미기록" DB crash gap 차단
- 기존 보류 operation의 `V1__baseline.sql` backfill(구 V38 migration은 baseline에 squash)
- 대기 중인 고객 승인 redirect의 provider order ID, approval URL 확인 시 `WAITING_FOR_BUYER`
- Worker의 새 결제 요청 미생성, 승인 callback 시작 시 기존 작업 재활성화

### Claim, lease 및 실행

- PostgreSQL `FOR UPDATE SKIP LOCKED` due 작업 atomic claim, UUID lease token, 만료 시각 기록
- DB transaction의 claim 직후 종료, provider/network 작업의 row lock, DB connection 내 실행 배제
- Worker의 operation별 1건 claim 후 처리. 다른 인스턴스의 서로 다른 행 병렬 claim, 만료 lease의 crash 후 회수
- 완료, 재예약의 recovery job ID, 현재 lease token 조건 갱신, 오래된 worker ack 거부
- Application 모듈 전용 scheduler의 기존 예약 작업과 thread 비공유
- Worker의 설정된 batch 크기, poll 간격, lease 기간 준수
- Application 계층의 `com.atlas.payment.service.PaymentRecoveryService`, `com.atlas.payment.dto.response`만 의존
- Repository, projection의 payment 모듈 내부 잔류, facade의 DTO 변환, `ModuleBoundaryTest` 계층 경계 무예외 유지
- Payment attempt의 기존 `OrderService`/`CheckoutPaymentService` 재조정 경로, refund의 `OrderRefundService` 재조정 경로 사용
- 별도 worker의 금액, order, 재고 상태 직접 갱신 배제

### 재시도, 검토 및 금전 안전성

- Semantics at-least-once. exactly-once provider 실행 보장 주장 배제
- 매 재시도의 attempt/phase, refund operation 저장 provider request ID 사용
- 현재 상태/phase 재검증, 기존 row lock/상태 전이 재사용
- `UNKNOWN`의 성공/실패 추정 배제, 확정 결과 부재 시 bounded 지수 backoff+jitter 적용
- 기본 최대 자동 시도 8회, 복구 window 24시간, 한도 초과 시 `NEEDS_REVIEW` 격리
- 결제, refund 확정 전 order/재고 reservation 미해제
- 승인 대기, 미확정 provider 응답, operation 복구 실패의 서로 다른 상태
- Operator 재처리 기본 비활성, 활성화 시 32자 이상 비밀번호 필수 Basic-auth security chain 사용
- 조회 bounded pagination, task별 Idempotency-Key, 사유, actor의 append-only audit table 기록
- task당 최대 3회 제한
- Provider response body, credential, raw webhook, payment secret 미저장
- 작업 행, 로그, operator read model 미저장

## 상태 흐름

```mermaid
stateDiagram-v2
    [*] --> PENDING: 결제/환불 작업과 같은 DB transaction에서 enqueue
    PENDING --> PENDING: lease claim / transient·UNKNOWN 결과는 backoff 재예약
    PENDING --> WAITING_FOR_BUYER: PayPal 승인 redirect가 확정됨
    WAITING_FOR_BUYER --> PENDING: 구매자 승인 callback
    PENDING --> COMPLETED: 기존 payment/refund 상태가 terminal
    PENDING --> NEEDS_REVIEW: 최대 시도 또는 24시간 복구 window 초과
    NEEDS_REVIEW --> PENDING: 인증된 operator의 제한된 감사 재처리
```

## 실패 동작

| 실패 시점 | 결과와 복구 |
| --- | --- |
| DB 상태/작업 enqueue 전 transaction rollback | 둘 다 rollback, worker의 부분 작업 실행 배제 |
| operation commit 후 API 프로세스 종료 | due job의 저장 request ID 기준 복구 |
| provider 응답 후 local 결과 commit 전 종료 | lease 만료 후 at-least-once 재실행, 동일 provider ID, 상태 재검증 사용 |
| worker의 lease 만료 후 늦은 완료 | lease token compare-and-set 실패, 오래된 worker의 queue 상태 덮어쓰기 불가 |
| 복구 window, 시도 한도 초과, 결과 계속 UNKNOWN | `NEEDS_REVIEW`, 결제/재고 추정 확정 배제 |
| 구매자 승인 redirect 대기 | `WAITING_FOR_BUYER`, 자동 provider 재호출 배제 |

## 대안과 절충

- **요청 시에만 재조정:** 현재 구조 유지, 사용자 오류 인지 후 재요청, process crash 이후 자동 복구 신호 부재
- **payment row 직접 polling**
  - 별도 broker 부재 가능, lease, backoff, operator 감사 상태의 business row 혼합
  - phase별 복구 정책 표현 어려움, 전용 작업 행 선택
- **Kafka/RabbitMQ 등 broker**
  - 다중 consumer routing 제공, DB operation/broker publish 사이 이중 쓰기/추가 인프라 미해결
  - 현재 단일 application, PostgreSQL 규모의 transactional DB 작업 큐 단순성, broker 도입은 별도 근거 시 재검토

- 선택 방식의 DB polling, 추가 테이블 비용, provider idempotency 계약 의존
- 운영 비용 제한: `SKIP LOCKED`, due/needs-review partial index, bounded batch, lease 만료
- 안전한 오류 코드, queue 상태 metrics의 운영 관측
- Network/provider latency의 lease 초과 시 중복 시도 가능, lease token의 provider exactly-once 대체물 아님
- 같은 stored request ID, operation-level state check 필수

## 운영 및 검증

- 기본 설정: poll interval 1초, initial enqueue delay 30초, batch 최대 10(건별 claim), lease 60초
- exponential backoff 1초–15분, 최대 8회/24시간
- `atlas.payment.recovery.worker.enabled` worker 중지, operator 경계의 별도 기본 비활성 설정
- Prometheus의 상태별 queue gauge, `oldest_due_age_seconds` 노출
- operation type별 claim/failure/retry/completion counter, 처리 duration timer 노출
- 운영자의 `/api/internal/payment/recovery/needs-review` bounded 조회
- 사유, Idempotency-Key 포함 `POST /api/internal/payment/recovery/{recoveryJobId}/requeue`만 재처리
- PostgreSQL 통합 테스트: `V1__baseline.sql` backfill, 동시 다중 worker claim, stale lease fencing
- operator 재처리 멱등성/감사, 구매자 승인 대기 분리, payment/refund reconciliation routing 검증
- 로컬 테스트, 성능 결과의 운영 부하/SLA 증거 일반화 배제
