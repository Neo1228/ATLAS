# ATLAS 산정 기준 (Sizing Envelope)

외부 사례를 **그대로 목표로 삼지 않고** ATLAS가 실제로 감당할 부하를 자체 기준으로 정의하는 문서. 외부 수치는 "우리가 어디에 있는지"를 가늠할 참조점일 뿐, ATLAS 목표치는 아래 Tier 기준

## 1. 왜 자체 기준이 필요한가

알리바바 Double 11 2020 피크 **583,000 transactions/s** 기록. 초당 주문 58만 건 상당, 단일 PostgreSQL로 불가(샤딩, 전용 캐시, 전용 큐, 전용 검색 계층 전제). ATLAS는 modular monolith 1개 + PostgreSQL 1개로 시작했으므로 같은 숫자를 목표로 잡으면 설계가 아닌 모방

반대로 "로컬에서 130 RPS"를 용량으로 부르면 과소평가. 그 130 RPS는 2 vCPU 컨테이너에서 **PostgreSQL이 이미 2코어를 전부 쓰던** 상태(EXP-035)

따라서 ATLAS는 **부하 등급(Tier)**을 먼저 정하고 등급별 요구 자원 계산

## 2. 부하 등급

| Tier | 의미 | 피크 주문 TPS | 피크 읽기 RPS | 전제 인프라 |
| --- | --- | ---: | ---: | --- |
| **T0 로컬 검증** | 개발, 회귀 확인 | < 1 | < 50 | 단일 노드, 2 vCPU |
| **T1 초기 상용** | 소규모 셀러 마켓 | 5 | 500 | 앱 2대 + PG 1대(4 vCPU) + pooler |
| **T2 성장** | 카테고리 확장, 프로모션 | 50 | 5,000 | 앱 4–6대 + PG 8 vCPU + read replica + Redis |
| **T3 피크 이벤트** | 타임세일, 한정 판매 | 300 | 30,000 | 앱 오토스케일 + PG 16 vCPU + replica 2 + Redis cluster |
| **T4 참조 상한** | 업계 최상위(모방 대상 아님) | 583,000 | 수백만 | 샤딩, 전용 계층 |

T4는 알리바바 수치를 **경계 표시**로만 사용. ATLAS 로드맵 목표는 **T2 → T3**

## 3. 산정식 (ATLAS 파라미터)

### 3.1 트래픽

```text
읽기 RPS_peak  = DAU × 세션/일 × 요청/세션 ÷ 86,400 × 피크계수
주문 TPS_peak  = DAU × 주문/일 ÷ 86,400 × 피크계수
```

ATLAS 가정(명시적, 측정 아님):

| 파라미터 | 값 | 근거 |
| --- | --- | --- |
| 세션/일 | 2 | 재방문 탐색 패턴 가정 |
| 요청/세션 | 40 | 목록 6 + 상세, 장바구니, 주문 흐름 |
| 피크계수 | 5 | 업무 시간 집중 가정. 이벤트 오픈은 별도 |
| 주문/DAU/일 | 0.02 | 50명 중 1명 구매 가정 |

### 3.2 동시성 (Little's Law)

```text
동시 요청 C = RPS_peak × 지연 p99
```

EXP-035 실측 대입. 읽기 경로 p99는 부하에 따라 크게 변하므로 **등급별 상이 값** 사용

| Tier | RPS_peak | p99 (측정/가정) | 필요 동시성 |
| --- | ---: | ---: | ---: |
| T1 | 500 | 0.15 s | 75 |
| T2 | 5,000 | 0.12 s | 600 |
| T3 | 30,000 | 0.10 s | 3,000 |

### 3.3 코어 산정

```text
필요 코어 = RPS_peak ÷ (TPC × 목표사용률)
```

`TPC`(코어당 처리량)는 **ATLAS 실측**에서만 산출. EXP-035에서 2 vCPU 앱이 10 it/s(=60 RPS)를 0.1% 드롭으로 처리, 당시 앱 CPU 평균 26%. 보수적 적용:

```text
TPC_ATLAS ≥ 60 ÷ (2 × 0.26) ≈ 115 RPS/core   (하한, 캐시 없는 상태)
```

