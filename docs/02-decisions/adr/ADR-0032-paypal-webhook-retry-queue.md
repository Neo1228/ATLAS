# ADR-0032: PayPal 웹훅 상관관계 재시도 큐

- 날짜: 2026-11-16
- 상태: 승인
- 이슈: [#277](https://github.com/Neo1228/ATLAS/issues/277)

## 배경

- PayPal webhook: 로컬 결제 시도 상관관계 생성 전 도착 가능성
- 재시도 가능 응답: 안전, 제공자 전달 일정 의존, 복구 기회 상실 위험
- 원본 webhook 저장 불필요, 서명·무관 제공자 데이터 보관 위험
- 여러 애플리케이션 인스턴스의 동일 재시도 작업 동시 소유 금지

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
last_error, finished_at을 확인할 수 있다. lease가 만료된 PENDING 행은 다시 claim 가능하다.
```

## 제한 및 예외

- worker 최대 시도 8회, 최초 webhook 전달은 worker 시도 미포함
- batch 크기 1, 느린 event 처리 중 뒤 event lease 만료 방지
- 재시도 간격: attempt 1부터 1, 2, 4초
- 이어서 8, 16, 32, 64초
- 최대 300초
- Worker 기본 활성화
  - initial delay·poll 간격 각 1초, lease 60초
  - 테스트: `atlas.paypal.webhook-retry.worker.enabled=false`와 `PT24H` 간격, background claim 비활성화
- 처리 시간 > lease: 다른 인스턴스의 같은 event claim 가능성
- owner lock, idempotent 처리, lease token fencing: 중복 부작용·오래된 queue 갱신 방지
- lease heartbeat: 미제공
- 영구 amount/status/currency/provider-id mismatch: 재시도 배제
- 재시도 가능 상관관계 결과만 queue 기록
- queue: 정규화 최소 필드만 보존, 원본 webhook 콘텐츠 미보존
- EXHAUSTED 행: 운영자 확인용 유지
- 자동 정리 정책: 이 결정 미도입

## 결과

- Scheduler pool: 기존 expiry 3개 + 독립 webhook retry 작업, 3개→4개
- 여러 인스턴스 조정: PostgreSQL 담당
- JVM 스케줄링만으로 분산 lock 대체 불가
- 재시도 경로: 이미 검증된 event만 대상
- provider API operation: 미시작

## 운영자 EXHAUSTED 조회·재시도 (#279, D-089)

- EXHAUSTED: 별도 opt-in HTTP Basic chain 전용 노출
- chain 제어: `atlas.payment.webhook-retry.operator.enabled`
- credential: `atlas.payment.webhook-retry.operator.username`, `.password`
  - 활성화 시 username 필수
  - password 최소 32자
- 일반 JWT 계정 역할: 미확장
- GET path: 0부터 시작 page, size 기본 20·최대 100, 읽기 전용 페이지
- `page * size` offset 최대 10,000
- 음수 page·초과 offset: 400 거절, 대규모 OFFSET scan 방지
- 조회 대상: EXHAUSTED 행만
- 선택 필드: 이벤트 식별, 유형, attempt count, 생성·완료 시각
- 미조회: payload, resource/provider 식별자
- 미조회: 오류 문자열, 결제, 환불 상태, 금액
- POST requeue: EXHAUSTED 행만 재대기
- 필수: `Idempotency-Key`, 비어 있지 않은 operator reason
- audit 기록: 요청자 principal, 사유
- audit 기록: 시각, 키, 불변 audit 행
- 이벤트당 수동 재시도 최대 3회
- 같은 키·같은 요청: 큐 행 삭제 뒤에도 기존 성공 재사용
- 같은 키의 다른 actor/event/reason: 409 거절
- PENDING, 누락, 제한 초과: 거절
- 영구 거부 이벤트: queue 미등록
- EXHAUSTED 행 잠금, 전이, 전역 키 audit, 횟수 증가: 한 transaction
- 제한 기준: durable audit
- 초기화 대상: 큐 scheduling 필드만
- PaymentAttempt/payment/refund/provider 상태: 미기록
- 응답 202, webhook worker만 재처리
- 운영자 인증: 이벤트 재처리·외부 provider 호출 권한 미부여
- operator action 대상: 검증된 큐 이벤트만
- 처리 책임: 기존 worker 유지

## 시도별 영속 이력 및 운영자 read model (#281, D-090)

- 큐 행: 현재 스케줄링 상태, 성공 시 삭제, 수동 재시도 시 counter 초기화
- 시도 이력 원본: 큐 행 미해당
- 각 lease 처리 시도: 큐와 독립 영속 보존
- 큐 삭제·재등록 이후에도 조회 가능 필수
- 시도 행 삭제 금지
- `CLAIMED`에서 종료 결과로의 조건부 갱신 1회만 허용
- 서로 다른 재처리 주기 시도: counter 재사용으로 미합침
- 기존 큐 행만의 과거 시도 복원: 불가
- 기능 도입 전 이력 완전성: 미주장
- V33: lease당 1행 기록
- 행 필드: 독립 ID, `event_id`, `event_type`, `attempt_number`
- 추가 필드: `lease_token`, `outcome`, `claimed_at`, nullable `finished_at`
- 결과 구분
  - `CLAIMED`, `CORRELATION_MISS`
  - `TRANSIENT_ERROR`, `PROCESSED`
  - `PERMANENT_REJECT`, `EXHAUSTED`, `LEASE_EXPIRED`
- 큐 FK 부재: 큐 삭제 후에도 이력 잔존
- 행 상태: `CLAIMED` 진입, 종결 UPDATE(`outcome`, `finished_at`) 1회
- 그 밖의 UPDATE, DELETE, TRUNCATE: V1 trigger 거절
  - 운영 UPDATE 4건 모두 종결
  - D-116 "append-only" 표현은 [EXP-116](../../03-experiments/EXP-116-audit-table-append-only-guards.md)에서 정정
- lease token: 저장 시 상관관계 전용, 운영자 응답 미포함
- 상세 스키마: [V33 migration](https://github.com/Neo1228/ATLAS/blob/8bfc366bb23647993518591b06c3b9c8f6034adf/ATLAS-application/src/main/resources/db/migration/V33__paypal_webhook_retry_attempt_history.sql) 참조 (#529에서 기준 스키마로 통합되기 전 커밋)
- 운영자 read model: [D-089](../../00-governance/decision-log.md#d-089) opt-in 설정, 별도 Basic 인증, `PAYMENT_WEBHOOK_RETRY_OPERATOR` 권한 경계 공유
- GET 제공: `/api/internal/payment/paypal/webhook-retries` 아래 요약, PENDING 목록, 이벤트별 이력
- 조회: 큐 claim, lease 갱신, 재시도 미수행
- 조회: 감사 쓰기, payment/refund/provider 상태 변경 미수행
- 수동 재시도: 기존 별도 POST, 멱등성, 감사, 횟수 제한 준수
- 요약: PENDING/EXHAUSTED 수, 각각 가장 오래된 시각, 만료 lease 수, 최근 24시간 시도 결과별 수
- 24시간 경계·만료 판정: 서버/DB 시계
- 만료 lease: `lease_until IS NOT NULL AND lease_until < CURRENT_TIMESTAMP`
- 집계: DB grouped SQL projection, 전체 큐·이력의 애플리케이션 메모리 미적재
- 각 조회: 시점별 관측값, 동시 worker 중 요청 간 snapshot 일치 미보장
- PENDING 목록·이벤트별 이력: 제한 페이지 크기, offset 검증 페이지 조회
- offset 상한: 기존 #279와 같은 10,000
- 이력 조회: 큐 행 부재 시에도 이벤트 ID 조회 가능, 안정 정렬
- 이력 부재: 빈 결과, 무제한 목록 반환 금지
- 응답: 명시적 안전 필드만 투영
- 시도 이력: 결과, 시각 등 제한
- 수동 작업 timeline: 명시적 이벤트 분류와 시각만 노출
- 미노출: 임의 사유, idempotency key, lease token
- 미노출: 예외 원문, 정규화 provider ID
- 미노출: webhook payload, 인증 정보
- 기존 감사 테이블의 사유 보존: read model 공개 허용 미해당
- 이 결정: 새 운영자 조회·이력 안전 경계
- retry 정책·결제 확정 규칙: 불변
- 상세 결정: [D-090](../../00-governance/decision-log.md#d-090), 선행 운영자 작업: [D-089](../../00-governance/decision-log.md#d-089), 구현 범위: [#281](https://github.com/Neo1228/ATLAS/issues/281)

## 용량 가정

- 프로필: `P2` / `S2` — 결정 기준 프로필; 실제 운영 처리량 측정 부재, 설정값 기반 추정
- 문서 조건: batch 1, poll 1초, lease 60초, worker 시도 8회, backoff 1 / 2 / 4 / 8 / 16 / 32 / 64초(최대 300초), `S2` 주문 50 TPS
- 산정: 인스턴스당 drain `claim_size ÷ poll = 1 ÷ 1 = 1 event/s`; backoff 합 `1+2+4+8+16+32+64 = 127초` ≈ 2.1분; `S2` 50 TPS의 webhook 도착률이 1/s를 넘으면 재시도 대상 비율만큼 backlog 증가
- 신뢰도: 추정(설정값, mismatch 비율 `가정`); 누락 가정: webhook 도착률, 재시도 대상 비율, 인스턴스 수, 처리 시간 > lease 비율
- 상세: [capacity-claim-register](../capacity-claim-register.md#5-문서별-등록)

## 외부 기준과 격차

- REF-130 AWS: full jitter, idempotent 요청만 재시도, 시도 상한
- REF-127 Google SRE: retry budget, 과부하 응답의 하위 계층 재시도 금지
- 현재: 결정적 `2^attempt` backoff, 최대 8회, 60초 상한, jitter 0, retry budget 계측 0
- 격차: 동시 재시도로 인한 thundering herd, 전체 재시도량 상한 부재
- 목표: full jitter, `retry_budget ≤ 0.1`, webhook p95 ≤60초. EXP-153 p95 50.58초로 경계 근접
- 코드 변경 전 실험: jitter 분포, retry budget 초과율, 1,000건 drain 시간

## 구현과 재측정 (2026-12-05)

- full jitter: `random(0, min(60s, 1s × 2^(attempt-1)))`
- retry budget: `max(1, ceil(claimed × 0.1))`. 초과분은 `defer`로 1초 뒤 재시도, attempts 증가 0
- claim size: 20 → 200
- 2,000/s sink 200 측정: outbox 1,000 전부 DELIVERED, delivery p95 **1.24초**, attempts 0
- 이전 EXP-153 p95 50.58초. 개선 원인은 claim size 200이지 jitter 효과 미해당
- fault sink(첫 1,000 요청 500) end-to-end: outbox 1,000 전부 DELIVERED, retry 1,000, budget defer 900, attempts 0/1/2/3=918/65/16/1, jitter p95 1,332ms, delivery p95 7.72초 (EXP-154)
- 상세: [EXP-154](../../03-experiments/EXP-154-webhook-jitter-and-retry-budget.md)

## 근거 보강

- 주장: webhook 재시도를 full jitter / retry budget 10% / claim size 200으로 전환하고, clean과 fault sink에서 1,000건 전량 전달
- 측정 환경/표본: EXP-154 clean과 fault 각 1회, 2,000/s 60초, 재고 1,000, app 4 CPU / PG 2 CPU / VM 10 vCPU, k6 2 generator, outbox 1,000. fault sink는 첫 1,000 HTTP 요청 500 후 200
- 가정: retry 대상 비율은 `가정`, poll 단위 budget은 전체 시간창 retry 비율과 별개
- 공식/재계산: `outbox_drain_s ≈ pending ÷ (claim_size ÷ poll)` — claim 20 / poll 1초 = 20/s → 1,000건 50초(EXP-153 p95 50.58초), claim 200 = 200/s → 이론 5초 / 실측 p95 1.235초; jitter `random(0, min(60s, 1s×2^(attempt-1)))` → attempt 1 0~1초, attempt 8 0~60초; budget `max(1, ceil(200×0.1)) = 20/poll`
- 신뢰도/한계: clean과 fault 각 n=1, fault attempt는 3까지라 DEAD(8회) end-to-end 미도달. jitter 표본 100건
- 정본: [capacity-model](../capacity-model.md) §12, [external-capacity-review](../external-capacity-review.md) §4.2 / §4.5, [capacity-claim-register](../capacity-claim-register.md) ADR-0032 행

## 검증 상태

- clean sink 전달: `측정`(EXP-154 1회, 2,000/s 60초, outbox 1,000)
- jitter / budget 경로: `측정`(EXP-154 fault sink 1회, jitter 100건, defer 900)
- DEAD 경로: 단위 테스트만, end-to-end 미도달(attempt 3 최대)
- mismatch 비율: `가정`, 용량 산정 입력
- 처리 시간 > lease 비율: `가정`, 중복 claim 전제
- queue 상태 머신: 코드 / 단위 테스트 근거
