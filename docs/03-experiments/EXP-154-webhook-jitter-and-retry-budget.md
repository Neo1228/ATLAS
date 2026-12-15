# EXP-154: webhook jitter와 retry budget

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000 req/s`, VU `preAllocated 300 / max 3,000 (hot-sku default)`, S/P `-`

- 상태: ● 완료, clean delivery와 fault retry end-to-end 측정
- 날짜: 2026-12-05 (fault 측정 2026-12-06)
- 관련: [EXP-153](EXP-153-webhook-delivery-and-batch-2-instance.md), [ADR-0032](../02-decisions/adr/ADR-0032-paypal-webhook-retry-queue.md), [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 2,000 req/s |
| VU/thread | preAllocated 300 / max 3,000 (hot-sku default) |
| duration | 10s warm + 60s |
| dataset | stock 1,000 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | 재측정 가능성/실행 단위 확인 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 목적

- webhook retry의 결정적 backoff를 full jitter로 교체
- retry budget 10%를 코드에 넣고, 초과분을 시도 횟수 증가 없이 다음 window로 이월
- claim size를 20에서 200으로 올려 1,000건 delivery 지연 재측정

## 변경

- `ReservationWebhookScheduler`
  - claim size 기본 200
  - retry budget = `max(1, ceil(claimed × 0.1))`
  - retry delay `random(0, min(60s, 1s × 2^(attempt-1)))`
  - budget 초과 시 `defer`로 1초 뒤 재시도, attempts 증가 0
  - 8회 도달 시 DEAD
- `ReservationWebhookOutboxRepository.defer`
  - `delivery_state='RETRY'`, `next_attempt_at`만 갱신

## 조건

- 2,000/s, 60초, stock 1,000, app 4 CPU, PG 2 CPU, VM 10 vCPU, k6 6GiB, 2 generators
- warmup 100/s×10s; 측정 창은 warmup 종료 뒤 60초
- `CALLBACK_URL=http://webhook-sink/notify`, sink 200. warmup은 callback을 붙이지 않아 outbox와 fault 창 오염 0건
- 측정 창의 outbox 1,000건

## 정의와 산식

- `sink-200`: sink가 전부 200을 반환하는 전달 조건. `sink-500`: 측정 창의 정해진 요청 수까지 500을 반환하는 fault 조건
- retry budget `max(1, ceil(claimed × 0.1))`/poll, claim 200이면 20/poll. claim 1~9는 최소 1이라 budget이 100%
- full jitter `random(0, min(60s, 1s × 2^(attempt-1)))`; 지연은 attempts 1~7에서만 예약되고 attempt 8 실패는 DEAD로 지연 0
- attempts 1~7 지연 상한은 1, 2, 4, 8, 16, 32, 60초(마지막은 64초에 60초 cap)이고 상한 합은 `1+2+4+8+16+32+60=123초`(cap 미적용 지수 합 `127초`)
- jitter 하한 합은 각 0이라 `0초`이고 attempt 8은 DEAD라 지연 미예약
- 완료율 `iterations ÷ 60초`; k6 `testRunSeconds` drain 제외
- 정정 전 표기 `1+2+4+8+16+32+64+128=255초`, `128초`는 8개 설정값 합과 절반 jitter 하한이며 full jitter 전달 지연과 불일치

## 결과

| 항목 | 값 |
| --- | ---: |
| submit completed | 1,970.1/s |
| submit dropped | 1,760 |
| submit p95 / p99 | 486.4 / 1,066.4ms |
| app CPU max | 406% |
| 202 / 409 | 1,000 / 117,242 |
| outbox | 1,000 |
| DELIVERED | 1,000 |
| delivery p50 | 715.41ms |
| delivery p95 | **1,235.43ms** |
| delivery max | 1,682.03ms |
| attempts | 0 |

