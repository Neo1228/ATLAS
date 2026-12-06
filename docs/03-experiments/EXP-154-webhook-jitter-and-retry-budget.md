# EXP-154: webhook jitter와 retry budget

- 상태: ● 완료, clean delivery와 fault retry end-to-end 측정
- 날짜: 2026-12-05 (fault 측정 2026-12-06)
- 관련: [EXP-153](EXP-153-webhook-delivery-and-batch-2-instance.md), [ADR-0032](../02-decisions/adr/ADR-0032-paypal-webhook-retry-queue.md), [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md)

## 목적

- webhook retry의 결정적 backoff를 full jitter로 교체
- retry budget 10%를 코드에 넣고, 초과분을 시도 횟수 증가 없이 다음 window로 이월
- claim size를 20에서 200으로 올려 1,000건 delivery 지연 재측정

## 변경

- `ReservationWebhookWorker`
  - claim size 기본 200
  - retry budget = `max(1, ceil(claimed × 0.1))`
  - retry delay `random(0, min(60s, 1s × 2^(attempt-1)))`
  - budget 초과 시 `defer`로 1초 뒤 재시도, attempts 증가 0
  - 8회 도달 시 DEAD
- `ReservationWebhookOutboxRepository.defer`
  - `delivery_state='RETRY'`, `next_attempt_at`만 갱신

## 조건

- 2,000/s, 60초, stock 1,000, app 4 CPU, PG 2 CPU, VM 10 vCPU, k6 6GiB, 2 generators
- `CALLBACK_URL=http://webhook-sink/notify`, sink 200. warmup은 callback을 붙이지 않아 outbox와 fault 창 오염 0건
- 측정 창의 outbox 1,000건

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
- 원인은 full jitter가 아니라 **claim size 20→200**. 1,000건을 20건씩 50초에 걸쳐 보내던 경로를 200건 배치
- sink가 전부 200을 반환한 clean 조건. attempts 0
- submit은 app CPU 406% 포화로 dropped 1,760. delivery 측정은 submit과 독립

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

## 테스트

- `ReservationWebhookWorkerTest`
  - 성공 시 DELIVERED
  - attempt 1 full jitter가 0~1초 범위
  - 실패 10건, budget 1건에서 1 RETRY, 9 DEFER, attempts 미증가
  - attempt 7 delivery가 8번째 실패하면 `dead=true` RETRY 1건, DEFER와 DELIVERED 0건

## 근거 보강

- 주장/결정: claim size `20→200`으로 clean delivery p95가 `50.58s→1.24s`로 감소. fault sink에서 retry 1,000, defer 900, attempts 분포와 jitter를 end-to-end 확인
- 측정 환경/표본: `2,000/s` 60초, stock 1,000, app 4 CPU, PG 2 CPU, VM 10 vCPU, k6 6GiB 2 generators, outbox 1,000; clean과 fault 각 1회
- 가정/가설: 개선 원인이 full jitter가 아니라 claim size라는 가설 — `1,000 / 20 = 50` poll 대 `1,000 / 200 = 5` poll
- 공식/재계산: p95 `50.58 / 1.235 = 41×`; retry budget `max(1, ceil(200 × 0.1)) = 20`; backoff 상한 `min(60s, 1s × 2^(attempt-1))`
- 신뢰도/한계: clean submit dropped `1,760` / p95 `486.4ms`는 app CPU `406%` 포화 결과로 delivery와 독립. 일반 fault run은 attempt 3까지, DEAD run은 예산 비율 1.0으로 8회 전이를 관찰
- 참조: [capacity-model](../02-decisions/capacity-model.md) §3 Little's Law, [ADR-0032](../02-decisions/adr/ADR-0032-paypal-webhook-retry-queue.md)

## 한계

- fault run은 fail window 1,000 요청, DEAD run은 예산 비율 1.0과 stock 100의 별도 조건. 운영 기본 예산 0.1에서 DEAD까지 걸리는 시간은 미측정
- claim 200은 worker 1회 polling에서 최대 200 HTTP 순차 처리. fault 시 budget 20건만 retry하고 180건은 defer
- retry budget은 poll 단위. 전체 시간창의 retry 비율을 강제하는 전역 token bucket 미해당
- submit dropped 1,760은 clean delivery 수치와 별개

## 다음

1. 운영 기본 예산 0.1에서 DEAD까지 걸리는 시간과 backlog 영향 측정
2. claim 200과 poll 1초에서 앱 CPU·DB pool 영향 비교
3. 전역 retry budget이 필요하면 outbox 시도 집계를 시간창으로 추가

## 검증 상태

- 측정: clean 2,000/s 60초, outbox 1,000, DELIVERED 1,000, delivery p95 1,235.43ms, attempts 0
- 측정: fault sink 500×1,000요청, DELIVERED 1,000 / DEAD 0, attempts 0/1/2/3=918/65/16/1, defer 900, delivery p95 7,716.96ms, jitter p95 1,332ms
- 측정: DEAD sink 500×2,000요청, stock 100, 예산 비율 1.0, DEAD 100건 attempts 8, retry 700, jitter p95 33,475ms, max 59,768ms
- 계산: clean p95 50.58/1.235≈41배, retry budget max(1, ceil(200×0.1))=20, budget 20×5 poll=100 RETRY
- 가정: clean 개선 원인은 jitter가 아니라 claim size 20→200(50 poll→5 poll)
- 설계상 제외: 운영 기본 예산 0.1에서 DEAD 도달 시간, DEAD 이후 backlog 영향
