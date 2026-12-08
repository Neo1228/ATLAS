# EXP-019: Inventory batch lock order 검증

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `2 workers`, S/P `P1/S3`

**상태:** PostgreSQL Testcontainers 검증 기록

## 목적과 범위

서로 다른 Order가 두 Seller-SKU를 반대 입력 순서로 동시에 예약할 때 deadlock 없이
atomic reservation과 inventory conservation을 유지하는지 검증

## 환경·데이터·workload

- Testcontainers PostgreSQL 18.6
- Seller 2명, Seller별 SKU 1개, pool capacity 각 1
- 서로 다른 Order 2개가 같은 두 Seller/SKU를 반대 입력 순서로 동시 예약
- Worker 2개 ,  `CyclicBarrier(2)` 시작 동기화 ,  barrier 10초 / Future 20초 제한
- [테스트 위치](../../atlas-application/src/test/java/com/atlas/inventory/InventoryConcurrencyIntegrationTest.java)

## 결과

| 검증 | 결과 |
|---|---|
| Focused `InventoryConcurrencyIntegrationTest` | 3 tests ,  0 failure ,  0 error ,  0 skipped |
| Batch 결과 | 성공 1건 ,  `INSUFFICIENT_STOCK` 1건 |
| Reservation | 성공 Order 2건 ,  실패 Order 0건 |
| 각 pool | `available=0`, `reserved=1`, `claimed=0` |
| Capacity invariant | `available + reserved + claimed = initialCapacity` 통과 |
| Deadlock/timeout | 미발생 |
| 전체 Gradle `check` + `bootJar` | 성공 / 40 suites / 202 tests / 0 failure/error/skip / 53 tasks |

## 용량 가정

- 프로필: `P1` / `S3`; 등록부 [exp-019](../02-decisions/capacity-claim-register.md#5-문서별-등록)
- 프로필 불일치: Testcontainers 2 worker / pool capacity 1 기능 검증, RPS / lock 대기는 `설계상 제외`(정합성 기능 검증 한정); `S3`의 2,000/s와 `P1` 고정 노드 부하 미해당, 실제 조건은 `P0`/`S0`
- 조건: Seller 2명, SKU 2개, pool capacity 각 1, 서로 다른 Order 2개가 같은 두 Seller/SKU를 반대 입력 순서로 동시 예약, `CyclicBarrier(2)` 10초
- 산정: deadlock / timeout 0건, 성공 1건 + `INSUFFICIENT_STOCK` 1건, capacity invariant `available + reserved + claimed = initialCapacity` 통과
- 산정 2: `pg_locks` 대기 시간, RPS, latency는 `설계상 제외` → lock 순서 비용의 TPS 환산 불가
- 신뢰도: 측정(정합성, 3 tests, 202 tests 전체); 빠진 가정: 동시 order 수, multi-process coordination, 운영 capacity

## 재현 방법

```sh
export JAVA_HOME="$(brew --prefix openjdk@25)/libexec/openjdk.jdk/Contents/Home"
export PATH="$JAVA_HOME/bin:$PATH"
export DOCKER_HOST="$(docker context inspect --format '{{ .Endpoints.docker.Host }}')"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock

./gradlew --no-daemon :atlas-application:test \
  --tests com.atlas.inventory.InventoryConcurrencyIntegrationTest
./gradlew --no-daemon check :atlas-application:bootJar
```

- Runtime: Java 25 ,  Colima Docker context ,  PostgreSQL 18.6
- Test XML: 40 suites / 202 tests / 0 failure / 0 error / 0 skipped
- `bootJar`: 성공

## 해석과 한계

- Barrier는 요청 시작만 동기화. DB 내부 interleaving 보장 아님
- 한정된 Testcontainers 시나리오. Universal deadlock freedom, multi-process coordination, 운영 capacity 증명 아님
- `pg_locks` wait duration, RPS/TPS, latency는 `설계상 제외`(정합성 검증 한정)

## 검증 상태

- `측정`: Seller 2, SKU 2, pool capacity 1, `CyclicBarrier(2)` 10초, deadlock/timeout 0
- `측정`: 전체 Gradle `check` 40 suites, 202 tests, 실패 0
- `계산`: capacity invariant `available + reserved + claimed = initialCapacity` 통과
- `설계상 제외`: RPS, TPS, latency, `pg_locks` 대기 시간, 운영 capacity
- `가정`: 동시 order 수와 multi-process coordination은 이 시나리오 밖