- EXP-153의 delivery p95 50.58초에서 1.24초로 감소
- 관측 차이는 claim size 20→200으로 설명되지만 full jitter와 claim size를 분리한 2×2 A/B 부재(`가정`). 1,000건을 20건씩 50초에 걸쳐 보내던 경로를 200건 배치
- sink가 전부 200을 반환한 `sink-200` 조건, attempts 0
- submit은 실행 전체 app CPU 406% 포화로 dropped 1,760. 같은 조건의 dropped 0 대조가 없어 submit 독립성은 `가정`

## fault sink end-to-end

- 같은 조건에서 sink가 **측정 창의 첫 1,000 HTTP 요청에 500**을 반환하고 이후 200으로 전환. warmup callback은 제거해 첫 1,000 요청이 모두 측정 outbox가 되게 함
- submit completed 1,999.7/s, dropped 0, p95 0.7ms
- outbox 1,000건 전부 DELIVERED, DEAD 0

| 항목 | 값 |
| --- | ---: |
| attempts 0 / 1 / 2 / 3 | 918 / 65 / 16 / 1 |
| retry log | 1,000 |
| budget 초과 defer log | 900 |
| jitter 표본 / p50 / p95 / max | 100 / 527 / 1,332 / 2,279ms |
| delivery p50 / p95 / max | 2,008.56 / **7,716.96** / 9,927.58ms |

- 첫 1,000 요청이 모두 500이어도 900건은 budget에 걸려 attempts 0으로 이월되고, 다음 poll에서 sink가 200으로 바뀐 뒤 전달. budget 20/poll × 5 poll = 100건만 RETRY로 attempts가 증가
- full jitter 실제 분포는 8~2,279ms. 상한 60초 미도달(attempt ≤2 표본만 존재)
- delivery p95는 clean 1.24초에서 fault 7.72초로 증가. 900건의 1초 defer가 지연을 만든 결과

## DEAD end-to-end

- `STOCK=100`, `WEBHOOK_RETRY_BUDGET_RATIO=1.0`, app 1대 4 CPU, sink가 **첫 2,000 HTTP 요청에 500**. 예산 100/poll이라 defer 없이 모든 실패가 attempts를 증가
- submit completed 1,995.9/s, dropped 0, p95 33.0ms
- 측정 창 outbox 100건 전부 `DEAD`, attempts 8, DELIVERED 0

| 항목 | 값 |
| --- | ---: |
| DEAD / attempts | 100 / 8 |
| retry log / dead log | 700 / 100 |
| jitter 표본 / p50 / p95 / max | 700 / 2,783 / 33,475 / 59,768ms |

- 100건 × 8회 = 800 HTTP 시도. 마지막 jitter 상한 60초에 근접한 59,768ms를 포함해 8회 전이와 SQL `DEAD` 저장을 end-to-end 확인
- sink가 2,000 요청 동안 실패해 800 시도가 모두 실패했고, DEAD 이후에는 재시도 0건

## 기본 budget 0.1 DEAD

- `STOCK=10`, `WEBHOOK_RETRY_BUDGET_RATIO` 미설정(기본 0.1), app 1대 4 CPU, sink 첫 2,000 요청 500
- submit completed 1,999.2/s, dropped 0, p95 1.0ms
- 측정 창 outbox 10건 전부 `DEAD`, attempts 8, DELIVERED 0

| 항목 | 값 |
| --- | ---: |
| DEAD / attempts | 10 / 8 |
| retry log / defer log / dead log | 368 / 298 / 10 |
| jitter 표본 / p50 / p95 / max | 70 / 2,785 / 27,398 / 53,818ms |
| 첫 생성 → 마지막 DEAD `next_attempt_at` | 129.0s |

- budget `max(1, ceil(10×0.1))=1`/poll(claim 10은 최소 1이라 budget 100%); 10건×8회=80회 시도 필요, 298건 defer로 attempts 미소비, 마지막 DEAD까지 129초 소요
- 운영 기본값 DEAD 도달 시간 측정 결과; backlog가 큰 운영 규모 일반화 0건

## 테스트