이 값은 **DB 비병목 시** 애플리케이션 처리량. 실제 T2/T3에서는 DB가 먼저 포화되므로 앱 코어보다 DB 용량이 결정 변수

### 3.4 DB 연결 예산

```text
필요 연결 = 앱 인스턴스 수 × Hikari max
DB 상한    = max_connections × 0.8   (운영·백업·모니터링 여유)
pooler 사용 시: 앱 연결 ≠ DB 연결
```

AWS RDS `db.r7g.large`(2 vCPU/16 GiB)의 기본 `max_connections`는 메모리 기반 약 **400** 수준. 그러나 vCPU당 동시 실행 가능 작업은 훨씬 소수. PgBouncer 실측(jadhav.dev)은 **128 연결**로 210K queries/s까지 도달했지만 당시 PostgreSQL CPU 97%. 즉 **연결 수 증가 ≠ 처리량 증가**

ATLAS 기준:

| Tier | 앱 인스턴스 | Hikari/인스턴스 | 필요 DB 연결 | pooler |
| --- | ---: | ---: | ---: | --- |
| T1 | 2 | 10 | 20 | 불필요 |
| T2 | 6 | 10 | 60 | 권장 (transaction mode, 아래 전제 3개) |
| T3 | 오토스케일 12 | 10 | 120 | 필수 |

T3에서 pooler 없이 120 연결 유지 시 PostgreSQL은 연결 관리에 CPU 사용, 실제 쿼리 처리량 불변. PgBouncer 사용 시 DB 쪽 실제 연결을 **32–48**로 고정 가능

transaction mode 전제([EXP-118](../03-experiments/EXP-118-multi-instance-assumption-audit.md) H5, [ADR-0107](adr/ADR-0107-multi-instance-shared-state-guards.md)). transaction pooling은 서버 연결을 transaction 동안만 고정. ATLAS가 연결에 기대는 세 항목을 PgBouncer 1.24.1(`pool_mode=transaction`) 뒤에서 확인

1. **session advisory lock.** 운영 코드의 session 범위 advisory lock은 만료 sweep 잠금 1곳뿐, 락 연결의 transaction 안에서 잡는 transaction 범위 lock으로 전환. session lock은 PgBouncer 뒤에서 상호 배제 상실 또는 sweep 정지와 서버 연결 lock 잔존
2. **시작 매개변수.** 기본 `ATLAS_DB_URL`은 `options=-c statement_timeout=...`로 시간 제한 세 개 적용. PgBouncer는 이 연결을 `unsupported startup parameter in options: statement_timeout`으로 거절. `track_extra_parameters`에 세 이름을 넣으면 연결은 성립하지만 세 값 모두 `SHOW` 0(미적용). DB 역할에 둔 값(`ALTER ROLE atlas IN DATABASE atlas SET statement_timeout = '30s'` 등)은 `options` 없는 연결에서 PgBouncer 뒤에서도 30s, 5s, 1min으로 적용. pooler 도입 시 URL에서 `options`를 빼고 역할 설정으로 이전한 뒤 `SHOW`로 확인. `ignore_startup_parameters=options`는 PgBouncer 문서대로 `options` 안의 모르는 매개변수를 무시하므로 역시 시간 제한 누락(`설계상 제외`, pooler 구성 미적용)
3. **prepared statement.** PgJDBC는 같은 문장 5회째부터 이름 있는 서버 prepared statement 사용. `max_prepared_statements=0`이면 `prepared statement "S_1" does not exist`(SQLSTATE 26000)로 실패, 200(문서 기본값)이면 오류 부재. 0으로 두는 PgBouncer라면 JDBC `prepareThreshold=0` 사용

### 3.5 캐시 계층

캐시는 **읽기 RPS × DB 비중**으로 판단

```text
캐시 필요 조건 = (읽기 RPS_peak × DB 조회 비중 × 평균 DB 시간) > DB 코어 여유
```

EXP-035 실측에서 100k 상품 기준 읽기 1건이 PostgreSQL CPU를 약 **0.33 ms** 사용(단일 노드 20 it/s=120 RPS에서 PG 2코어 100% 근사). T2의 5,000 RPS를 캐시 없이 처리하면 **1,650 ms CPU/초 ≈ 1.65 코어**가 목록 조회에만 필요. 여기에 상세, 주문까지 더하면 8 vCPU로 부족

