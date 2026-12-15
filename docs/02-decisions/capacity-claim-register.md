# 용량 주장과 프로필 등록부

- 상태: ✓ 감사, 41개 문서 보강
- 날짜: 2026-12-05
- 정본: [capacity-model.md](capacity-model.md), [sizing-envelope.md](sizing-envelope.md)
- 적용: 과거 실험과 ADR의 RPS/TPS/서버 스펙 주장에 시나리오, 공식, 신뢰도 부여

## 1. 왜 필요한가

- 기존 실험은 측정값은 남겼지만 "어떤 사용자 시나리오의 어느 부하 등급인가"부재 문서 다수
- 같은 2,000/s도 5초 polling, stock 1,000, 거절 99% 조건과 순수 읽기 2,000/s는 서로 다른 주장
- 서버 스펙도 `2 vCPU/2GiB` 고정 노드, `VM 10 vCPU/app 4 CPU`, `T2 목표`혼재
- 이 문서는 그 셋을 분리하고, 각 문서가 어떤 프로필을 쓰는지 한 행으로 고정

## 2. 시나리오 세트

| ID | 사용자 시나리오 | 입력 가정 | 파생 부하 | 용도 |
| --- | --- | --- | --- | --- |
| `S1` | 일상 탐색·구매 | DAU 100,000, 세션 2/일, 요청 40/세션, 피크계수 5, 주문 0.02/DAU/일 | 피크 **463 RPS**, 피크 **0.116 TPS** | 읽기 중심 상시 부하 |
| `S2` | 캠페인 | 읽기 5,000 RPS, 주문 50 TPS(1:100), 피크계수 5 | 5,000 RPS, 50 TPS | T2 캠페인 예산 |
| `S3` | flash sale | 2,000/s offered, 60초, stock 1,000, 5초 polling | admitted 1,000 burst, polling VU 1,000 | hot-sku 입장 경로 |
| `S4` | 대량 원장 / 배치 | 392k seller, 9.7M row, 배치 윈도 | RPS 미해당, DB 시간 / lock | 데이터 규모 |
| `S0` | 기능 검증 | 1 VU, 정합성 | 용량 주장 미해당 | 기능·장애 실험 |

`S2`의 50 TPS는 `S1`의 DAU 가정에서 미도출; `S1`의 0.116 TPS와 50 TPS는 같은 표에서 비교 금지; 50 TPS를 `S1`의 0.02 주문/DAU로 역산하면 DAU 약 216,000,000 필요량; 캠페인은 별도 예산

## 3. 용량 프로필

| ID | 노드·스펙 | 전제 | 측정 여부 |
| --- | --- | --- | --- |
| `P0` | 1 VU, 단일 노드 | 기능·정합성 | 측정 아님 |
| `P1` | app 2 vCPU/2GiB, PG 2 vCPU/2GiB, `max_connections=60`, `shared_buffers=256MB` | ADR-0042 고정 노드, 100 RPS | 측정 |
| `P2` | VM 10 vCPU, app 4 CPU/2GiB, PG 2 CPU/2GiB, location 1 CPU, k6 2 CPU/6GiB, `PRE_VUS=600` | 2,000/s, stock 1,000, 5초 polling | 측정, EXP-152 |
| `P3` | app 2대 각 2 CPU, PG 2 CPU, k6 2 CPU/6GiB | batch 100개/5초, 2-instance | 측정, EXP-153 |
| `P4` | T1 app 2대+PG4, T2 app 4–6대+PG8+replica, T3 app 12+PG16 | sizing-envelope 목표 | 목표, 운영 검증 0건 |
| `P5` | 4 vCPU/6GiB, 데이터 규모 392k/9.7M | RPS 아닌 DB 시간·lock | 측정 |

## 4. 공식

