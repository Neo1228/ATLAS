# ADR-0129: 예약 생성 202와 workflow polling 계약

- 상태: ✓ 확정 — 기본 async submit
- 날짜: 2026-12-04
- 관련: [#963](https://github.com/Neo1228/ATLAS/issues/963), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md), [ADR-0064](ADR-0064-order-inventory-just-in-time-lease-claims.md), [EXP-148](../../03-experiments/EXP-148-hot-sku-cpu-profile.md)

## 결정

`POST /api/internal/order-inventory/reservations`는 예약 의도를 저장한 뒤 **202 Accepted**와 `PENDING` workflow를 반환한다. 호출자는 `Location` header의 workflow URL을 polling해 `RESERVED`가 될 때까지 기다린다.

- 202 body: `workflowId`, `status=PENDING`, `locations`(아직 원격 예약 전), `replayed`
- 202 `Location`: `/api/internal/order-inventory/reservations/{workflowId}`
- polling: `GET /api/internal/order-inventory/reservations/{workflowId}/status` (header 한 행만 읽는 polling 전용)
- terminal 이후 위치 정보: `GET /api/internal/order-inventory/reservations/{workflowId}`를 한 번만 호출
- idempotent replay: 같은 `Idempotency-Key`는 같은 workflowId 반환. 이미 `RESERVED`면 200/201, 아직 진행 중이면 202
- terminal: `RESERVED`, `FAILED`, `NEEDS_REVIEW`. 호출자는 `RESERVED` 전 결제·매입 시작 금지
- 202는 실패 아님. polling 주기는 1초에서 시작해 최대 5초까지 지수 backoff, 전체 예약 대기 상한은 호출자 SLO에 맞춤
- worker가 `PENDING`을 집어 location 예약 수행. 복구는 기존 `recovery` worker와 `/{workflowId}/reconcile` 사용
- buyer checkout도 `async-submit=true`(기본)면 reservation intent만 commit하고 `RESERVATION_PENDING`으로 반환하고, 원격 fan-out은 recovery worker가 수행하며, `false`면 finalizer가 요청 안에서 동기 실행
- checkout commit 뒤 admission gate를 한 번 적용하고, gate 거절 시 workflow를 `ADMISSION_REJECTED`/`FAILED`로 전환하고 원격 호출 미생성
- finalizer는 `SKIP LOCKED` lease로 checkout을 하나씩 회수하고, terminal이 아닌 workflow는 다음 poll로 이월
- workflow claim, 원격 처리, 보상 전이는 `ReservationWorkflowProcessor`가 맡고, `LocationReservationServiceImpl`은 공개 API facade로 유지
- 호출자의 `X-Reservation-Callback-Url` 제공 시 terminal 상태를 outbox webhook으로 전달하고, callback 부재 시 기존 polling 유지
- callback URL stage 시점 검증: `http`/`https` 한정, user info 금지, `localhost`, `*.localhost`, `*.local`, `*.internal` 이름과 loopback/사설/link-local/multicast/`fc00::/7` 주소의 400 거절
- 공개 IP callback도 allowlist·outbound proxy 없이는 SSRF 잔여 위험. 운영 배포 제한이며 애플리케이션 코드 보장 범위 밖(명시적 잔여 위험)
- outbox `SENDING` lease 회수: worker가 lease 안에 `DELIVERED`/`RETRY`를 쓰지 못한 행의 lease 만료 후 재claim, 전이 UPDATE의 `delivery_state='SENDING'` 조건으로 중복 전이 방지
- idempotency replay의 admission gate 선행: 같은 `Idempotency-Key` 기존 workflow는 gate 재판정 없이 replay 응답, gate는 신규 요청만 판정
- webhook 전송의 `reservationWebhookTaskScheduler`(1 thread) 분리로 느린 callback의 다른 스케줄 작업 지연 방지
- stage는 `next_attempt_at`을 10초 미루고, gate 통과 시 즉시 복원. commit과 gate 사이 worker claim 경합 방지

## 근거

- 동기 201 경로의 p99 장기화: admitted 1,000건의 location 처리와 DB 트랜잭션이 HTTP 응답에 결합. 동기 201과 202 polling의 동일 조건 대조 artifact 0건으로 전환 효과는 `추가 검증`
- EXP-148 clean 2×2 gate 부하(2,000/s offered, 40 threads): 완료 1,928.7/s, dropped 4,026(3.35%), p95 259.6ms, p99 2,061.5ms, 앱 CPU 최대 296.6%, Hikari pending 0, fail_open 0. 완료 ≥1,900/s, dropped ≤1%, p95 ≤300ms, p99 ≤1s 동시 충족 조건은 0건이고 완료와 p95만 충족(`docs/03-experiments/EXP-148-hot-sku-cpu-profile.md:272-284`)
- async submit 202 + polling 경로 자체의 동기 201 대조 처리량, dropped, p95, p99 측정 artifact 0건; 단일 조건 부하 EXP-149(2,000/s offered, 3 CPU 완료 1,550.9/s, p95 1,300.0ms)는 목표 미달이고 동기 A/B 아님; ADR 초안 1,997.7/s, dropped 0, p95 9.96ms, p99 109.2ms(별도 계산 2,061ms), 완료율 99.885%는 실험 문서와 불일치로 폐기, `추가 검증` 유지
- location 직접 예약의 1,000건/40 VUs 1.7초 완료 주장은 대응 artifact 0건으로 `추가 검증`. 느린 지점은 location 자체가 아니라 HTTP와 동기 처리의 결합이라는 가설
- 외부 패턴: transactional outbox, queue-based load leveling. HTTP는 의도 저장만, 원격 처리는 worker 담당

## 대안

| 대안 | 판단 |
| --- | --- |
| 동기 201 유지 | admitted burst의 p99가 길어 기각. 동기 201 p99 정량 대조 artifact 0건 — 추가 검증 |
| virtual threads/pool 증설 | Hikari pending 542, 286/s 붕괴와 bulkhead 1,937/s·p95 618ms는 대응 artifact 0건 — 추가 검증 |
| DB 버킷/샤딩 | location 직접 측정에서 lock wait가 주원인이 아니라는 판단은 대응 artifact 0건 — 추가 검증 |
| Redis 예약 권위 | Redis 유실·fail-open과 정합성 충돌, 미채택 |
| 외부 queue(Kafka 등) | 현재 1,000 admitted burst에는 DB workflow outbox로 충분. 운영 확장 시 별도 결정 |

## 호출자 계약

1. POST 202를 받으면 `Location` 또는 body `workflowId` 저장
2. buyer checkout이 `RESERVATION_PENDING`이면 `GET /{workflowId}/status`의 `/status`를 1초에서 최대 5초 간격으로 polling하고, `PENDING`, `RETRY_PENDING`이면 계속 polling
3. `RESERVED`면 full GET으로 locations를 한 번 읽고 각 location `expiresAt` 안에 다음 업무 시작
4. `FAILED`/`NEEDS_REVIEW`는 terminal 실패 처리, 409 응답과 `lastErrorCode` 기록
5. 네트워크 오류로 POST 응답을 잃으면 **같은 Idempotency-Key와 같은 body**로 재시도
6. 취소는 workflowId로 `POST /{workflowId}/cancel`; 202면 `CANCELLED`까지 같은 polling 적용

## 결과

- 기본값 `atlas.order-inventory-reservation.async-submit=true`
- `201`+즉시 `RESERVED`를 기대하는 기존 내부 호출자는 202 polling으로 전환
- 테스트 profile은 기존 동기 경로 단위시험을 위해 `async-submit=false` 유지

## 백엔드 보강 (2026-12-06)

- callback SSRF: `LocationReservationServiceImpl.validateCallbackUrl`의 stage 시점 scheme, user info, local 이름, loopback, 사설, link-local, multicast, `fc00::/7` 거절. 공개 IP callback도 allowlist와 outbound proxy 없이는 SSRF 잔여 위험, 운영 배포 제한으로 코드 보장 범위 밖
- outbox `SENDING` reclaim: `ReservationWebhookOutboxRepository.claim`의 `PENDING`, `RETRY`, `SENDING` 동시 claim
- `SENDING`은 lease 안에 전이를 쓰지 못한 행, 만료된 `next_attempt_at` 기준 재claim
- `markDelivered`, `markRetry`, `postpone`은 `delivery_state='SENDING'` 조건으로 중복 전이 방지
- lease 산정: claim lease = read timeout × claim size + 10초. 순차 HTTP 최악 시간보다 짧으면 다른 worker의 중복 claim
- idempotency replay: `stage`/`submit`의 admission gate 전 `hasExistingWorkflow` 기존 workflow 조회. 재시도의 gate 판정 409/503 전환 없이 replay 응답
- scheduler isolation: webhook 전송의 `reservationWebhookTaskScheduler`(pool 1) 분리로 느린 callback의 다른 스케줄 작업 지연 방지
- 검증: `ReservationWebhookWorkerTest.claimLeaseCoversSequentialReadTimeouts`, `LocationReservationServiceIntegrationTest.callbackStageReplayBypassesExhaustedGate`, `.expiredSendingWebhookIsReclaimed`, `.callbackUrlRejectsLoopbackAndMetadataAddresses`

## 근거 보강

- 주장: 동기 201 경로의 202 + workflow polling 전환. 202 경로의 처리량·지연 우위는 동일 조건 대조 측정 0건으로 `추가 검증`
- 측정 환경: EXP-148 clean 2×2, 2,000/s offered, 40 threads, 앱 3 CPU/2g, Hikari 10, `GATE=redis RATES=2000 DURATION=60s STOCK=1000`, 단일 app·2×1 CPU generator(`docs/03-experiments/EXP-148-hot-sku-cpu-profile.md:270`)
- 가정/가설: polling 1초 → 최대 5초 지수 backoff는 호출자 계약이며 측정값 아님, 외부 queue 없이 DB workflow outbox로 충분하다는 전제, 1,000 admitted burst 한정
- 공식/재계산: dropped 4,026 ÷ 120,000(2,000/s × 60s) = 3.355% ≈ 3.35%, p99 2,061.5ms는 p99 1s 기준을 1,061.5ms 초과, 완료 1,928.7/s는 1,900/s 기준을 28.7/s 초과. async submit 전환 효과는 대조 artifact 0건으로 계산 제외
- 신뢰도: EXP-148 clean 2×2는 gate 부하 기준선이며 async submit 202 경로 측정 미해당. 단일 호스트 / 3 CPU 상한, 1,000 초과 burst와 다중 인스턴스 fan-out은 설계상 제외, polling 부하 자체는 EXP-149 별도
- 링크: [capacity-model.md](../capacity-model.md) §3, [sizing-envelope.md](../sizing-envelope.md) §3.6, [external-capacity-review.md](../external-capacity-review.md) §3, [capacity-claim-register.md](../capacity-claim-register.md), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md)