ATLAS 기준:

| Tier | 캐시 | 근거 |
| --- | --- | --- |
| T1 | 미사용 | DB 여유 충분 |
| T2 | 목록 첫 페이지 + 상세 (TTL 짧게) | 위 계산상 DB 코어 부족 |
| T3 | 위 + 카테고리, 가격 필터 결과 | 읽기 폭증 |

**중요:** 캐시에는 정합성 계약 필요. ATLAS는 재고, 주문, 결제 무캐시. 캐시 대상은 **상품 목록/상세의 표시용 데이터**로 한정, TTL, 무효화 규칙 문서화

### 3.6 thread와 connection 예산

```text
필요 동시 요청 ≈ RPS_peak × p99_latency
threads.max ≥ 필요 동시 요청을 정상 경로와 overload 경로로 분리해 판단
Hikari max × 앱 인스턴스 수 ≤ max_connections × 0.8
```

현재 compose hot-SKU 측정 구성은 PostgreSQL `max_connections`를 별도로 올리지 않아 이미지 기본 **100**, 앱 Hikari `maximum-pool-size` **10**, 앱 최대 3대. 앱 3대 기준 필요 연결 30 ≤ 100 × 0.8 = 80으로 예산 안. pooler는 이 구성에서 불필요, 앱 4대 이상이나 pool 상향 시 재계산

thread 산정은 Little's law. EXP-148 clean 2×2(2,000/s)에서 40 threads는 완료 1,928.7/s, p95 259.6ms, p99 2,061.5ms, 앱 CPU 최대 296.6%, 200 threads는 완료 1,894.3/s, p95 202.1ms, p99 2,275.0ms, 앱 CPU 최대 254.3%. 두 조건 모두 Hikari pending 0, fail_open 0

- p95 기준 필요 동시 요청 `1,928.7 × 0.2596 ≈ 501`, 실제 40 threads의 p95 259.6ms 달성, p95는 thread 수가 아니라 앱 CPU와 gate 경로의 공동 결정이므로 단순 곱셈의 thread 산정 금지
- p99 기준 `1,928.7 × 2.0615 ≈ 3,976`은 현재 3 CPU 앱이 만들지 못하는 동시성. p99 1s를 thread 상향으로 맞추지 않고 overload에서 거절과 backpressure로 대기 시간을 제한
- thread 200은 p95와 CPU를 낮추지만 완료, dropped, p99가 40보다 열세. throughput과 tail 기준 동시 미충족, 현재 `threads.max=40` 유지
- 2026-12-03 100 threads 붕괴는 시작 load1 7.10, 끝 13.65의 오염 창이라 thread 수 인과 사용 금지. clean 200 threads의 Hikari pending과 fail_open 0 확인

## 4. 외부 사례와의 대응