- 읽기 RPS: `DAU × 세션/일 × 요청/세션 ÷ 86,400 × 피크계수`
- 주문 TPS: `DAU × 주문/DAU/일 ÷ 86,400 × 피크계수`
- 동시성: `C = λ × L` (Little's law, SLO 백분위 기준)
- 코어: `Cores = λ ÷ (TPC × 목표사용률)`
- k6 polling VU: `ceil(min(stock, rate × interval) ÷ generators) + 100`
- k6 submit VU: 실측 ramp를 포함한 `PRE_VUS=600` (2,000/s, 2 generator)
- DB 연결: `앱 인스턴스 수 × Hikari max + 운영 연결 ≤ max_connections × 0.8`
- outbox drain: `전달 시간 ≈ pending ÷ (claim_size ÷ poll_interval)`
- batch 요청 수: `ceil(workflow 수 ÷ 100)` per polling interval

## 5. 문서별 등록

| ID | 문서 | 주장 | 프로필 | 보강 내용 |
| --- | --- | --- | --- | --- |
| EXP-044 | flash-sale contention | 2,000/s flash-sale | `P2`/`S3` | 5초 polling, stock 1,000, VU 600, gate 거절 비율 |
| EXP-135 | product search mixed load | 5,000 RPS read | `P2`/`S2` | 1% write 혼합, p95 기준 동시성 |
| EXP-033 | remote capacity matrix | 130 RPS fixed node | `P1`/`S1` | 4 vCPU 공유, Little p99, TPC 하한 |
| ADR-0054 | flash-sale contention removal | 600–900 TPS single row | `P2`/`S3` | row lock 한계, gate·bucket 후속 |
| EXP-144 | ledger 392k direction | 392k/9.7M data | `P5`/`S4` | RPS 아닌 batch 시간, 서버 4 vCPU/6GiB |
| EXP-133 | seller ledger lock wait | lock 대기 | `P5`/`S4` | 데이터 규모, 배치 시간 |
| EXP-018 | read query performance | 130 RPS read | `P1`/`S1` | 4 vCPU, p95/p99, DB 시간 |
| ADR-0126 | pgvector rejection | semantic search 거절 | `P0`/`S1` | 운영 용량 주장 없음, 기능·비용 비교 |
| ADR-0123 | parallel statement query | 4 RPS ledger | `P5`/`S4` | 병렬 쿼리 비용, RPS 아님 |
| EXP-042 | DB concurrency guard | 동시성 guard | `P1`/`S1` | pool·thread 예산, 부하 조건 |
| EXP-021 | inventory lock wait | lock 대기 | `P1`/`S3` | hot row, gate 이전 조건 |
| ADR-0001 | architecture style | modular monolith | `P4`/`S2` | T1–T3 목표, 운영 검증 아님 |
| EXP-113 | notification delivery | 알림 throughput | `P2`/`S1` | worker drain, outbox 공식 |
| EXP-116 | audit append-only | audit table | `P2`/`S1` | 쓰기 비중, DB 시간 |
| EXP-026 | scheduler multi-instance | expiry sweep | `P1`/`S1` | replica 수, lock 간격 |
| EXP-023 | coupon redemption | coupon capacity | `P2`/`S2` | write 비율, p95 |
| EXP-022 | settlement write cost | write cost | `P5`/`S4` | batch, RPS 아님 |
| EXP-041 | payment FX dependency | 외부 의존 | `P2`/`S2` | 외부 latency, timeout 예산 |
| EXP-019 | inventory batch lock order | batch lock | `P1`/`S3` | batch 크기, lock 순서 |
| ADR-0021 | product orderability | orderability | `P2`/`S2` | 읽기/쓰기 분리 |
| EXP-051 | login herd connection | login herd | `P2`/`S1` | connection 중첩, p95 |
| EXP-149 | status polling overhead | 2,000/s polling | `P2`/`S3` | polling VU, 3·4 CPU 비교 |
| EXP-015 | catalog listing performance | 100k dataset | `P1`/`S1` | 4 vCPU, single VU, RPS 아님 |
| ADR-0122 | stock buckets | 1,900/s 시도 | `P2`/`S3` | bucket 기각, gate·DB 한도 |
| ADR-0069 | naming/runtime config | 100 req/s 배선 | `P0`/`S0` | 배선 확인, 용량 주장 아님 |
| ADR-0037 | refresh family token | DB QPS 지불 | `P2`/`S1` | 요청률 비례, pool 후속 |
| ADR-0051 | FX cache single flight | 외부 FX | `P2`/`S2` | 중복 호출 합치기(single-flight)와 timeout |
| ADR-0022 | seller category | RPS 미주장 | `P0`/`S0` | 기능·정합성 |
| ADR-0066 | redis admission gate | 2,000/s gate | `P2`/`S3` | fail-open 동작과 timeout, VU 수 |
| ADR-0099 | location bulkhead | bulkhead opt-in | `P2`/`S2` | 동시성, timeout |
| ADR-0032 | paypal webhook retry | retry queue | `P2`/`S2` | queue 소진(drain)과 retry |
| ADR-0048 | auth attempt throttle | throttle | `P2`/`S1` | 요청률, lock |
| EXP-145 | hot-sku precheck 2k | 2,000/s precheck | `P2`/`S3` | precheck gate와 CPU 사용량 |
| EXP-141 | hot-sku bucket split | bucket | `P2`/`S3` | bucket 기각, gate |
| EXP-058 | order reservation submit capacity | submit capacity | `P2`/`S3` | 202/409, queue |
| EXP-059 | order reservation load | reservation load | `P2`/`S3` | 멱등 replay와 p99 |
| EXP-056 | reservation recovery capacity | recovery | `P2`/`S3` | worker의 queue 소진과 VU 수 |
| EXP-060 | hot-sku admission gate | gate baseline | `P2`/`S3` | A/A, 383–525/s |
| EXP-061 | event log fanout | event log | `P5`/`S4` | append 비용과 replay |
| EXP-085 | fault injection repeated | failure matrix | `P2`/`S3` | 7 invariants, RPS 아님 |
| EXP-104 | fault injection closeout | failure matrix | `P2`/`S3` | 7 invariants, RPS 아님 |

## 6. 적용 규칙

- 새 실험은 `S1`–`S4` 중 하나와 `P0`–`P5` 중 하나를 제목 아래에 명시
- 수치가 측정값이면 clean 조건, 반복 수, VM/컨테이너 스펙을 같은 절에 기재
- 수치가 추정이면 `추정`과 입력 가정을 기재
- RPS와 TPS를 같은 표에서 비교할 때는 `S`와 `write 비율`을 동시 기재
- 서버 스펙이 바뀌면 `P` 프로필 ID를 새로 만들고 이전 ID 재사용 금지

## 7. 한계

- `S1`의 DAU, 세션, 요청, 전환율은 가정이며 실제 로그 미해당
- `S2`는 캠페인 예산으로 `S1`의 DAU에서 미파생
- `P2`/`P3`는 단일 호스트 측정이고 T1–T3 운영 검증 0건
- 41개 문서는 정적 감사로 선별. 이후 새 문서는 6장 규칙으로 추가

## 8. 감사 범위

- 전체 Markdown 274개, 실험 140개, ADR 127개 정적 스캔
- RPS/TPS를 명시하고 용량 공식·시나리오 링크가 없는 문서 28개
- RPS는 없지만 pool, bulkhead, webhook, gate 등 서버 스펙 결정이 있는 ADR·실험 13개
- 위 41개만 본문 보강. 이미 [capacity-model](capacity-model.md), [sizing-envelope](sizing-envelope.md), [ADR-0042](adr/ADR-0042-fixed-node-capacity-methodology.md)를 링크한 18개는 제외
- 나머지 문서는 기능, 장애, UI, 빌드 기록이며 RPS/TPS/server capacity claim 미해당
- 열린 PR 0건, 감사 시점 `main` 기준

## 검증 상태

- `측정`: `P1`~`P3`, `P5` 프로필은 실험 측정값에 연결
- `계산`: RPS, TPS, 동시성, 코어, DB 연결 공식 5종
- `가정`: `S1` DAU와 세션, 전환율, `S2` 캠페인 예산
- `설계상 제외`: `P0` 기능 / 정합성, RPS 주장 미해당
- `운영 게이트`: `P4` T1–T3 sizing-envelope, 운영 검증 전 목표

## 9. 2026-12-08 최근 실험 보강

- 감사 대상: 2026-12-07~08 추가 실험 15개
- 정본: [traffic-assumptions-2026-12.md](../03-experiments/traffic-assumptions-2026-12.md)
- 원칙: 기존 수치 변경 0건, S/P와 공식만 추가

| 문서 | S/P | offered / window | 판정 | 공식 |
|---|---|---|---|---|
| EXP-134 | S0/P0 | N=20 events | duplicate 0 vs 5 | `duplicate = effects - unique` |
| EXP-155 | S2/P2 | 20 wf/s × 50s × 3 | lost 0, first-delivery 0 | `K = rate × duration` |
| EXP-156 | S3/P2 | 2,000/s × 60s | 3/4 미달 | `completion = completed/offered` |
| EXP-157 | S3/P2 | 2,000/s × 60s | JFR 분포 | `CPU headroom = 300 - 320.2` |
| EXP-158 auth | S3/P2 | 2,000/s × 60s | 개선 0 | `diff = ON/OFF - 1` |
| EXP-158 priority | S3/P1 | 4/20 VU × 10s | LOW shed 73.0% | `shed_ratio = shed/requests` |
| EXP-159 OpenAI | S0/P0 | 2 calls | 계약/failover 통과 | `failover = 2.565s` |
| EXP-159 global | S3/P2 | 12 VU × 15s | shed 24.6% | `shed_ratio = 3,203/13,035` |
| EXP-160 cell | S2/P2 | 20/s × 20s | A p95 4ms | `offered = 20×20` |
| EXP-161 catalog | S1/P2 | 30/s × 30s | p95 16.3ms | `DB QPS = 30×(1-0.841)` |
| EXP-161 Kafka HA | S0/P0 | 1 event | broker 1대 손실 | `min ISR = 2` |
| EXP-162 Sentinel | S0/P0 | failover 1회 | 역할 전환 | `quorum = 2` |
| EXP-162 capacity | S1/P2 | 30/s model | 산식 검산 | `L = λ×W` |
| EXP-163 Redis app | S3/P2 | 100/s × 60s | closed 92.6% | `availability = admitted/requests` |
| EXP-164 JFR | S3/P2 | 300/s × 60s | drop 0 | `offered = 300×60` |
| EXP-165 cache single-flight | S1/P2 | 30/s × 30s | TTL30 p95 16.4ms | `completion = completed/900` |

- 위 15개는 기능·장애 실험과 read path 실험 혼합; `S0/P0`는 용량 주장 미해당
- 번호 중복 158/159/161/162는 파일 rename 전까지 `traffic-assumptions` 표의 구분자 사용
- 새 실험은 이 표에 행을 추가한 뒤 본문 작성

## 10. 전체 실험 인벤토리

- 2026-12-08 정적 감사 142개 실험의 rate/VU/duration/dataset/S/P를 [traffic-scenario-inventory.md](../03-experiments/traffic-scenario-inventory.md)에 등록
- 원본 감사 JSONL은 로컬 작업 자료로만 두고 저장소에 올리지 않는다. 집계 정본은 [traffic-scenario-inventory.md](../03-experiments/traffic-scenario-inventory.md) 표다.
- VU 산식: `L = rate×p95`, `preAllocatedVUs = ceil(L×1.2)`, `maxVUs = max(pre, ceil(rate×p99))`
- rate는 있으나 VU가 없는 문서 12개를 재측정 우선순위로 등록
- rate와 VU가 모두 없는 문서는 `S0/P0` 기능·장애 검증으로 분류
