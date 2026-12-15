# EXP-026: 만료 작업 scheduler·다중 context 경합

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `P1/S1`

- 상태: Testcontainers에서 4회 반복, scheduler 설정 변경 부재
- 관련 작업: [Issue #247](https://github.com/Neo1228/ATLAS/issues/247), [ADR-0031](../02-decisions/adr/ADR-0031-bounded-application-scheduler.md), [Issue #95](https://github.com/Neo1228/ATLAS/issues/95), [EXP-024](EXP-024-postgres-contention-observation.md)

## 질문과 범위

- 현재 pool 3이 독립 scheduler task를 동시에 시작하는지, pool 1에서 queued task가 대기하는지 검증
- 두 Spring context의 독립 Hikari pool, 같은 PostgreSQL Seller-SKU counter 동시 만료 경로
- Duplicate state change 부재 확인
- Multi-context 경합은 Admission의 per-Seller-SKU counter 경로만 측정
- Standalone Order와 grouped BuyerCheckout은 기존 단일 context 상태 전이 테스트 범위
- Scheduler pool control: [`SchedulingConcurrencyTest`](../../atlas-application/src/test/java/com/atlas/application/config/SchedulingConcurrencyTest.java)
- Multi-context scenario: [`ScheduledExpiryMultiInstanceIntegrationTest`](../../atlas-application/src/test/java/com/atlas/ScheduledExpiryMultiInstanceIntegrationTest.java)
- [OrderServiceImpl.expireDueOrders](../../atlas-order/src/main/java/com/atlas/order/service/impl/OrderServiceImpl.java): `checkout_id IS NULL` standalone Order만 처리, misleading method name 교정
- [CheckoutPaymentServiceImpl.expireDueCheckouts](../../atlas-order/src/main/java/com/atlas/order/service/impl/CheckoutPaymentServiceImpl.java): `checkout_id IS NOT NULL` BuyerCheckout 대상
- 두 SQL 대상 간 중복 부재

## 환경과 workload

| 항목 | 값 |
|---|---|
| Host | macOS 27.2 arm64, 11 logical CPU, 18 GiB RAM |
| Container | Colima, Docker Engine 29.5.2, 4 CPU, 9.69 GiB RAM |
| Runtime / DB | JDK 25.0.5, PostgreSQL 18.6 Testcontainers |
| Spring contexts | 2, 같은 JVM, 독립 DataSource/Hikari pool, pool max 12 each |
| Repeats | 4, 3 focused runs + final full-suite run |
| Profiles | 10/100/300 due tickets each |
| Observer | `pg_stat_activity` + `pg_blocking_pids`; 100 ms polling |

- 각 profile은 새 Seller/SKU/Campaign과 due ticket rows 생성
- Scheduler는 빈 DB 상태에서 초기 scan 마친 뒤 테스트에서 정지
- 테스트는 실제 `expireDueTickets()` method를 두 context에서 barrier 동시 호출
- Row를 blocker connection이 잠그고, waiter와 invocation 수 관찰 뒤 blocker 해제

## 용량 가정

- 프로필: `P1` / `S1` 등록은 비교용; 실제 조건은 Testcontainers, Colima 4 CPU/9.69 GiB, 같은 JVM Spring context 2개, DataSource/Hikari pool max 12 each, due ticket 10/100/300, observer 100 ms
- 용량 주장 미해당: 문서 자체가 throughput / RPS/TPS / p50/p95 / capacity 결론 부재 명시; 측정 대상은 중복 상태 변경 억제와 lock 직렬화
- 실측: profile 4회 모두 direct waiter 1개, 두 context invocation 모두 blocker 해제 전 완료 0건, 변경 행수 10/100/300 정확; query elapsed 101~112 ms는 observer 100 ms 재조회 간격의 하한
- 산정: 연결 예산 `2 context × 12 = 24 ≤ 60 × 0.8 = 48` 성립; `S1` 463 RPS / 0.116 TPS 미적용, lock 대기 시간은 API latency 아님
- 신뢰도: 측정(중복 억제 / 직렬화, n=4); 누락 가정: 처리량, sweep lag p95, 실제 fixed-delay 주기, 운영 인스턴스 수
- 상세: [capacity-claim-register](../02-decisions/capacity-claim-register.md#5-문서별-등록)

## 재현 방법

```sh
./gradlew --no-daemon :atlas-application:test
--tests com.atlas.application.config.SchedulingConcurrencyTest
--tests com.atlas.ScheduledExpiryMultiInstanceIntegrationTest
```

## 결과

### Scheduler pool control

| Pool size | Blocker release 전 시작 | 최대 동시 작업 시작 지연 sample (ms, 2 runs) |
|---:|---:|---:|---:|
| 1 | 1/3 | 1 | `[0, 505, 505]` , `[0, 500, 500]` |
| 3 | 3/3 | 3 | `[1, 0, 0]` , `[0, 0, 0]` |

- 500 ms는 blocker 관찰용 test synchronization window, 운영 latency 목표나 lag SLO 아님
- 실제 application `taskScheduler`의 pool size 3도 테스트에서 확인

### Multi-context Admission profile

- 단위는 observer가 waiter를 처음 발견한 시점의 `query_start` 경과 시간(ms)
- 각 profile 4회 모두 direct waiter 1개와 `transactionid` event 확인
- 두 context invocation 모두 blocker 해제 전 완료 0건

| Due ticket rows | Query elapsed samples (ms, n=4) | Changed rows | Poll interval |
|---:|---|---:|---:|
| 10 | 103.566 , 107.720 , 111.740 , 104.257 | 4회 모두 10 | 100 ms |
| 100 | 12.391 , 104.070 , 104.856 , 103.610 | 4회 모두 100 | 100 ms |
| 300 | 104.210 , 102.412 , 108.265 , 101.105 | 4회 모두 300 | 100 ms |

- 각 run에서 해당 campaign의 ticket 전부 `EXPIRED`, `checkout_slot_held=false`
- Seller-SKU sequence 값 불변
- Concurrent invocations는 1번만 상태 변경
- 전체 검증: `./gradlew --no-daemon clean check :atlas-application:bootJar` 성공
- 59 test suites 277 tests, failure/error/skip 0

## 해석과 한계

- 100 ms는 observer 재조회 간격
- Waiter가 재조회 직전 발생 시 query-age sample은 100 ms 미만 가능성
- `query_start` 경과값은 lock duration이나 API latency 아님
- `pg_blocking_pids`는 직접 blocker 관계 반환
- 같은 lock queue 후속 waiter의 최초 blocker PID 직접 지시는 보장 부재
- Direct waiter 1개와 두 invocation pending 상태를 함께 기록
- Testcontainers 반복은 local synthetic concurrency test
- Throughput, RPS/TPS, p50/p95, capacity 결론 부재
- Issue #95의 300건 Order median 5.225초와 Admission 20.1 ms는 재사용 fixture 없는 과거 run
- Source revision과 fixture provenance 차이로 직접 비교 대상 아님
- Pool 1/3 비교는 one-shot 작업, 실제 fixed-delay 만료 작업의 운영 측정 아님
- Host/container allocation만 기록, 실제 CPU·memory 사용량은 설계상 제외(host/container allocation만 기록)
- 두 Spring context는 같은 JVM 안, 별도 OS process의 startup/resource isolation은 설계상 제외(같은 JVM 두 context)
- Multi-context Order/BuyerCheckout 중복은 설계상 제외(기존 context integration test와 scope 분리)
- 해당 경로는 기존 context integration test와 scope 분리로만 검증
- 결과로 pool size, fixed-delay interval, lock 결정 미수행

## 외부 참고

- [PostgreSQL `pg_blocking_pids`](https://www.postgresql.org/docs/current/functions-info.html): blocker backend 관측
- [Issue #95](https://github.com/Neo1228/ATLAS/issues/95): 이전 10/100/300-row report-only measurement와 한계

## 보안·소유권 후속

- HMAC signature 비교는 `MessageDigest.isEqual` 사용, timing-sensitive comparison 회피
- `/api/sellers/{sellerId}` 누락 시 purchase target은 fail closed
- Implicit seller 추론이나 수락 금지

## 검증 상태

- `측정`: Testcontainers PostgreSQL, profile별 4회, due ticket 10/100/300, pool 1/3 비교 각 2회
- `측정`: 변경 행수 10/100/300 정확, 두 context invocation 모두 blocker 해제 전 완료 0건
- `계산`: query elapsed 101~112 ms는 observer 100 ms 재조회 간격의 하한
- `설계상 제외`: 실제 CPU / memory 사용량, 별도 OS process isolation, Multi-context Order/BuyerCheckout 중복, throughput / RPS
- `가정`: host/container allocation만 기록, local synthetic concurrency
