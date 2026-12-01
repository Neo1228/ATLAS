# ADR-0032: PayPal 웹훅 상관관계 재시도 큐

- 날짜: 2026-11-16
- 상태: 승인
- 이슈: [#277](https://github.com/Neo1228/ATLAS/issues/277)

## 배경

PayPal 웹훅이 로컬 결제 시도와 상관관계를 만들 수 있기 전에 도착할 수 있다. 재시도 가능한 응답은 안전하지만 제공자 전달 일정에 의존하며 복구 기회를 놓칠 수 있다. 원본 웹훅을 저장할 필요는 없으며 서명이나 관련 없는 제공자 데이터를 보관할 위험이 있다. 여러 애플리케이션 인스턴스가 동일한 재시도 작업을 동시에 소유하지 않아야 한다.

## 결정

- 서명 검증 후 명시적 재시도 가능 상관관계 결과만 `paypal_webhook_retry` 기록
- 행 필드: `PaymentWebhookEvent` 재구성용 이벤트 식별자, 정규화 필드
- 미저장: 원본 body, header, signature, credential
- 성공 응답 전 insert commit 필수
- 저장 오류: 서버 오류 전파, 제공자 재전송 유도
- Scheduler: PostgreSQL `FOR UPDATE SKIP LOCKED` CTE, 60초 lease로 due row 1건 claim
- 고유 lease token: 만료 worker의 완료·재예약 덮어쓰기 방지
- 기존 payment event idempotency, owner lock 유지
- Worker: 이미 검증된 이벤트의 DB 상관관계·도메인 처리만 재실행
- Provider operation: 미수행

## 상태 머신

```text
검증된 웹훅
  ├─ accepted / duplicate ───────────────> 일반 처리; 재시도 행 없음
  ├─ 영구 mismatch ──────────────────────> terminal 거부; 재시도 행 없음
  └─ 재시도 가능한 상관관계 mismatch ───> PENDING 영속화 후 성공 응답

PENDING (attempt_count 0)
  └─ due + lease claim ──────────────────> PENDING (attempt_count + 1)
       ├─ 성공 / duplicate / 영구 mismatch -> 재시도 행 삭제
       ├─ 여전히 재시도 가능 / 일시 오류 -> backoff 예약 및 lease 해제
       └─ 8번째 시도도 해결/실패되지 않음 -> EXHAUSTED; 진단 정보와 완료 시각 보존

EXHAUSTED는 terminal이며 claim 대상에서 제외한다. 운영자는 event id, attempt_count,
last_error, finished_at을 확인할 수 있다. lease가 만료된 미완료 PENDING 행은 다시 claim 가능하다.
```

## 제한 및 예외

- worker 최대 시도 횟수는 8회이며, 최초 웹훅 전달은 worker 시도 횟수에 포함하지 않는다
- batch 크기는 1이다. 느린 이벤트 처리 중 뒤의 이벤트 lease가 만료되는 상황을 방지한다
- 재시도 간격은 attempt 1부터 1, 2, 4, 8, 16, 32, 64초이며 최대 300초로 제한한다
- Worker는 기본 활성화되며 `initial delay`와 poll 간격은 각각 1초, lease는 60초이다. 테스트는 `atlas.paypal.webhook-retry.worker.enabled=false`와 `PT24H` 간격을 사용해 background claim을 비활성화한다
- 처리가 lease보다 오래 걸리면 다른 인스턴스가 같은 이벤트를 claim할 수 있다. owner lock, idempotent 처리 및 lease token fencing으로 중복 부작용과 오래된 queue 갱신을 방지한다. lease heartbeat는 제공하지 않는다
- 영구 amount/status/currency/provider-id mismatch는 재시도하지 않는다. 재시도 가능한 상관관계 결과만 queue에 넣는다
- queue에는 정규화한 최소 필드만 보존하며 원본 웹훅 콘텐츠를 보존하지 않는다
- EXHAUSTED 행은 운영자 확인을 위해 유지한다. 자동 정리 정책은 이 결정에서 도입하지 않는다

## 결과

스케줄러 pool은 기존 세 개 expiry 작업과 독립된 webhook retry 작업을 위해 3개에서 4개로 증가한다. 여러 인스턴스의 조정은 PostgreSQL이 담당하며 JVM 내 스케줄링만으로 분산 lock을 대체하지 않는다. 재시도 경로는 이미 검증된 이벤트만 처리하며 provider API operation을 시작하지 않는다.

## 운영자 EXHAUSTED 조회·재시도 (#279, D-089)

EXHAUSTED는 별도 opt-in HTTP Basic chain으로만 노출한다. chain은 `atlas.payment.webhook-retry.operator.enabled`로 제어하며 `atlas.payment.webhook-retry.operator.username`과 `atlas.payment.webhook-retry.operator.password`를 사용한다. 활성화 시 username이 필요하고 password는 최소 32자여야 한다. 일반 JWT 계정 역할을 확장하지 않는다.

## 시도별 영속 이력 및 운영자 read model (#281, D-090)

큐 행은 현재 스케줄링 상태이며 성공 시 삭제되고 수동 재시도 시 카운터가 초기화될 수 있으므로 시도 이력의 원본이 아니다. 각 lease 처리 시도를 큐와 독립적으로 영속 보존하고, 큐 삭제나 재등록 이후에도 조회할 수 있어야 한다. 시도 행은 삭제하지 않으며 `CLAIMED`에서 종료 결과로의 조건부 갱신 한 번만 허용한다. 서로 다른 재처리 주기의 시도를 카운터 재사용 때문에 합치지 않는다. 기존 큐 행만으로 과거 시도를 복원하거나 이 기능 도입 전 이력이 완전하다고 주장하지 않는다.
