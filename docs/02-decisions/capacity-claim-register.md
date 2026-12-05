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

`S2`의 50 TPS는 `S1`의 DAU 가정에서 나오지 않는다. `S1`의 0.116 TPS와 50 TPS를 같은 표에서 비교 금지. 50 TPS를 `S1`의 0.02 주문/DAU로 역산하면 DAU 약 216,000,000 필요. 캠페인은 별도 예산.

## 3. 용량 프로필

| ID | 노드·스펙 | 전제 | 측정 여부 |
| --- | --- | --- | --- |
| `P0` | 1 VU, 단일 노드 | 기능·정합성 | 측정 아님 |
| `P1` | app 2 vCPU/2GiB, PG 2 vCPU/2GiB, `max_connections=60`, `shared_buffers=256MB` | ADR-0042 고정 노드, 100 RPS | 측정 |
| `P2` | VM 10 vCPU, app 4 CPU/2GiB, PG 2 CPU/2GiB, location 1 CPU, k6 2 CPU/6GiB, `PRE_VUS=600` | 2,000/s, stock 1,000, 5초 polling | 측정, EXP-152 |
| `P3` | app 2대 각 2 CPU, PG 2 CPU, k6 2 CPU/6GiB | batch 100개/5초, 2-instance | 측정, EXP-153 |
| `P4` | T1 app 2대+PG4, T2 app 4–6대+PG8+replica, T3 app 12+PG16 | sizing-envelope 목표 | 목표, 운영 미검증 |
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
| <a id="exp-044"></a>EXP-044 | flash-sale contention | 2,000/s flash-sale | `P2`/`S3` | 5초 polling, stock 1,000, VU 600, gate 거절 비율 |
| <a id="exp-135"></a>EXP-135 | product search mixed load | 5,000 RPS read | `P2`/`S2` | 1% write 혼합, p95 기준 동시성 |
| <a id="exp-033"></a>EXP-033 | remote capacity matrix | 130 RPS fixed node | `P1`/`S1` | 4 vCPU 공유, Little p99, TPC 하한 |
| <a id="adr-0054"></a>ADR-0054 | flash-sale contention removal | 600–900 TPS single row | `P2`/`S3` | row lock 한계, gate·bucket 후속 |
| <a id="exp-144"></a>EXP-144 | ledger 392k direction | 392k/9.7M data | `P5`/`S4` | RPS 아닌 batch 시간, 서버 4 vCPU/6GiB |
| <a id="exp-133"></a>EXP-133 | seller ledger lock wait | lock 대기 | `P5`/`S4` | 데이터 규모, 배치 시간 |
| <a id="exp-018"></a>EXP-018 | read query performance | 130 RPS read | `P1`/`S1` | 4 vCPU, p95/p99, DB 시간 |
| <a id="adr-0126"></a>ADR-0126 | pgvector rejection | semantic search 거절 | `P0`/`S1` | 운영 용량 주장 없음, 기능·비용 비교 |
| <a id="adr-0123"></a>ADR-0123 | parallel statement query | 4 RPS ledger | `P5`/`S4` | 병렬 쿼리 비용, RPS 아님 |
| <a id="exp-042"></a>EXP-042 | DB concurrency guard | 동시성 guard | `P1`/`S1` | pool·thread 예산, 부하 조건 |
| <a id="exp-021"></a>EXP-021 | inventory lock wait | lock 대기 | `P1`/`S3` | hot row, gate 이전 조건 |
| <a id="adr-0001"></a>ADR-0001 | architecture style | modular monolith | `P4`/`S2` | T1–T3 목표, 운영 검증 아님 |
| <a id="exp-113"></a>EXP-113 | notification delivery | 알림 throughput | `P2`/`S1` | worker drain, outbox 공식 |
| <a id="exp-116"></a>EXP-116 | audit append-only | audit table | `P2`/`S1` | 쓰기 비중, DB 시간 |
| <a id="exp-026"></a>EXP-026 | scheduler multi-instance | expiry sweep | `P1`/`S1` | replica 수, lock 간격 |
| <a id="exp-023"></a>EXP-023 | coupon redemption | coupon capacity | `P2`/`S2` | write 비율, p95 |
| <a id="exp-022"></a>EXP-022 | settlement write cost | write cost | `P5`/`S4` | batch, RPS 아님 |
| <a id="exp-041"></a>EXP-041 | payment FX dependency | 외부 의존 | `P2`/`S2` | 외부 latency, timeout 예산 |
| <a id="exp-019"></a>EXP-019 | inventory batch lock order | batch lock | `P1`/`S3` | batch 크기, lock 순서 |
| <a id="adr-0021"></a>ADR-0021 | product orderability | orderability | `P2`/`S2` | 읽기/쓰기 분리 |
| <a id="exp-051"></a>EXP-051 | login herd connection | login herd | `P2`/`S1` | connection 중첩, p95 |
| <a id="exp-149"></a>EXP-149 | status polling overhead | 2,000/s polling | `P2`/`S3` | polling VU, 3·4 CPU 비교 |
| <a id="exp-015"></a>EXP-015 | catalog listing performance | 100k dataset | `P1`/`S1` | 4 vCPU, single VU, RPS 아님 |
| <a id="adr-0122"></a>ADR-0122 | stock buckets | 1,900/s 시도 | `P2`/`S3` | bucket 기각, gate·DB 한도 |
| <a id="adr-0069"></a>ADR-0069 | naming/runtime config | 100 req/s 배선 | `P0`/`S0` | 배선 확인, 용량 주장 아님 |
| <a id="adr-0037"></a>ADR-0037 | refresh family token | DB QPS 지불 | `P2`/`S1` | 요청률 비례, pool 후속 |
| <a id="adr-0051"></a>ADR-0051 | FX cache single flight | 외부 FX | `P2`/`S2` | single-flight, timeout |
| <a id="adr-0022"></a>ADR-0022 | seller category | RPS 미주장 | `P0`/`S0` | 기능·정합성 |
| <a id="adr-0066"></a>ADR-0066 | redis admission gate | 2,000/s gate | `P2`/`S3` | fail-open, timeout, VU |
| <a id="adr-0099"></a>ADR-0099 | location bulkhead | bulkhead opt-in | `P2`/`S2` | 동시성, timeout |
| <a id="adr-0032"></a>ADR-0032 | paypal webhook retry | retry queue | `P2`/`S2` | queue drain, retry |
| <a id="adr-0048"></a>ADR-0048 | auth attempt throttle | throttle | `P2`/`S1` | 요청률, lock |
| <a id="exp-145"></a>EXP-145 | hot-sku precheck 2k | 2,000/s precheck | `P2`/`S3` | precheck gate, CPU |
| <a id="exp-141"></a>EXP-141 | hot-sku bucket split | bucket | `P2`/`S3` | bucket 기각, gate |
| <a id="exp-058"></a>EXP-058 | order reservation submit capacity | submit capacity | `P2`/`S3` | 202/409, queue |
| <a id="exp-059"></a>EXP-059 | order reservation load | reservation load | `P2`/`S3` | idempotent replay, p99 |
| <a id="exp-056"></a>EXP-056 | reservation recovery capacity | recovery | `P2`/`S3` | worker drain, VU |
| <a id="exp-060"></a>EXP-060 | hot-sku admission gate | gate baseline | `P2`/`S3` | A/A, 383–525/s |
| <a id="exp-061"></a>EXP-061 | event log fanout | event log | `P5`/`S4` | append cost, replay |
| <a id="exp-085"></a>EXP-085 | fault injection repeated | failure matrix | `P2`/`S3` | 7 invariants, RPS 아님 |
| <a id="exp-104"></a>EXP-104 | fault injection closeout | failure matrix | `P2`/`S3` | 7 invariants, RPS 아님 |

## 6. 적용 규칙

- 새 실험은 `S1`–`S4` 중 하나와 `P0`–`P5` 중 하나를 제목 아래에 명시
- 수치가 측정값이면 clean 조건, 반복 수, VM/컨테이너 스펙을 같은 절에 기재
- 수치가 추정이면 `추정`과 입력 가정을 기재
- RPS와 TPS를 같은 표에서 비교할 때는 `S`와 `write 비율`을 동시 기재
- 서버 스펙이 바뀌면 `P` 프로필 ID를 새로 만들고 이전 ID 재사용 금지

## 7. 한계

- `S1`의 DAU, 세션, 요청, 전환율은 가정이며 실제 로그 미해당
- `S2`는 캠페인 예산으로 `S1`의 DAU에서 미파생
- `P2`/`P3`는 단일 호스트 측정이고 T1–T3 운영 미검증
- 41개 문서는 정적 감사로 선별. 이후 새 문서는 6장 규칙으로 추가
