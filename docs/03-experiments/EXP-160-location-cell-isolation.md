# EXP-160: inventory-location cell 격리 A/B

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `20 req/s`, VU `VU 미해당: 64 client threads`, S/P `S2/P2`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: 측정 완료, 제한 1건
- 날짜: 2026-12-08
- 관련: [ADR-0142](../02-decisions/adr/ADR-0142-location-cell-isolation.md), [#1111](https://github.com/Neo1228/ATLAS/issues/1111), [#1115](https://github.com/Neo1228/ATLAS/pull/1115)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S2/P2 |
| rate | 20 req/s |
| VU/thread | VU 미해당: 64 client threads |
| duration | 20s |
| dataset | cell 2; PG 2 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | 재측정 가능성/실행 단위 확인 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

cell B 네트워크 단절 중 cell A 호출 지연 변화 여부. per-cell bulkhead(1 permit)와 cell circuit breaker on/off의 cell A 차이

## 조건

- application 1대, order PostgreSQL 1대
- inventory-location cell 2대, 각자 별도 PostgreSQL
- Toxiproxy `location-b-partition`: application -> cell B blackhole, 20초
- 부하: `reservation_load.py`, 20 req/s, 20초, 요청당 A 2 line + B 1 line
- `ATLAS_ORDER_INVENTORY_RESERVATION_ASYNC_SUBMIT=false`: 요청 스레드의 A/B 예약 대기
- per-cell bulkhead: `LOCATION_BULKHEAD_MAX_CONCURRENT_CALLS=1`
- circuit off: `LOCATION_CIRCUIT_ENABLED=false`
- circuit on: `LOCATION_CIRCUIT_ENABLED=true`, threshold 3, open PT60S
- access log: `LOCATION_ACCESSLOG=1`
- control: fault 없음, n=1
- off/on: `location-b-partition`, n=2
- 실행: measure-lock 단독, harness `load-tests/fault-injection/run-fault-injection.sh`

## 결과

cell A `POST /reservations` access log, 단위 ms

| 조건 | n | A 호출 | A p50 | A p95 | A p99 | app p95 |
|---|---:|---:|---:|---:|---:|---:|
| control | 1 | 500 | 3 | 4 | 5 | 22 ms |
| circuit off | 2 | 500/500 | 3 | 4 | 5~6 | 19 ms |
| circuit on | 2 | 500/500 | 3 | 4 | 5~6 | 18~20 ms |

- cell A p95: control 4 ms, off 4 ms, on 4 ms, 악화 0
- cell A status: 매 run 500/500 `201`
- app p95: control 22 ms, off 19 ms, on 18~20 ms, 부하·시점 차이 범위
- convergence: control 0.83 s, off 19.76~19.86 s, on 19.77~19.78 s, cell B blackhole의 workflow 완료 지연
- cell B access log inside fault: off 0/0, on 0/13. 13건은 partition 경계 요청으로 판단, **circuit skip 증거 사용 0**

## 해석

- cell B 장애 중 cell A p95: control 동일. global permit이면 다른 cell permit 소진 가능, 이 조건 A 보호
- circuit on/off A p95·p99 차이 0, circuit on의 cell A 악화 0 범위
- circuit B 호출 skip: 이 실행 미확정. app actuator scrape 빈 결과, partition 중 B access log도 skip 신호 0
- circuit skip: `RemoteLocationClientCellGuardTest` 단위 검증(open 전송 0, cooldown probe)

## 한계

- 단일 호스트, 20 req/s, 20초, n=1(control)·n=2(off/on), 운영 cell 지연 분포 아님
- Toxiproxy blackhole은 B 요청 미전달, B 서버 HTTP 수신 0의 circuit skip 해석 불가
- app p95: harness client latency, A p95: location access log, 서로 다른 표본
- circuit metric scrape: actuator 접근 문제로 빈 결과, 재실행 시 app Prometheus scrape 선검증
- 부하 client B timeout: 400건 중 201 5~6건, 나머지 202 workflow 제출

## 재현

```sh
OUT="$PWD/.local/cell-ab/off2" FAULTS=location-b-partition RUNS=2 RATE=20 DURATION=20 \
FAULT_AT=0 FAULT_FOR=20 CONVERGE_TIMEOUT=90 TAG=exp1111-cell \
LOCATION_ACCESSLOG=1 LOCATION_BULKHEAD_MAX_CONCURRENT_CALLS=1 \
LOCATION_CIRCUIT_ENABLED=false MAILPIT=0 \
load-tests/fault-injection/run-fault-injection.sh

OUT="$PWD/.local/cell-ab/on2" FAULTS=location-b-partition RUNS=2 RATE=20 DURATION=20 \
FAULT_AT=0 FAULT_FOR=20 CONVERGE_TIMEOUT=90 TAG=exp1111-cell \
LOCATION_ACCESSLOG=1 LOCATION_BULKHEAD_MAX_CONCURRENT_CALLS=1 \
LOCATION_CIRCUIT_ENABLED=true LOCATION_CIRCUIT_FAILURE_THRESHOLD=3 \
LOCATION_CIRCUIT_OPEN_DURATION=PT60S MAILPIT=0 \
load-tests/fault-injection/run-fault-injection.sh
```

- 원본 access log: 저장소 밖 보관, Git 제외. 표의 n, 열, 재현 명령은 본문 기록

## 결론

- cell A: cell B blackhole 중 p95 4 ms 유지
- circuit on/off: A p95 악화 0
- circuit 실제 skip·app metric: 후속 actuator scrape 보정 뒤 재확인
