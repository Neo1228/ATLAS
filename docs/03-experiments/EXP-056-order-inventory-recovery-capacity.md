# EXP-056: 주문 재고 recovery backlog 처리량

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `1-32 pollers`, S/P `P2/S3`

**상태:**

- 300-workflow historical baseline·최종 1,000-workflow two-location scale matrix 각 1회 실행
- 24개 cell 모두 성공, 운영 SLO 아님
- 이전 one-location 1,000-workflow 실행은 목표 workload보다 가벼워 제외

**날짜:** 2026-11-22, 측정일은 아래 환경 표와 동일

**관련:**

- [ADR-0060](../02-decisions/adr/ADR-0060-order-inventory-reservation-workflow.md), [ADR-0062](../02-decisions/adr/ADR-0062-order-recovery-backlog-observability.md)
- [ADR-0064](../02-decisions/adr/ADR-0064-order-inventory-just-in-time-lease-claims.md), [EXP-058](EXP-058-order-reservation-submit-capacity.md), [EXP-059](EXP-059-order-reservation-load-and-idempotent-replay.md)

## 목적과 방법

- **질문**: 주문 재고 예약 recovery의 durable claim/lease 경로
  - batch size·동시 poller 수 → backlog drain 처리량
- **최종 측정**: PostgreSQL 18.6 Testcontainers에 workflow 1,000개 staging
  - MockWebServer 2개 성공 응답, 전부 `RESERVED` 수렴 시간
- **Timer 범위**: staging·worker 생성 후 시작, drain 과정만 포함
- **matrix**: poller object 1/2/4/8/16/32개 × batch size 25/50/100/250 = 24개 조합
- **poller**: 별도 `LocationReservationScheduler` 객체
  - 공유 자원 1: 같은 JVM, coordinator, MeterRegistry
  - 공유 자원 2: DB connection pool, MockWebServer 2개
- **batch size**: poll 1회 처리 상한, workflow 1개씩 just-in-time claim 후 실행
- **`dueThrough`**: poll 시작 시각 고정, 새 retry의 같은 poll 재선택 방지
- **`poll()`**: backlog 잔존 동안 즉시 반복 호출, production fixed-delay 1초 대기 미적용
- **workflow**: SKU line 3개를 두 location에 분배
  - location별 remote reservation 1회, 총 2,000 remote request
- **유효 조건**: 전 workflow `RESERVED` + remote request 2,000개 관측
- **harness**: 일반 CI 비대상 opt-in 탐색 probe `OrderInventoryRecoveryCapacityProbeTest`, 저장소 미보존
- **재현**: 불가 — 아래 수치는 실행 기록, 현재 저장소 명령으로 재현 불가

- **최종 matrix 실행**: 조합별 1회, 측정 행은 당시 JUnit XML `system-out`
- **폐기 실행**: 첫 two-location 시도는 test worker 메모리 부족 시간 초과
- **표 사용 조건**: MockWebServer request 기록 cell마다 비움
  - just-in-time claim·fixed due cutoff 적용 재실행만
- **300-workflow 표**: 이전 probe revision historical baseline
  - workload와 worker 배치 상이, 직접 개선률 비교 불가
- **exploratory one-location**: 최종 표 제외

## 환경

| 항목 | 측정 환경 |
|---|---|
| 측정일 | 2026-11-22 |
| 호스트 | macOS 27.2, Apple Silicon arm64 |
| 논리 CPU / 메모리 | 11 / 18 GiB |
| JVM | OpenJDK 25.0.5.1 (2026-11-17) |
| Docker | client 29.10.0 / server 29.5.2 |
| DB | PostgreSQL 18.6 Testcontainers, 별도 CPU, 메모리 제한 미설정 |
| 원격 inventory | 같은 테스트 프로세스의 MockWebServer, 성공 응답만 사용 |
| 최종 workload | location 2개, SKU line 3개, backlog 1,000개 |

## 결과

### Historical baseline: workflow 300개

- **historical baseline**: 이전 probe revision, poller 1/2/4 × batch 10/50/100 각 1회
- **호출 방식**: worker 객체 1개의 `poll()`을 여러 thread에서 동시 호출

