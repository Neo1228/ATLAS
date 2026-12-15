# EXP-032: application infrastructure / local-cache readiness

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2.78 sessions/s`, VU `VU 미해당: reuses EXP-016`, S/P `-`

**상태:** 기존 측정 재분석 + local PostgreSQL synthetic query probes ,  운영 capacity claim 아님

## 목적

Redis/Caffeine·Hikari pool 변경 전 ATLAS의 scheduler, datasource, observability, local cache 상태 수치 정리. 목표는 새 인프라 도입이 아니라 현재 병목의 증명 여부와 다음 load test gate의 명확화

## 현재 구현 현황

- Repository `application*.yml`에 `spring.datasource.hikari.*` 명시 설정 부재 → **deployment override 부재 조건에서만** Hikari defaults 적용: [HikariCP 공식 설정 문서](https://github.com/brettwooldridge/HikariCP#gear-configuration-knobs-baby)의 `maximumPoolSize` default 10, `connectionTimeout` default 30,000 ms. 실제 deployment env/config은 이 repository 밖(Repository yml 설정 부재만 확인)
- `SchedulingConfiguration`의 일반 scheduler 4 threads와 payment-recovery 전용 scheduler 1 thread. `@Scheduled` worker 5개, admission/order/checkout expiry와 webhook retry는 기본 1초 polling, payment recovery는 초기 지연 뒤 1초 polling. 동시 DB connection 1개씩 가정 보수적 상한 5/10 connections(50%), 실제 동시 점유는 미관측
- Caffeine, `@Cacheable`, `@CacheEvict` 등 application local-cache 구현은 검색상 0건
- Actuator와 Prometheus registry는 이미 의존성 포함. `application-observability.yml`은 management를 localhost:8081에 두고 `health,prometheus`만 노출. [Spring Boot metrics docs](https://docs.spring.io/spring-boot/reference/actuator/metrics.html)의 datasource pool metrics와 Hikari-specific `hikaricp` prefix 문서화. 새 exporter/service 도입 없이 기존 profile로 `hikaricp.connections.active`, `pending`, `max`, `timeout`과 `http.server.requests` 측정

## 기존 load evidence 재사용

[EXP-016](EXP-016-buyer-checkout-comparison.md)의 controlled 3-run 결과:

| Workload | Arrival input | HTTP rate | Checkout TPS | session p95 median | Errors/dropped | Hikari active max | Deadlocks |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| one-seller buyer checkout | 2.78 sessions/s | 11.113 RPS | 2.778 | 47 ms | 0 / 0 | 1 | 0 |
| two-seller buyer checkout | 2.78 sessions/s | 11.115 RPS | 2.779 | 50 ms | 0 / 0 | 1 | 0 |

Runner host 11 logical CPU / 18 GiB, Docker VM 4 CPU / 약 9.7 GiB. 해당 synthetic checkout workload의 120초 test이며 review/wishlist read mix, pool saturation ceiling, production traffic 대표성은 미해당. 도착률 고정 입력으로 throughput ceiling을 찾은 시험도 배제

## Idle-query probes

Disposable PostgreSQL 18.6에서 due backlog 0 상태 구성: 200,000 non-reserved order rows + 2,000 future-reserved orders, 20,000 future `WAITING` admission tickets. 기존 partial indexes와 같은 predicates로 `EXPLAIN (ANALYZE, BUFFERS)` 측정:

| Idle candidate query | Result | Execution time |
| --- | ---: | ---: |
| order expiry, `LIMIT 100` | 0 rows, expiry index scan | 0.038 ms |
| admission expiry, `LIMIT 200` | 0 rows, V1 baseline composite index scan (구 V41) | 0.022 ms |

두 query의 각 1초 실행 가정 시 PostgreSQL server execution time 합 `0.060 ms/s × 86,400 s/day = 5.184 s/day`. SQL execution만 포함, client/connection checkout/network cost 제외. 다른 세 scheduled jobs는 이 probe 미포함. 두 측정만으로 polling 비용의 주요 DB bottleneck 근거는 부족

## Durable resume workflow/cache 경계

- Payment recovery job/lease 상태는 PostgreSQL 저장, worker의 durable due rows claim. `PaymentRecoveryScheduler`의 `atlas.payment.recovery.duration` timer와 outcome counters 기등록
- Admission expiry ticket state도 PostgreSQL source-of-truth. `(expires_at, ticket_id)` progress cursor는 process-local이라 restart 시 초기화, idempotent expiry의 DB due rows 재scan
- Recovery state/lease/결제 상태의 local cache 미저장. Cache 후보는 최종 도메인 전이와 분리된 read-only catalogue projection 한정
- Payment recovery duration/outcome metrics 기존 존재. 이 follow-up은 현재 Prometheus registry로 expiry `duration`, `runs{workflow,outcome}`, `changed{workflow}` metrics 추가. Backlog age와 per-pair failure/query-timeout detail은 설계상 제외(새 monitoring service 도입 배제), 해당 신호용 새 monitoring service 도입 배제

## Local-cache break-even과 no-go

[EXP-031](EXP-031-public-product-existence-check.md)의 `EXISTS` query는 100k product / 500k SKU synthetic DB에서 SQL **0.064 ms / round trip 1회**. SQL server CPU만 계산 시:

- 1,000 cacheable checks/s → 약 `0.064` CPU-seconds/second (= 0.064 core)
- 4,000 checks/s → 약 `0.256` core
- 15,625 checks/s → 약 1 full core (`1 / 0.000064`)

이 산식은 SQL execution only, production DB RTT, ORM/HTTP cost, actual endpoint QPS/hit distribution 미포함. 현재 review/wishlist QPS와 repeated-key hit ratio는 설계상 제외(checkout workload에 read mix 부재). Availability는 `Product.status` 및 `product_channel_availability` 결정, 여러 instance 간 invalidation channel도 부재. 따라서 현재 **Caffeine local cache는 no-go**: 절대 SQL cost는 작고 stale availability/read semantics와 cache invalidation risk 정량화용 workload evidence 부재. 상세 product/price cache는 mutable surface가 더 넓어 보류 유지

**Hikari pool 10 초과 확장과 Redis/Kafka 추가도 no-go**. EXP-016의 11.1 HTTP RPS에 Hikari active max 1이지만 단일 checkout workload는 saturation test 아님. Pending/acquisition latency, p95/p99 under rising load, deployment DB connection headroom은 설계상 제외(운영 환경 접근 밖)

## 다음 도입 gate (새 infra 없이 먼저 측정)

1. Remote checkout capacity matrix 완료 — [EXP-033](EXP-033-remote-capacity-matrix.md)와 raw JSON summaries 참조. 달성 ~130 HTTP RPS에서 Hikari sampled active max 2/10, pending/timeouts 0, top offer의 26/5,338 iterations drop → throughput ceiling 추론과 pool 변경 배제
2. Local-cache 평가에는 hot-key distribution과 request QPS를 갖춘 별도 read-heavy review/wishlist workload 필요. checkout workload로는 cache hit ratio, staleness tolerance, invalidation behavior 확립 불가
3. Pool-change gate: 지속 `hikaricp.connections.pending > 0` 또는 acquire timeout + DB CPU/`max_connections` headroom, Little's Law `required connections ≈ DB arrival rate × connection hold time` 산정. 추정에 최대 5개 동시 scheduled worker 포함, 고정 예약 할당은 배제
4. Local-cache gate: endpoint QPS, hot-key hit ratio, DB RTT, stale-read tolerance 측정, 같은 read workload의 cache on/off 비교. 반복 가능한 p95/connection-pressure 또는 DB CPU 개선과 유효 invalidation semantics 조건에서만 채택
5. Redis/Kafka 도입은 PostgreSQL, 기존 Hikari, 현재 Prometheus exporter 사용 후 입증된 shared-cache/queue 요구 잔존 시에만 검토. remote run에는 해당 evidence 부재

## 재현 SQL

`docs/03-experiments/EXP-032-application-infrastructure-cache-readiness.sql`은 위 idle query cardinality/plan 재현용 disposable PostgreSQL script; 본 측정은 운영 DB가 아닌 disposable PostgreSQL 수행 대상

## 검증 상태

- `측정`: idle query `EXPLAIN (ANALYZE, BUFFERS)` 0.038 ms / 0.022 ms, disposable PostgreSQL 18.6, due backlog 0
- `계산`: `0.060 ms/s × 86,400 s/day = 5.184 s/day`, cache break-even `15,625 checks/s = 1 core`
- `설계상 제외`: 실제 deployment env/config, review/wishlist QPS / repeated-key hit ratio, DB connection headroom, 운영 DB 실행
- `운영 게이트`: pool 확장은 지속 `hikaricp.connections.pending > 0` 또는 acquire timeout, local cache는 cache on/off p95 비교 개선 시
- `가정`: scheduled worker 동시 connection 1개씩, 보수적 상한 5/10 connections
