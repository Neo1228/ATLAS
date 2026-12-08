# EXP-153: webhook 지연과 batch 2-instance

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000/s; up to 2,600/s`, VU `preAllocatedVUs 600`, S/P `-`

- 상태: ● 완료, webhook 지연과 2-instance 2·4 CPU 한계 측정
- 날짜: 2026-12-05 (병목 분리 2026-12-06)
- 관련: [#963](https://github.com/Neo1228/ATLAS/issues/963), [EXP-152](EXP-152-hot-sku-resource-webhook-batch.md), [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 2,000/s; up to 2,600/s |
| VU/thread | preAllocatedVUs 600 |
| duration | 10s warm + 60s |
| dataset | stock 1,000 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | Delivery p95 50.58s with one worker |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 목적

- webhook terminal 전환부터 sink 수신까지 실제 지연 분포 측정
- batch status를 앱 2대에서 실행해 CPU 여유와 p95 비교
- `PRE_VUS` 자동 계산식의 채택 여부 판정

## 조건

- 각 실행 2,000/s, 60초, stock 1,000, Redis gate, VM 10 vCPU, k6 6GiB, 2 generators
- warmup 100/s×10s; 측정 창은 warmup 종료 뒤 60초
- webhook: app 1대 4 CPU, `POLL=0`, `PRE_VUS=600`, 200 응답 sink
- batch 2-instance: app 2대 각 2 CPU, `POLL=0`, `PRE_VUS=600`, 100 ID씩 5초 polling
- batch 2-instance 2차: app 2대 각 3 CPU, `PRE_VUS` 미지정, 자동 계산식 검증용
- 병목 분리: app 2대 각 4 CPU, webhook sink 200, 2,000~2,600/s. 2,600/s는 2 generator와 3 generator를 비교

## 실험 설계와 판정

- 완료율 `iterations ÷ 60초`(offered window); k6 `testRunSeconds`는 graceful-stop drain 포함, 완료율 분모 사용 0건
- clean 기준 dropped ≤1%, 5xx 0, submit p95 ≤10ms, p99 ≤1s, invariant true; 마지막 clean 2,600/s 3 generator
- generator 몫 `rate ÷ generators`; 2,600/s 2 generator별 1,300/s, 3 generator별 867/s. 2 generator dropped 75·3 generator dropped 0은 generator 스케줄링 한계로 해석, generator CPU와 generator별 dropped 계측 0건이라 `가정`
- Redis gate command timeout 기본 `PT0.2S`, fail-closed breaker cooldown 2초; 2,610/s부터 `RedisCommandTimeoutException` 출현, 2,700/s 503 10,844건
- 3,000/s 비단조: 202 1,000 + 409 174,928 + dropped 4,075 = 180,003 ≈ offered 180,000; 503 0이나 p95 836.5ms로 clean 기준 미달

## 결과: webhook delivery

| 항목 | 값 |
| --- | ---: |
| submit completed | 1,997.3/s |
| dropped | 132 |
| p95 / p99 | 4.8 / 505.5ms |
| 202 / 409 | 1,000 / 118,870 |
| 측정 창 outbox | 1,000 |
| DELIVERED | 1,000 |
| delivery p50 / p95 | 34.56 / 50.58s |
| delivery max | 52.51s |
| attempts | 0 |

- worker가 1초마다 20건을 claim하므로 1,000건 전달에 약 50초 소요
- outbox 생성부터 sink 수신까지 p95 50.58s. terminal 알림의 실시간 응답 용도에는 부적합
- submit dropped 132와 409 118,870은 webhook pre-admission 수정 이후 gate 거절이 workflow 미생성의 결과

## 결과: batch 2-instance

| 실행 | 앱 구성 | completed | dropped | submit p95 | batch p95 | batch requests | app CPU max |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 단일 | 4 CPU | 1,999.5/s | 0 | 7.46ms | 9.96ms | 134 | 399% |
| 2대 | 각 2 CPU | 1,999.5/s | 0 | 33.0ms | 8.73ms | 142 | 403% 합계 |
| 2대 2차 | 각 3 CPU | 1,933.8/s | 3,726 | 649.9ms | 99.8ms | 142 | 613% 합계 |
| 2대 4 CPU | 각 4 CPU | 1,996.2/s | 0 | 1.9ms | 6.19ms | 148 | 648% 합계 (실행 전체) |
| 2대 4 CPU + webhook 2,000 | 각 4 CPU, sink 200 | 1,999.7/s | 0 | 2.3ms | - | - | 142% 합계 (각 0.71), PG 17% |
| 2대 4 CPU + webhook 2,200 | 각 4 CPU, sink 200 | 2,199.6/s | 0 | 1.8ms | - | - | 123% 합계 (각 0.61), PG 12% |
| 2대 4 CPU + webhook 2,400 | 각 4 CPU, sink 200 | 2,395.6/s | 0 | 2.3ms | - | - | 157% 합계 (각 0.78), PG 13% |
| 2대 4 CPU + webhook 2,600 2gen | 각 4 CPU, sink 200 | 2,598.3/s | 75 | 2.4ms | - | - | 132% 합계 (각 0.66), PG 6% |
| 2대 4 CPU + webhook 2,600 3gen | 각 4 CPU, sink 200 | 2,599.4/s | 0 | 3.7ms | - | - | 154% 합계 (각 0.77), PG 11% |
| 2대 4 CPU + webhook 2,700 3gen | 각 4 CPU, sink 200 | 2,486.3/s | 12,494 | 1,246.8ms | - | - | 698% 합계, PG 32%, 503 10,844 |
| 2대 4 CPU + webhook 2,800 3gen | 각 4 CPU, sink 200 | 1,923.2/s | 50,464 | 3,859.9ms | - | - | 676% 합계, PG 44%, 503 20,649 |
| 2대 4 CPU + webhook 3,000 3gen | 각 4 CPU, sink 200 | 2,921.3/s | 4,075 | 836.5ms | - | - | 654% 합계, PG 22%, 503 0 |
| 2대 4 CPU + webhook 3,000 4gen | 각 4 CPU, sink 200 | 3,000.1/s | 0 | 26.0ms | - | - | 355% 합계, PG 16%, 503 0 |
| 2대 4 CPU + webhook 3,600 3gen | 각 4 CPU, sink 200 | 1,572.9/s | 108,208 | 4,757.2ms | - | - | 714% 합계, PG 44%, 503 48,965 |
| 1대 4 CPU + webhook 2,000 | 4 CPU, sink 200 | 1,999.6/s | 0 | 0.6ms | - | - | 79%, PG 12% |

- 3,000/s 3gen은 dropped 4,075, p95 836.5ms; 4gen은 dropped 0, p95 26.0ms. generator 수에 따라 drop과 p95가 크게 달라짐, 3gen 결과의 앱 한계 단정 0건
- 3,000/s 4gen도 p95 26.0ms로 clean 기준 p95 ≤10ms 미달. 3,600/s 3gen은 app CPU 714%와 503 48,965건으로 붕괴

### Redis gate 경계 (callback 없음)

| offered | completed | dropped | submit p95 | 503 | 판정 |
| ---: | ---: | ---: | ---: | ---: | --- |
| 2,600/s | 2,599.4/s | 0 | 3.7ms | 0 | clean |
| 2,610/s | 2,584.0/s | 998 | 71.1ms | 0 | p95·drop 미달 |
| 2,625/s | 2,606.5/s | 1,047 | 284.2ms | 0 | p95·drop 미달 |
| 2,650/s | 2,636.3/s | 622 | 274.0ms | 0 | p95·drop 미달 |
| 2,700/s | 2,486.3/s | 12,494 | 1,246.8ms | 10,844 | Redis timeout |

- clean 상한 2,600/s, 첫 clean 기준 위반 2,610/s; 2,610~2,650/s는 503 없이 p95·dropped 악화, 2,700/s에서 Redis command timeout과 503 시작
- 2,610~2,650/s callback 없음, 2,700/s는 sink 200 조건

- 2026-12-06 이전 행의 app CPU max는 warmup을 포함한 실행 전체 최대. 신규 행은 측정 창 기준

- 2대 각 2 CPU는 dropped 0을 유지했지만 submit p95가 7.46ms에서 33.0ms로 악화. 앱 CPU 합계 403%로 각 인스턴스 2 CPU 한도에 근접, CPU 여유 0
- 2대 각 3 CPU 2차는 Redis command timeout 4,737건, 503 4,737건으로 오염. 앱 CPU 613%로 VM 10 vCPU 포화
- 2대 각 4 CPU는 dropped 0, submit p95 1.9ms, batch p95 6.19ms. 실행 전체 app CPU 648%는 warmup을 포함한 값이고, 측정 창 최대는 194% 합계(각 0.98 CPU)
- batch endpoint 자체는 2대에서도 p95 8.73ms 유지. 병목은 submit과 gate

## 병목 분리: 2-instance 4 CPU + webhook

- 2,000/s에서 submit p95 2.3ms, dropped 0. 같은 조건 batch-only 1.9ms와 차이 0.4ms
- 2,200/s p95 1.8ms, 2,400/s p95 2.3ms, dropped 0. 2,400/s까지 10ms 목표 안
- 2,600/s 2 generator는 dropped 75, p95 2.4ms, 앱 CPU 최대 132%, PG 최대 6%. 앱과 PG는 포화 아님
- 같은 2,600/s를 3 generator로 나누면 dropped 0, p95 3.7ms. 2 generator의 dropped 75는 앱이 아니라 generator별 1,300/s 스케줄링 한계
- 1대 4 CPU + webhook은 p95 0.6ms. 2대 fan-out이 p95를 1.7ms 올리지만 10ms 목표 안

- clean 상한은 2,600/s; 2,610/s부터 p95·dropped 위반, 2,700/s에서 Redis gate timeout 시작
- 결론: 직전 `1,998.4/s, dropped 40, p95 14.8ms, PG 103%` 행은 **오염 측정**; `34e53c` 실행 중 `KEEP_STACK=1`로 남은 `fa40b0` batch stack과 `7d3161`이 함께 기동. clean 재측정은 dropped 0, p95 2.3ms, PG 17%
- app CPU 648%/591%도 warmup, JIT가 섞인 실행 전체 최대. 측정 창 기준으로는 2대 합계 142~194%
- 이전 표기의 591% 합계(각 2.96 CPU), 648% 합계(각 3.24 CPU), delivery p95 606.25ms는 warmup과 stack 중첩이 섞인 값

### 3부하: submit + webhook + batch

- 2대 각 4 CPU, 2,000/s 60초, sink 200, 별도 poller가 1,000 ID를 5초마다 100개씩 조회
- submit completed 2,000.0/s, dropped 0, p95 5.8ms
- batch poller 15 rounds, 139 requests, p50 2.73ms, p95 8.36ms, max 36.62ms
- outbox 1,000 DELIVERED, delivery p95 923.23ms
- app CPU max 172% 합계, PG max 12%, invariant true

### webhook delivery

| 실행 | outbox | DELIVERED | p50 | p95 | max |
| --- | ---: | ---: | ---: | ---: | ---: |
| 1대 4 CPU, 2,000/s | 1,000 | 1,000 | 556.98ms | 1,001.91ms | 1,105.85ms |
| 2대 4 CPU, 2,000/s | 1,000 | 1,000 | 489.16ms | 971.99ms | 1,040.46ms |
| 2대 4 CPU, 2,200/s | 1,000 | 1,000 | 343.09ms | 570.90ms | 637.14ms |

- 2대 4 CPU에서도 webhook p95는 약 1초. submit p95와 독립이며 sink가 200이면 retry 경로 발생 0건

## PRE_VUS 자동 계산

- polling VU = `ceil(min(stock, rate × interval) / generators) + 100`으로 2,000/s, 5초, 2 generator, stock 1,000에서 600
- 자동 계산식을 기본값으로 쓴 검증 실행은 completed 1,986.7/s, dropped 746, p95 2.8ms. 명시적 600 실행의 dropped 0과 미재현
- no-poll 실행은 이 식의 300 반환, dropped 증가. submit VU는 polling 식과 별개
- 결론: 자동 계산식 미채택, 검증된 `PRE_VUS=600` 명시. 현재 PR #1009 기본값도 600

## 주장과 증거

| 주장 | 증거 | 확신도 |
| --- | --- | --- |
| 예약 webhook delivery p95 | claim 20: 50.58초 / claim 200: 0.97~1.24초; outbox 1,000건 `delivered_at - created_at`(EXP-153·EXP-154) | 상 |
| batch endpoint는 2-instance에서도 p95 10ms 이하 | `batch-poll.json` 142건(2 CPU), 148건(4 CPU) | 상 |
| 2-instance 각 2 CPU는 CPU 여유 증가 0 | app CPU 합계 403%, submit p95 33ms | 중: 1회 |
| 2-instance 4 CPU + webhook은 2,400/s까지 drop 0, p95 ≤2.3ms | clean A/B 2,000, 2,200, 2,400/s | 상: 각 1회 |
| 2,600/s 2 generator dropped 75는 generator 스케줄링 한계 | 3 generator에서 drop 0, p95 3.7ms. generator CPU·generator별 dropped 미계측 | 가정 |
| 3,000/s 4gen도 clean 불가 | 3,000.1/s, dropped 0, p95 26.0ms > 10ms | 상: 1회 |
| 3,000/s 3gen 비단조는 generator 구성 영향 | 3gen p95 836.5ms, drop 4,075; 4gen p95 26.0ms, drop 0 | 중: 각 1회 |
| clean 기준은 dropped ≤1%, 5xx 0, p95 ≤10ms | 2,600/s 3 generator: dropped 0, 503 0, p95 3.7ms | 상: 1회 |
| 2,700~2,800/s 경계는 Redis gate | 2,700, 2,800 `RedisCommandTimeoutException`, 503 10,844, 20,649 | 중: 각 1회 |
| 자동 PRE_VUS 계산식은 아직 기본값으로 부적합 | 검증 실행 dropped 746 | 중: 호스트 변동 포함 |

## 재현

```sh
CALLBACK_URL=http://webhook-sink/notify \
APP_REPLICAS=2 APP_CPUS=4 GENERATORS=3 K6_CPUS=1 \
POLL=0 PRE_VUS=600 MAX_VUS=8000 GATE=redis \
RATES=2600 DURATION=60s STOCK=1000 \
OUT=/tmp/exp153 bash load-tests/run-hot-sku-coordinator.sh
```

- 2,610, 2,625, 2,650/s는 `RATES`만 바꾸고 callback 없이 같은 조건 측정
- `k6-window.txt`: report CPU 측정 창, `docker-stats.log` 전체 사용 0건
- 3부하 batch poller: `python3 load-tests/batch-status-poller.py "$PROJECT" /tmp/exp153/rate-2000 90`
- target warmup 재현: `WARMUP_RATE=1000 WARMUP_DURATION=10s WARMUP_STOCK=20000 WARMUP_SETTLE=1`를 같은 명령에 추가

### warmup 재측정: target rate 실패

- 기존 warmup 100/s×10s를 target의 절반·10초로 올린 조건: 2,000/s에서 warmup 1,000/s×10s, stock 20,000. measured completed 1,427.7/s, dropped 34,338, 503 16,132, p95 2,334.3ms
- 2,600/s에서 warmup 1,300/s×30s, stock 26,000. measured completed 1,058.8/s, dropped 91,053, 503 20,766, p95 7,478.6ms
- warmup workflow pending 0과 idle 10초 후에도 Redis timeout과 503 measured 창 잔존; target warmup이 10k 이상 workflow로 shared stack 포화
- 결론: target-rate warmup 미채택. 기존 100/s×10s는 target의 5%로 JIT가 덜 데워질 수 있으나 measured 창 오염 0건인 유일한 검증 조건

## 한계

- 각 조건 1회 측정, VM 10 vCPU와 단일 호스트 공유
- webhook delivery latency는 worker 1초 poll과 claim 크기에 좌우. sink 응답 지연은 포함하지만 네트워크 RTT 분리는 `설계상 제외`
- 2대 각 3 CPU 실행은 Redis timeout으로 오염돼 용량 근거에서 제외
- 2대 4 CPU + webhook 2,000/s 이전 측정 `34e53c`는 다른 stack과 겹쳐 용량 근거에서 제외
- batch poller의 DB ID 조회 시간은 HTTP latency에서 제외

## 검증 상태

- `측정`: outbox 1,000건 delivery p95 50.58초
- `측정`: `batch-poll.json` 142건(2 CPU), 148건(4 CPU) p95 10 ms 이하
- `측정`: 2대 각 4 CPU completed 1,996.2/s, dropped 0, submit p95 1.9 ms. 실행 전체 app CPU 648%, 측정 창 194%
- `측정`: 2대 각 4 CPU + webhook 2,000/s completed 1,999.7/s, dropped 0, submit p95 2.3 ms, delivery p95 971.99 ms, PG CPU max 17%
- `측정`: 2대 각 4 CPU + webhook 2,400/s completed 2,395.6/s, dropped 0, p95 2.3 ms
- `측정`: 2,600/s 2 generator dropped 75, 3 generator dropped 0, p95 3.7 ms
- `측정`: 2,610/s dropped 998, p95 71.1 ms; 2,625/s dropped 1,047, p95 284.2 ms; 2,650/s dropped 622, p95 274.0 ms
- `측정`: 2,700/s dropped 12,494, 503 10,844, p95 1,246.8 ms; 2,800/s dropped 50,464, 503 20,649, p95 3,859.9 ms
- `측정`: 3,000/s 3gen completed 2,921.3/s, dropped 4,075, p95 836.5 ms; 4gen completed 3,000.1/s, dropped 0, p95 26.0 ms
- `측정`: 3,600/s completed 1,572.9/s, dropped 108,208, p95 4,757.2 ms
- `측정`: 2,000/s 3부하 completed 2,000.0/s, dropped 0, submit p95 5.8 ms, batch p95 8.36 ms, delivery p95 923.23 ms
- `측정`: target warmup 1,000/s, 1,300/s에서 measured 503 16,132, 20,766, 채택 실패
- `계산`: 측정 창 app CPU 합계 142~194%, PG CPU 6~17%
- `계산`: 2대 각 2 CPU app CPU 합계 403%, submit p95 33 ms
- `가정`: 각 조건 1회, VM 10 vCPU / 단일 호스트 공유
- `설계상 제외`: 네트워크 RTT 분리, 2대 각 3 CPU 실행(Redis timeout 오염)

## 측정하지 않은 조건

- `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_COMMAND_TIMEOUT` 민감도 측정 0건, 기본값 `PT0.2S`만 사용
- submit VU와 polling VU 분리 k6 시나리오 부재; `PRE_VUS=600`은 polling 실행 검증값, no-poll submit 자동 계산식 사용 0건
- target-rate warmup은 shared stack 오염으로 채택 실패; 현재 100/s×10s 유지

- 3,000/s 4gen은 1회 관측. 3gen 대비 drop 제거, p95 26ms; generator 수와 부하 집중의 인과 분리는 미완