| 동시 poller 수 | Batch size | Backlog | 경과 시간 (s) | 처리량 (workflow/s) | 최종 상태 |
|---:|---:|---:|---:|---:|---|
| 1 | 10 | 300 | 3.041 | 98.64 | RESERVED 300/300 |
| 1 | 50 | 300 | 3.708 | 80.91 | RESERVED 300/300 |
| 1 | 100 | 300 | 3.134 | 95.73 | RESERVED 300/300 |
| 2 | 10 | 300 | 1.795 | 167.10 | RESERVED 300/300 |
| 2 | 50 | 300 | 1.463 | 205.09 | RESERVED 300/300 |
| 2 | 100 | 300 | 1.930 | 155.44 | RESERVED 300/300 |
| 4 | 10 | 300 | 1.192 | 251.67 | RESERVED 300/300 |
| 4 | 50 | 300 | 1.146 | 261.72 | RESERVED 300/300 |
| 4 | 100 | 300 | 1.186 | 252.89 | RESERVED 300/300 |

### 확장 matrix: workflow 1,000개

| Poller objects | Batch size | Backlog | 경과 시간 (s) | 처리량 (workflow/s) | 최종 상태 |
|---:|---:|---:|---:|---:|---|
| 1 | 25 | 1,000 | 11.097 | 90.11 | RESERVED 1,000/1,000 |
| 1 | 50 | 1,000 | 10.641 | 93.98 | RESERVED 1,000/1,000 |
| 1 | 100 | 1,000 | 10.034 | 99.66 | RESERVED 1,000/1,000 |
| 1 | 250 | 1,000 | 9.648 | 103.64 | RESERVED 1,000/1,000 |
| 2 | 25 | 1,000 | 6.075 | 164.62 | RESERVED 1,000/1,000 |
| 2 | 50 | 1,000 | 6.039 | 165.60 | RESERVED 1,000/1,000 |
| 2 | 100 | 1,000 | 6.185 | 161.69 | RESERVED 1,000/1,000 |
| 2 | 250 | 1,000 | 6.123 | 163.33 | RESERVED 1,000/1,000 |
| 4 | 25 | 1,000 | 3.524 | 283.75 | RESERVED 1,000/1,000 |
| 4 | 50 | 1,000 | 3.532 | 283.13 | RESERVED 1,000/1,000 |
| 4 | 100 | 1,000 | 3.719 | 268.87 | RESERVED 1,000/1,000 |
| 4 | 250 | 1,000 | 3.705 | 269.88 | RESERVED 1,000/1,000 |
| 8 | 25 | 1,000 | 1.820 | 549.45 | RESERVED 1,000/1,000 |
| 8 | 50 | 1,000 | 1.724 | 580.14 | RESERVED 1,000/1,000 |
| 8 | 100 | 1,000 | 1.745 | 572.97 | RESERVED 1,000/1,000 |
| 8 | 250 | 1,000 | 1.804 | 554.47 | RESERVED 1,000/1,000 |
| 16 | 25 | 1,000 | 1.357 | 736.87 | RESERVED 1,000/1,000 |
| 16 | 50 | 1,000 | 1.295 | 772.17 | RESERVED 1,000/1,000 |
| 16 | 100 | 1,000 | 1.309 | 764.18 | RESERVED 1,000/1,000 |
| 16 | 250 | 1,000 | 1.348 | 741.95 | RESERVED 1,000/1,000 |
| 32 | 25 | 1,000 | 1.437 | 695.85 | RESERVED 1,000/1,000 |
| 32 | 50 | 1,000 | 1.290 | 775.00 | RESERVED 1,000/1,000 |
| 32 | 100 | 1,000 | 1.553 | 643.84 | RESERVED 1,000/1,000 |
| 32 | 250 | 1,000 | 1.340 | 746.05 | RESERVED 1,000/1,000 |

- **최고 관측**: poller object 32개·batch 50, 775.00 workflow/s
  - backlog 1,000개 → 1.290초 전부 `RESERVED` 수렴
  - cell마다 remote request 2,000건 확인
