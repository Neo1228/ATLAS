# EXP-153: webhook 지연과 batch 2-instance

- 상태: ● 완료, webhook 지연과 2-instance 2·4 CPU 한계 측정
- 날짜: 2026-12-05
- 관련: [#963](https://github.com/Neo1228/ATLAS/issues/963), [EXP-152](EXP-152-hot-sku-resource-webhook-batch.md), [ADR-0129](../02-decisions/adr/ADR-0129-async-reservation-202-polling-contract.md)

## 목적

- webhook terminal 전환부터 sink 수신까지 실제 지연 분포 측정
- batch status를 앱 2대에서 실행해 CPU 여유와 p95 비교
- `PRE_VUS` 자동 계산식의 채택 여부 판정

## 조건

- 각 실행 2,000/s, 60초, stock 1,000, Redis gate, VM 10 vCPU, k6 6GiB, 2 generators
- webhook: app 1대 4 CPU, `POLL=0`, `PRE_VUS=600`, 200 응답 sink
- batch 2-instance: app 2대 각 2 CPU, `POLL=0`, `PRE_VUS=600`, 100 ID씩 5초 polling
- batch 2-instance 2차: app 2대 각 3 CPU, `PRE_VUS` 미지정, 자동 계산식 검증용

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
| 2대 4 CPU | 각 4 CPU | 1,996.2/s | 0 | 1.9ms | 6.19ms | 148 | 648% 합계 (각 3.24 CPU) |
| 2대 4 CPU + webhook | 각 4 CPU, sink 200 | 1,998.4/s | 40 | 14.8ms | - | - | 591% 합계 (각 2.96 CPU) |

- 2대 각 2 CPU는 dropped 0을 유지했지만 submit p95가 7.46ms에서 33.0ms로 악화. 앱 CPU 합계 403%로 각 인스턴스 2 CPU 한도에 근접, CPU 여유 0
- 2대 각 3 CPU 2차는 Redis command timeout 4,737건, 503 4,737건으로 오염. 앱 CPU 613%로 VM 10 vCPU 포화
- 2대 각 4 CPU는 dropped 0, submit p95 1.9ms, batch p95 6.19ms; 앱 CPU 합계 648%로 각 인스턴스 4 CPU 중 3.24 CPU 사용. 2대 구성에서 2,000/s와 batch p95 10ms 이하를 함께 만족한 첫 측정
- batch endpoint 자체는 2대에서도 p95 8.73ms 유지. 병목은 submit과 gate

## PRE_VUS 자동 계산

- polling VU = `ceil(min(stock, rate × interval) / generators) + 100`으로 2,000/s, 5초, 2 generator, stock 1,000에서 600
- 자동 계산식을 기본값으로 쓴 검증 실행은 completed 1,986.7/s, dropped 746, p95 2.8ms. 명시적 600 실행의 dropped 0과 미재현
- no-poll 실행은 이 식의 300 반환, dropped 증가. submit VU는 polling 식과 별개
- 결론: 자동 계산식 미채택, 검증된 `PRE_VUS=600` 명시. 현재 PR #1009 기본값도 600

## 주장과 증거

| 주장 | 증거 | 확신도 |
| --- | --- | --- |
| webhook delivery p95는 약 50초 | outbox 1,000건의 `delivered_at - created_at` | 상 |
| batch endpoint는 2-instance에서도 p95 10ms 이하 | `batch-poll.json` 142건(2 CPU), 148건(4 CPU) | 상 |
| 2-instance 각 2 CPU는 CPU 여유 증가 0 | app CPU 합계 403%, submit p95 33ms | 중: 1회 |
| 자동 PRE_VUS 계산식은 아직 기본값으로 부적합 | 검증 실행 dropped 746 | 중: 호스트 변동 포함 |

## 한계

- 각 조건 1회 측정, VM 10 vCPU와 단일 호스트 공유
- webhook delivery latency는 worker 1초 poll과 claim 크기에 좌우. sink 응답 지연은 포함하지만 네트워크 RTT 분리는 `설계상 제외`
- 2대 각 3 CPU 실행은 Redis timeout으로 오염돼 용량 근거에서 제외
- batch poller의 DB ID 조회 시간은 HTTP latency에서 제외

## 검증 상태

- `측정`: outbox 1,000건 delivery p95 50.58초
- `측정`: `batch-poll.json` 142건(2 CPU), 148건(4 CPU) p95 10 ms 이하
- `측정`: 2대 각 4 CPU completed 1,996.2/s, dropped 0, submit p95 1.9 ms, app CPU 합계 648%
- `측정`: 2대 각 4 CPU + webhook completed 1,998.4/s, dropped 40, submit p95 14.8 ms, delivery p95 606.25 ms, PG CPU max 103%
- `계산`: 2대 각 2 CPU app CPU 합계 403%, submit p95 33 ms
- `가정`: 각 조건 1회, VM 10 vCPU / 단일 호스트 공유
- `설계상 제외`: 네트워크 RTT 분리, 2대 각 3 CPU 실행(Redis timeout 오염)

## 다음

1. submit VU와 polling VU를 분리한 k6 시나리오로 자동 계산식 재검증
2. 2-instance 4 CPU + webhook에서 dropped 40의 발생 지점과 PG CPU 103%의 병목 분리