## 검증 상태

- 측정: EXP-148 clean 2×2 gate 부하 2,000/s에서 완료 1,928.7/s, dropped 4,026(3.35%), p95 259.6ms, p99 2,061.5ms(`docs/03-experiments/EXP-148-hot-sku-cpu-profile.md:272-284`). 40 vs 200 threads 민감도는 같은 문서 292–300행
- 추가 검증: async submit 202 + polling 경로의 처리량, dropped, p95, p99를 동기 201과 동일 조건에서 측정한 artifact 0건. 1,997.7/s, dropped 0, p95 9.96ms, p99 109.2ms 주장은 폐기
- 출시 gate: 동기 201 대비 async 202+polling 처리량·지연 우위 입증은 `추가 검증`; 단일 조건 EXP-149(2,000/s, 3 CPU, 1,550.9/s, p95 1,300.0ms)는 목표 미달; [EXP-150](../../03-experiments/EXP-150-hot-sku-polling-k6-memory.md), [EXP-151](../../03-experiments/EXP-151-hot-sku-2k-5s-polling-gui.md), [EXP-152](../../03-experiments/EXP-152-hot-sku-resource-webhook-batch.md)도 동기 201 A/B 아님; gate 충족 조건은 동일 조건 동기/async 대조와 harness 기록
- 계산: dropped 4,026 ÷ 120,000(2,000/s × 60s) = 3.355% ≈ 3.35%, p99 2,061.5ms는 p99 1s 기준을 1,061.5ms 초과
- 가정: polling 1초→최대 5초 backoff는 호출자 계약이며 측정값 아님
- 코드: SSRF callback 거절, outbox `SENDING` lease reclaim, gate 이전 idempotency replay, webhook scheduler 분리는 `백엔드 보강` 절과 해당 테스트가 확인
- 설계상 제외: 1,000 초과 burst / 다중 인스턴스 fan-out은 이 결정 범위 밖, polling 부하는 EXP-149 별도
