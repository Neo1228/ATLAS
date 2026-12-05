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
- stage는 `next_attempt_at`을 10초 미루고, gate 통과 시 즉시 복원. commit과 gate 사이 worker claim 경합 방지

## 근거

- 동기 201 경로는 admitted 1,000건의 location 처리와 DB 트랜잭션이 HTTP 응답에 묶여 p99 2,061ms
- async submit clean 2×2 2,000/s: 완료 1,997.7/s, dropped 0, p95 9.96ms, p99 109.2ms, 202 1,000, invariant true, nonterminal 0
- location 직접 예약은 1,000건/40 VUs에서 1.7초 완료. 느린 지점은 location 자체가 아니라 HTTP와 동기 처리의 결합
- 외부 패턴: transactional outbox, queue-based load leveling. HTTP는 의도 저장만, 원격 처리는 worker 담당

## 대안

| 대안 | 판단 |
| --- | --- |
| 동기 201 유지 | admitted burst p99가 2초를 넘어 기각 |
| virtual threads/pool 증설 | Hikari pending 542, 286/s로 붕괴. bounded bulkhead도 1,937/s·p95 618ms로 목표 미달 |
| DB 버킷/샤딩 | location 직접 측정에서 lock wait가 주원인이 아니어서 후순위 |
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

## 근거 보강

- 주장: 동기 201 경로를 202 + workflow polling으로 전환, 2,000/s에서 완료 1,997.7/s / 드롭 0 / p99 109.2 ms
- 측정 환경: EXP-148 clean 2×2, 2,000/s offered, 40 threads, 앱 최대 3 CPU, 단일 호스트, admitted 1,000 burst / stock 1,000 / 5초 polling
- 가정/가설: polling 1초 → 최대 5초 지수 backoff는 호출자 계약이며 측정값 아님, 외부 queue 없이 DB workflow outbox로 충분하다는 전제, 1,000 admitted burst 한정
- 공식/재계산: 완료율 1,997.7 ÷ 2,000 = 99.885%(드롭 0과 정합), 동기 201 p99 2,061 ms는 목표 2,000 ms를 61 ms 초과, bulkhead 대안 1,937/s는 p95 618 ms
- 신뢰도: 측정(clean 2×2), 단일 호스트 / 3 CPU 상한, 1,000 초과 burst와 다중 인스턴스 fan-out은 설계상 제외, polling 부하 자체는 EXP-149 별도
- 링크: [capacity-model.md](../capacity-model.md) §3, [sizing-envelope.md](../sizing-envelope.md) §3.6, [external-capacity-review.md](../external-capacity-review.md) §3, [capacity-claim-register.md](../capacity-claim-register.md), [ADR-0060](ADR-0060-order-inventory-reservation-workflow.md)

## 검증 상태

- 측정: EXP-148 clean 2×2, 2,000/s offered, 완료 1,997.7/s, 드롭 0, p99 109.2ms
- 계산: 완료율 99.885%, 동기 201 p99 2,061ms는 목표 2,000ms를 61ms 초과
- 가정: polling 1초→최대 5초 backoff는 호출자 계약이며 측정값 아님
- 설계상 제외: 1,000 초과 burst / 다중 인스턴스 fan-out은 이 결정 범위 밖, polling 부하는 EXP-149 별도