- `ReservationWebhookSchedulerTest`
  - 성공 시 DELIVERED
  - attempt 1 full jitter가 0~1초 범위
  - 실패 10건, budget 1건에서 1 RETRY, 9 DEFER, attempts 미증가
  - attempt 7 delivery가 8번째 실패하면 `dead=true` RETRY 1건, DEFER와 DELIVERED 0건

## 근거 보강

- 주장/결정: claim size `20→200`으로 clean delivery p95가 `50.58s→1.24s`로 감소. fault sink에서 retry 1,000, defer 900, attempts 분포와 jitter를 end-to-end 확인
- 측정 환경/표본: `2,000/s` 60초, stock 1,000, app 4 CPU, PG 2 CPU, VM 10 vCPU, k6 6GiB 2 generators, outbox 1,000; clean과 fault 각 1회
- 가정/가설: 개선 원인이 full jitter가 아니라 claim size라는 가설 — `1,000 / 20 = 50` poll 대 `1,000 / 200 = 5` poll
- 공식/재계산: p95 `50.58 / 1.235 = 41×`; retry budget `max(1, ceil(200 × 0.1)) = 20`; backoff 상한 `min(60s, 1s × 2^(attempt-1))`을 attempts 1~7에만 적용하고 attempt 8은 DEAD로 지연 0; 상한 합 123초(cap 미적용 127초), 하한 합 0초
- 신뢰도/한계: `sink-200` submit dropped `1,760` / p95 `486.4ms`는 app CPU `406%` 포화 결과; 일반 fault run attempt 3까지, DEAD run 예산 비율 1.0으로 8회 전이 관찰; submit/delivery 독립성과 claim-size 인과는 `가정`
- 참조: [capacity-model](../02-decisions/capacity-model.md) §3 Little's Law, [ADR-0032](../02-decisions/adr/ADR-0032-paypal-webhook-retry-queue.md)

## 한계

- fault run fail window 1,000 요청, DEAD run 예산 비율 1.0·stock 100, 기본 예산 run stock 10의 별도 조건. 100건 규모 기본 예산 DEAD 시간 측정 0건
- claim 200은 worker 1회 polling에서 최대 200 HTTP 순차 처리. fault 시 budget 20건만 retry하고 180건은 defer
- retry budget은 poll 단위. 전체 시간창의 retry 비율을 강제하는 전역 token bucket 미해당
- submit dropped 1,760은 clean delivery 수치와 별개

## 측정하지 않은 조건

- 운영 규모 100건 이상 기본 예산 0.1의 DEAD 도달 시간과 backlog 영향 측정 0건
- claim 200, poll 1초의 앱 CPU, DB pool 영향 비교 측정 0건
- full jitter와 claim size 분리 2×2 A/B 측정 0건
- 전역 시간창 retry budget이 필요할 때의 outbox 시도 집계 미구현

## 검증 상태

- 측정: clean 2,000/s 60초, outbox 1,000, DELIVERED 1,000, delivery p95 1,235.43ms, attempts 0
- 측정: fault sink 500×1,000요청, DELIVERED 1,000 / DEAD 0, attempts 0/1/2/3=918/65/16/1, defer 900, delivery p95 7,716.96ms, jitter p95 1,332ms
- 측정: DEAD sink 500×2,000요청, stock 100, 예산 비율 1.0, DEAD 100건 attempts 8, retry 700, jitter p95 33,475ms, max 59,768ms
- 계산: clean p95 50.58/1.235≈41배, retry budget max(1, ceil(200×0.1))=20, budget 20×5 poll=100 RETRY, jitter 지연 attempts 1~7 상한 합 123초(cap 미적용 127초)·하한 0초, attempt 8 DEAD
- 가정: clean 개선 원인은 jitter가 아니라 claim size 20→200(50 poll→5 poll)
- 측정: 기본 예산 0.1·stock 10에서 DEAD 10건 attempts 8, 첫 생성→마지막 DEAD 129.0초
- 설계상 제외: 운영 100건 이상 규모의 DEAD 도달 시간, DEAD 이후 backlog 영향
