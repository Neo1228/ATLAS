# EXP-152: hot-sku 자원, webhook, batch

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000 req/s`, VU `preAllocatedVUs 600`, S/P `-`

- 상태: ✓ clean 1회, drop 0
- 날짜: 2026-12-05
- 관련: [#963](https://github.com/Neo1228/ATLAS/issues/963), [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md), [EXP-151](EXP-151-hot-sku-2k-5s-polling-gui.md), [EXP-150](EXP-150-hot-sku-polling-k6-memory.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 2,000 req/s |
| VU/thread | preAllocatedVUs 600 |
| duration | 60s |
| dataset | stock 1,000 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | Single clean run; resource sizing |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 목적

- 2,000/s hot-sku의 `dropped_iterations`를 컨테이너 CPU와 k6 VU 계산으로 제거
- 같은 조건에서 batch status와 webhook 경로 측정
- webhook이 gate 전에 workflow를 저장해 생기는 flash-sale 폭주 수정

## 자원 계산

- admitted burst: stock 1,000이 2,000/s gate에서 약 0.5초 만에 전부 통과
- polling 동시 VU = admitted 수 × poll interval = 1,000 × 5초 = 1,000
- generator 2개 기준 generator당 500 VU가 polling에 필요. 409 처리 여유를 더해 `PRE_VUS=600` 선정
- `PRE_VUS=300`은 dropped 1,165, `PRE_VUS=600`은 dropped 0. 1,310은 초반 burst로 281/s까지 붕괴
- k6 1GiB는 dropped 42,144, p95 2,888ms로 악화. 6GiB에서 정상
- VM 8에서 10 vCPU, app 3에서 4 CPU로 상향. app CPU 피크는 302%로 4 CPU의 75%

| 대상 | 값 | 근거 |
| --- | ---: | --- |
| Colima VM | 10 vCPU | host 11 vCPU, 기존 8 vCPU에서 app·k6 경합 |
| app | 4 CPU / 2GiB | 피크 302%, 메모리 640MiB |
| k6 | 2 CPU / 6GiB, 2 generators | 1GiB에서 dropped 폭증 |
| order PostgreSQL | 2 CPU / 2GiB | 피크 13~83% |
| location | 1 CPU / 1GiB | 피크 29~33% |
| Redis | 1 CPU / 512MiB | 피크 10% 내외 |
| preAllocatedVUs | 600/generator | Little's law 500 + 100 여유 |

## 결과: status polling

조건: 2,000/s, 60초, `POLL=1`, `POLL_INTERVAL_MS=5000`, stock 1,000, app 4 CPU, k6 6GiB, 2 generators, Redis gate, VM 10 vCPU

| 항목 | 값 |
| --- | ---: |
| completed | 1,999.7/s |
| dropped | 0 |
| p50/p95/p99 | 0.4 / 0.9 / 5.1ms |
| 202 / 409 / 503 | 1,000 / 119,003 / 0 |
| admitted / RESERVED | 1,000 / 1,000 |
| app CPU max | 302% |
| PostgreSQL / location CPU max | 13% / 33% |
| Hikari pending max | 0 |
| invariant | true |

## 결과: batch status

- submit은 `POLL=0`, 별도 poller가 5초마다 100개 ID씩 10회 `POST /statuses` 호출
- poller는 order DB에서 terminal workflow ID 조회, DB 조회 시간은 HTTP latency에서 제외
- 15 rounds, 134 batch requests, 1,000개 상태 조회, 전부 HTTP 200
- batch p50 2.57ms, p95 9.96ms, max 105.93ms
- 동시 submit completed 1,999.5/s, dropped 0, p95 7.46ms, p99 100.1ms, 409 119,002, 503 0, invariant true
- app CPU max 399%로 4 CPU 한도에 근접

## 결과: webhook

### 수정 전

- callback이 있으면 `stage()`가 gate 전에 workflow를 저장하고 `admit()`이 뒤에서 거절
- 2,000/s 60초에 iterations 75,660, dropped 44,243, 202 71,953, FAILED 71,054, RESERVED 1,000
- sink는 404 반환, outbox retry만 4,880건 적재
- gate가 거절할 요청까지 DB 행과 outbox를 만든 것이 원인

### 수정

- `stage(idempotencyKey, request, callbackUrl)`에서 callback이 있으면 원격 호출 전에 admission gate 우선 호출
- gate가 거절하면 `409` 반환, workflow 행 미생성
- gate가 허용하면 기존처럼 stage·admit 수행. gate의 idempotency key로 이중 차감 0

### 수정 후

- 2,000/s 60초, sink는 `/notify`에 200 반환
- completed 1,999.4/s, dropped 0, p95 2.2ms, p99 302.0ms
- 202 1,000, 409 119,002, 503 0, FAILED 0, RESERVED 1,000
- 측정 창의 outbox 1,000건 모두 DELIVERED, sink 수신 1,000건
- invariant true

## GUI 캡처

![clean 2,000/s drop 0](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1010/zero-drop.png)

## 주장과 증거

| 주장 | 증거 | 확신도 |
| --- | --- | --- |
| `PRE_VUS=600`, app 4 CPU, VM 10 vCPU에서 2,000/s dropped 0 | k6 summary, harness report, GUI | 상 |
| batch 100개씩 5초 polling은 p95 10ms 이하 | `batch-poll.json`, 134 requests | 상 |
| webhook pre-admission으로 FAILED workflow 0 | workflow-state 집계, outbox 1,000 delivered | 상 |
| 수정 전 webhook이 2,000/s에 부적합 | 71,054 FAILED, dropped 44,243 | 상 |
| 자원 수치가 다른 stock/rate에도 일반화 | 단일 조건 1회 | 하 |

## 근거 보강

- 주장/결정: `PRE_VUS=600`, app 4 CPU, VM 10 vCPU에서 `2,000/s` dropped 0, webhook pre-admission으로 FAILED workflow 0
- 측정 환경/표본: Colima VM 10 vCPU/13GiB, app 4 CPU/2GiB, k6 2 CPU/6GiB 2 generators, PG 2 CPU; status / batch / webhook 각 1회, batch 15 rounds / 134 requests
- 가정/가설: polling 동시 VU = admitted 수 × poll interval, generator당 500 + 100 여유 = 600 이라는 Little's law 가정
- 공식/재계산: `1,000 × 5s = 1,000 VU`, generator당 `1,000 / 2 = 500`, `500 + 100 = 600`; burst `1,000 / 2,000 = 0.5s`; app CPU `302 / 400 = 75.5%`; batch `134 / 15 ≈ 8.9` requests/round
- 신뢰도/한계: 조건별 1회, 다른 stock/rate 일반화 근거 부족, webhook delivery latency 미계측(완료 수만), 첫 sink 404 실행 제외
- 참조: [capacity-model](../02-decisions/capacity-model.md) §3 Little's Law / §5 연결 예산, [capacity-claim-register](../02-decisions/capacity-claim-register.md)

## 한계

- 각 조건 1회 측정, VM 10 vCPU와 단일 호스트 공유
- batch poller의 DB ID 조회 시간은 HTTP latency에서 제외
- webhook sink는 첫 실행에서 404를 반환해 retry 발생, 200 sink 교체 후 측정 창 1,000건 delivery 확인. 첫 sink의 404는 측정 결과에서 제외
- webhook delivery latency는 worker poll 1초와 retry backoff에 좌우, 이번 표에는 완료 수만 기록

## 재현

```sh
colima start --cpu 10 --memory 13
OUT="$(mktemp -d)"
PRE_VUS=600 KEEP_STACK=1 POLL=1 POLL_INTERVAL_MS=5000 MAX_VUS=6000 K6_MEM_LIMIT=6g \
  K6_CPUS=2 APP_CPUS=4 APP_REPLICAS=1 GENERATORS=2 GATE=redis \
  RATES=2000 DURATION=60s STOCK=1000 OUT="$OUT" \
  bash load-tests/run-hot-sku-coordinator.sh
```

- batch는 `POLL=0`으로 submit 실행, 별도 poller의 `POST /statuses` 호출
- webhook은 `CALLBACK_URL=http://webhook-sink/notify`와 200 응답 sink 사용
- 원자료와 k6 summary, JFR은 저장소에 커밋하지 않고 `$OUT`에 보관

## 추가 검증 결과

- webhook delivery latency: EXP-153 claim 20 p95 50.58초, EXP-154 claim 200 p95 1.235초
- batch 2-instance: EXP-153 2대 각 4 CPU batch p95 6.19ms, 148 requests
- PRE_VUS 자동 계산식: EXP-153 검증 dropped 746, 명시적 600 미재현으로 미채택

## 검증 상태

- 측정: `PRE_VUS=600`, app 4 CPU, VM 10 vCPU에서 2,000/s dropped 0, batch 134 requests p95 10ms 이하
- 계산: `1,000 × 5s = 1,000 VU`, generator당 600, 앱 CPU 75.5%, batch 8.9 requests/round
- 가정: 다른 stock/rate 일반화는 단일 조건 1회로 근거 부족
- 설계상 제외: webhook delivery latency는 완료 수만 계측, 첫 sink 404 실행 제외