| 외부 수치 | 출처 | ATLAS에서의 의미 |
| --- | --- | --- |
| 583,000 TPS (Double 11 2020) | [Alibaba Cloud](https://www.alibabacloud.com/customers/double-11) | T4 경계. 목표 제외 |
| 45K→210K q/s, 128 연결, PG CPU 22→97% | [jadhav.dev](https://jadhav.dev/blog/pgbouncer-multicore-limit/pgbouncer-from-45k-to-210k-queries-per-second) | pooler로 연결을 늘려도 결국 PG CPU가 한계 |
| 연결은 CPU보다 먼저 고갈 | [AWS Database Blog](https://aws.amazon.com/blogs/database/understanding-the-differences-between-pgbouncer-and-amazon-rds-proxy-for-postgresql-connection-pooling/) | T2 이상에서 pooler를 기본 구성으로 |
| 피크 CPU 50% 목표 | [Google SRE Workbook](https://sre.google/workbook/data-processing/) | ATLAS T2/T3의 목표 사용률 상한 |
| in-flight 동시성 기반 제한 | [Uber](https://www.uber.com/blog/from-static-rate-limiting-to-intelligent-load-management/) | RPS가 아니라 동시성으로 포화 판단 |

## 5. 트래픽 구성 (read-heavy but write-critical)

부하 시나리오의 읽기 단독 반복 금지. 실제 이커머스 세션은 읽기가 대부분이나 **비용과 실패 모드는 소수 쓰기에서 발생**

공개 벤치마크 기준:

| 비율 | 값 | 출처 |
| --- | ---: | --- |
| 장바구니 추가 | 세션의 **6.04%** | Dynamic Yield rolling 12-month benchmark (2025-10~2026-09), 2차 요약 |
| 체크아웃 완료 | 세션의 약 1.5–2% | 동일 계열 벤치마크 |

따라서 ATLAS 여정 시나리오는 **세션 100건 중 6건 장바구니 추가, 그중 1–2건 체크아웃**으로 구성. 1:1 쓰기 혼합 시나리오는 실제보다 쓰기 과대평가

### 5.1 resume 동작

재방문 사용자는 이전 장바구니 승계. 시나리오는 쓰기 전 **기존 장바구니 선조회**, 쓴 뒤 **즉시 재조회로 반영 여부 검증**. 이 read-after-write 검증은 캐시, read replica 도입 시 가장 먼저 깨지는 지점이므로 명시적으로 측정

### 5.2 핫키 편중

균등 분포 부하는 실제 프로모션 미반영. 시나리오는 `HOT_SELLER_SHARE`로 일정 비율 세션을 한 셀러에 고정, 락 경쟁, 핫 파티션 노출

## 6. 인프라 선택의 근거

| 선택 | 근거 수치 | ATLAS 적용 |
| --- | --- | --- |
| 캐시 도입 | Facebook NSDI'13: 장애 시 hit rate가 4분 내 35%, 최대 50%까지 회복; 서버 1대 손실을 99% 완화 | 캐시는 **실패 시 origin 보호**까지 설계 대상. hit ratio 단독 판단 금지 |
| 캐시 워밍 | 동일 논문: 90% hit rate 도달에 수 시간 | 배포, 재시작 시 origin 폭주 전제 |
| read replica | Aurora SIGMOD'17: 1,000→10,000 writes/s에서 lag 2.62→5.38 ms. MySQL은 1초→300초 | replica는 **낙관적 하한**. ATLAS read-after-write 경로는 replica 전송 제외 |
| replica offload | GitHub freno: replica로 30% 라우팅, 지연 작업은 lag 기반 대기(<600ms p95) | ATLAS read offload 상한은 30% 수준으로 보수적으로 |
| pooler | PgBouncer 45K→210K q/s, 128 연결 고정, PG CPU 22→97% | 연결 증설이 아니라 **다중화**가 해법 |
| pooler 주의 | transaction mode는 세션 상태 비보존 | 확인(EXP-118 H5): session advisory lock 0곳(만료 sweep을 transaction 범위로 전환), 시간 제한은 URL `options`가 아닌 DB 역할 설정, prepared statement는 `max_prepared_statements` > 0. 3.4 전제 참고 |

## 검증 상태

- `계산`: 산정식 §3, Little's Law, 대기 배수 `ρ/(1-ρ)`
- `가정`: 세션/일, 요청/세션, 피크계수, 실제 트래픽 로그 대체 대상
- `측정`: `TPC_ATLAS` 캐시 없는 단일 측정 하한, EXP-153 claim 20 p95 50.58초(역사값), EXP-154 claim 200 clean p95 1.235초·fault p95 7.717초, batch 134/142/148요청
- `운영 게이트`: AWS `max_connections` 실제 값, T2/T3 승격 전 검증
- `설계상 제외`: T3 오토스케일 미구현, 이 문서는 목표 상태 정의

## 7. 이 문서의 한계

- 세션/일, 요청/세션, 피크계수는 **가정**, 실제 트래픽 로그로 대체 필요
- `TPC_ATLAS`는 캐시 없는 단일 측정에서 나온 **하한**
- AWS 인스턴스 `max_connections` 기본값은 버전, 파라미터 그룹에 따라 상이, 배포 시 실제 값 확인 필요
- T3의 오토스케일 전제는 이 저장소에 아직 미구현. 이 문서는 **목표 상태** 정의, 도달 여부는 별도 측정으로 확인

## 8. 시나리오와 프로필

### 8.1 시나리오

| ID | 가정 | 파생 |
| --- | --- | --- |
| `S1` 일상 | DAU 100,000, 세션 2/일, 요청 40/세션, 피크계수 5, 주문 0.02/DAU/일 | 463 RPS, 0.116 TPS |
| `S2` 캠페인 | 읽기 5,000 RPS, 주문 50 TPS, write 1% | 5,000 RPS, 50 TPS |
| `S3` flash sale | 2,000/s offered, 60초, stock 1,000, 5초 polling | admitted 1,000 burst |
| `S4` 원장 | 392k seller, 9.7M row, batch window | RPS 미해당 |

- `S2`의 50 TPS는 `S1`의 DAU에서 미도출 `S1`의 0.02 주문/DAU로 50 TPS를 만들려면 DAU 약 216,000,000 필요량
- Tier 표의 TPS는 `S2` 캠페인 예산, 표의 읽기 RPS는 `S1`/`S2` 중 명시한 쪽. 같은 표에서 두 시나리오 혼합 금지

### 8.2 프로필

| ID | 스펙 | 전제 |
| --- | --- | --- |
| `P0` | 1 VU | 기능·정합성, 용량 주장 미해당 |
| `P1` | app 2 vCPU/2GiB, PG 2 vCPU/2GiB, `max_connections=60`, `shared_buffers=256MB` | ADR-0042 고정 노드 |
| `P2` | VM 10 vCPU, app 4 CPU/2GiB, PG 2 CPU/2GiB, k6 2 CPU/6GiB, `PRE_VUS=600` | 2,000/s, stock 1,000, 5초 polling |
| `P3` | app 2대 각 2 CPU, PG 2 CPU, k6 2 CPU/6GiB | batch 100/5초, 2-instance |
| `P4` | T1–T3 표 | 목표, `운영 게이트` |
| `P5` | 4 vCPU/6GiB | 392k/9.7M, DB 시간·lock |

### 8.3 보조 산정

```text
polling VU = ceil(min(stock, rate × interval) ÷ generators) + 100
submit VU  = 실측 ramp 포함. 2,000/s·2 generator·stock 1,000은 600
outbox drain_seconds ≈ pending ÷ (claim_size ÷ poll_interval)
batch requests per interval = ceil(workflow 수 ÷ 100)
```

- outbox 1,000건, claim 20건, poll 1초면 `1,000 ÷ (20 ÷ 1) = 50초`. EXP-153 p95 50.58초(역사값)
- claim 200건이면 `1,000 ÷ (200 ÷ 1) = 5 poll`이며, EXP-154 clean p95 1.235초, fault p95 7.717초이고, p95는 drain 완료 시간이 아니라 전달 지연 분포
- batch 1,000건, 100개씩이면 5초마다 10요청. EXP-153 15 rounds에서 142요청(2대 각 2 CPU), 134요청(단일 4 CPU), 148요청(2대 각 4 CPU)

### 8.4 적용

- 각 실험 / ADR은 `capacity-claim-register.md`의 행 ID로 시나리오 / 프로필 명시
- RPS/TPS/서버 스펙을 새로 쓰면 8.1–8.3의 입력·공식을 같은 절에 기재
- 측정이 아닌 값은 `추정`으로 표시

## 9. 외부 기준과 프로비저닝

- 사용률: 계획 peak 50%, 경고 70%, hard 80%. 초과 시 증설 또는 load shedding
- 대기 배수 근사: `Wq/Ws ≈ ρ/(1-ρ)`. ρ 0.5=1.0, 0.7=2.33, 0.8=4.0, 0.9=9.0
- P2 app 302%/400%=75.5%는 대기 배수 3.08. 50% 목표면 app CPU 6, 70%면 5
- 앱 N+2: 계획 배포와 비계획 AZ 장애를 동시에 견디는 예비 용량. T2/T3 승격 전 검증
- T2/T3: PG failover reserve와 replica 부족 시 read shed를 표에 포함
- retry budget ≤10%, full jitter, idempotent 요청만 재시도. 429/503 overload 하위 재시도 금지
- webhook SLO: p95 ≤60초, p99 ≤120초, 최종 실패율 ≤0.1%. EXP-153 claim 20 p95 50.58초는 역사값, EXP-154 claim 200 clean p95 1.235초·fault p95 7.717초
- 상세 격차와 조치: [external-capacity-review.md](external-capacity-review.md)
