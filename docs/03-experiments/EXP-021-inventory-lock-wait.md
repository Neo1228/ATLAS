# EXP-021: 재고 lock-wait 관측

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `P1/S3`

**상태:** PostgreSQL Testcontainers lock-wait scenario 검증 완료, application code 변경 0

## 목적과 범위

- 요청 시작 barrier만으로는 PostgreSQL 내부 대기 증명 불가
- 확인 대상: blocker의 `inventory_pool` 행 보유로 인한 selector 대기 여부
  - 대상 query: `reserveAll`의 location-selector `SELECT ... FOR UPDATE OF pool`
  - 확인 수단: DB metadata
- 검증 항목: blocker 해제 후 예약 원자성, capacity 보존
- 소스에서 확인한 대기 지점: [`LocationRepository.select`](../../atlas-inventory/src/main/java/com/atlas/inventory/repository/LocationRepository.java)
  - 옛 이름: `JdbcLocationRepository`
  - 대상 구문: `SELECT ... FOR UPDATE OF pool`
- 호출 순서: `reserveAll`의 seller/location 선택 후 stock mutation 실행
- 테스트: [`InventoryLockWaitIntegrationTest`](../../atlas-application/src/test/java/com/atlas/inventory/InventoryLockWaitIntegrationTest.java)
- 선행 근거: [EXP-019](EXP-019-inventory-batch-lock-order.md)는 요청 시작 barrier만 기록, DB lock wait 미관측

## 환경·데이터·workload

- PostgreSQL 18.6 Testcontainers, 판매자 2곳, SKU 2개, location별 pool capacity 1

### 실행 시나리오

- 별도 backend blocker가 UUID 순서상 두 번째 seller의 pool row를 잠금
- Worker가 `reserveAll`을 시작하고 해당 selector query에서 대기
- Observer는 100 ms 간격으로 최대 15초 `pg_stat_activity`, `pg_blocking_pids`를 조회
- 대기 중 두 pool의 committed counters 변경 0, 해당 Order reservation 0건
- Blocker transaction commit 후 2건 `RESERVED`
- 각 pool 상태: `available=0, reserved=1, claimed=0`
- 실패/timeout 시 blocker rollback/close 우선, worker/executor 제한시간 내 정리

## 결과

- `InventoryLockWaitIntegrationTest`: **1 test, 0 failure, 0 error, 0 skipped**
- 전체 `./gradlew --no-daemon check :atlas-application:bootJar`: **41 suites, 203 tests, 0 failure/error/skip, bootJar 성공**
- 실제 waiter query와 blocker PID 확인, blocker 해제 뒤 batch reservation 및 capacity invariant 통과
- Docker default context, PostgreSQL 18.6, JDK 25.0.5

## 용량 가정

- 프로필: `P1` / `S3`; 등록부 [exp-021](../02-decisions/capacity-claim-register.md#5-문서별-등록)
- 프로필 불일치: Testcontainers 기능 / 정합성 검증 1건, RPS / 대기 시간 측정 0건; `S3`의 2,000/s / stock 1,000과 `P1` 고정 노드 부하 미해당, 실제 조건은 `P0`/`S0`
- 조건: 판매자 2곳, SKU 2개, location별 pool capacity 1, blocker 1개, observer 100 ms 간격 최대 15초, `pg_blocking_pids` 조회
- 산정: 대기 시간 = blocker commit까지의 구간; 본문은 blocker PID와 `available=0, reserved=1, claimed=0`만 기록, 대기 ms 미기록으로 p50 / p95 산정 불가
- 산정 2: 검증 `1 test, 0 failure`, 전체 `41 suites / 203 tests`, blocker 해제 후 2건 `RESERVED`
- 신뢰도: 측정(기능 / 정합성); 빠진 가정: 동시 waiter 수, hot row 경합률, gate 거절 비, 100 ms polling을 service 설정으로 일반화 금지

## 재현 방법

```sh
./gradlew --no-daemon :atlas-application:test --tests com.atlas.inventory.InventoryLockWaitIntegrationTest
```

## 해석과 한계

- 단일 blocker와 한 번의 serial batch lock-wait 관측
- 이 보고서는 TPS/RPS, latency, connection capacity, deadlock rate 측정 0건
- 100ms polling은 이 test의 관측 주기, service setting 미해당
- `pg_blocking_pids` 고빈도 polling은 lock-manager shared state 접근 증가

## 참고 자료

- [PostgreSQL — `pg_blocking_pids`](https://www.postgresql.org/docs/current/functions-info.html): lock 대기 backend의 blocker PID 확인, 고빈도 호출은 lock manager 상태에 영향
- [Shopify Engineering — Inventory reservations](https://shopify.engineering/scaling-inventory-reservations): MySQL 기반 사례, lock ordering·connection visibility 관점만 참고
- DB 설계와 수치: 적용 배제
- [Alibaba Cloud — PostgreSQL dispatch lock conflicts](https://www.alibabacloud.com/blog/postgresql-best-practices-overcoming-ride-hailing-conflicts-arising-in-a-trip-dispatch-system_597194): 다른 도메인의 lock-conflict 사례, synthetic TPS 수치는 본 프로젝트 기준 일반화 배제

## 검증 상태

- `측정`: 단일 blocker와 한 번의 serial batch lock-wait 관측, observer 100 ms 간격
- `계산`: 대기 시간 = blocker commit까지의 구간, 대기 ms 기록 0건으로 p50 / p95 산정 불가
- `설계상 제외`: TPS / RPS, latency, connection capacity, deadlock rate(측정 0건)
- `가정`: 프로필 `P1`/`S3` 불일치, 실제 조건은 `P0`/`S0`