- **목표 대비**: 합성 1,000 order/s의 77.5%, 목표 미달
- **batch 순위**: poller 수에 따라 상이, 단일 실행으로 최적값·원인 단정 불가
- **비교 제한**: historical 300-workflow·exploratory one-location은 workload 상이

## 한계와 해석

- **범위**: 단일 JVM poller object 분리, `poll()` tight loop
  - production 1초 fixed delay/dispatch는 `설계상 제외`, 근거는 tight loop matrix와 통합 테스트 15건
  - 별도 application process/host, independent connection pool, replica 간 네트워크는 `설계상 제외`, 근거는 단일 JVM matrix
- **MockWebServer**: 실제 inventory service latency, 장애, quota 미재현
  - 두 location 즉시 성공 경로만, retry/compensation 경로 미포함
- **반복**: 최종 설정별 1회
  - 반복 분포, confidence interval, 개별 workflow p95/p99 미추정
  - 장시간 처리, DB CPU, I/O 포화도 미추정
  - `elapsedSeconds`는 finite backlog drain 시간, 첫 OOM timeout 실행 제외
- **workload**: 1,000개 backlog는 유한 drain workload, 1,000 order/s 지속 유입률 아님
  - 실제 outage backlog recovery·운영 capacity 미증명
- **종속**: 현재 호스트, JVM, Docker, DB 구성
  - 운영 worker 수·batch 기본값 미변경
  - multi-process/replica, 실패 혼합 workload, backlog age, DB 자원 관측이 남은 검증
- **계산**: 처리량 = backlog 1,000(300개 표는 300) / 반올림 전 경과 시간
  - 표 경과 시간 재계산 시 마지막 자리 차이(예: 1,000 ÷ 1.290 = 775.19, 표 775.00)

## 용량 가정

- 프로필: `P2` / `S3` 등록; 실제는 단일 JVM의 poller object 분리, PostgreSQL 18.6 Testcontainers CPU 제한 미설정, backlog 1,000 유한 drain
- 실제 노드: `P2`의 app 4 CPU/2GiB / PG 2 CPU/2GiB / 2,000/s 지속 유입과 불일치; 1,000/s 지속 부하가 아니라 backlog 소진 실험
- 실측: poller 32 / batch 50에서 775.00 workflow/s, 1.290초에 1,000개 전부 RESERVED, cell마다 remote 2,000건
- 산정: 처리량 `1,000 ÷ 1.290 s = 775.19`(표 775.00), 합성 1,000 order/s의 77.5%; 유한 backlog drain 값
- 신뢰도: 측정(24 cell 각 1회); 누락 가정: production 1초 fixed delay / 다중 process/replica / backlog 지속 유입
- 상세: [capacity-claim-register#exp-056](../02-decisions/capacity-claim-register.md#5-문서별-등록)

## 재현

- **재현 불가**: harness `OrderInventoryRecoveryCapacityProbeTest`는 opt-in 탐색 probe, 저장소 제거
  - 측정 행은 당시 JUnit XML `system-out`만, 미보존
- **재측정 조건**: PostgreSQL 18.6 Testcontainers, MockWebServer 2개 즉시 성공, SKU line 3개
  - backlog 1,000개, poller 1/2/4/8/16/32 × batch 25/50/100/250
  - probe 신규 작성 대상
- **남은 회귀**: `LocationReservationServiceIntegrationTest`의 lease·just-in-time claim 검증(2026-11-23 no-cache 15건 통과), 처리량은 `설계상 제외`

## 검증 상태

- `측정`: workflow 1,000개 24 cell matrix, poller 32 / batch 50 775.00 workflow/s
- `계산`: 1,000 ÷ 1.290 s = 775.19, 합성 1,000 order/s의 77.5%
- `가정`: production 1초 fixed delay와 별도 process/replica, 지속 유입은 미적용
- `설계상 제외`: 실제 inventory latency와 quota, retry 경로, MockWebServer 즉시 성공만 사용
- `설계상 제외`: 재측정, harness `OrderInventoryRecoveryCapacityProbeTest` 제거로 현재 명령 재현 불가
