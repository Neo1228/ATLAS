# EXP-167: recovery allocation 원인

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `300/s`, VU `max 500`, S/P `S3/P2`

- 상태: 측정 완료, 단일 인스턴스
- 날짜: 2026-12-09
- 관련: [#1192](https://github.com/Neo1228/ATLAS/issues/1192), [EXP-166](EXP-166-hot-path-allocation-profile.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S3/P2 |
| rate | 300/s |
| VU/thread | max 500 |
| duration | 60s |
| dataset | app 1; PG 1; location 1 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | warmup만 settle, 측정 후 PENDING 8,859 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- EXP-166에서 recovery thread에 몰린 allocation의 stack site는 어디인가
- warmup workflow를 settle한 뒤 시작하면 300/s 측정값이 달라지는가
- load 종료 뒤 recovery drain 중 allocation은 어떻게 변하는가

## 조건

- app 1대, order PostgreSQL 1대, location 1대
- `RATES=300`, `DURATION=60s`, `STOCK=1000000`, `SKUS=1`
- `PROFILE=1`, `PROFILE_EVENT=alloc`, `JFR=1`
- `WARMUP_SETTLE=1`: warmup 100/s 10초 뒤 PENDING 0 확인
- JFR full allocation stack, `--stack-depth 64`
- async-profiler 4.0 linux-arm64, allocation event, PID 1
- measure-lock 단독 실행
- 실행: `load-tests/run-hot-sku-coordinator.sh`

## 결과

### 정착 후 측정

- warmup settle: `rate=100 duration=10s settle=1 pending=0`
- offered 300/s, completed 18,001, p95 13.5ms, p99 45.8ms
- 202 17,771, 503 230, dropped 0
- app CPU avg/max 45/70%
- PostgreSQL CPU avg/max 28/35%
- Hikari pending max 0
- invariant true
- 측정 후 workflow: RESERVED 8,912, PENDING 8,859, nonterminal 9,271

### 정착 후 non-profile 비교

- 같은 warmup settle, profiler off
- completed 18,001, p95 17.6ms, p99 51.7ms
- 202 17,667, 503 334
- app CPU 46/91%
- PENDING 8,284
- 두 arm은 시간 순서가 달라 paired 비교 아님

### JFR

- 파일: `app.jfr`, 8,951,396 bytes
- JFR window: 2026-12-09 08:56:13 KST, 100초
- `jdk.ObjectAllocationSample`: **18,277**
- `jdk.ExecutionSample`: **1,187**
- weighted allocation: **2,080.3MB**

상위 class:

| class | MB | 비중 |
|---|---:|---:|
| `byte[]` | 458.0 | 22.0% |
| `java.time.Instant` | 125.6 | 6.0% |
| `java.lang.Object[]` | 122.3 | 5.9% |
| `LogicalConnectionManagedImpl` | 94.6 | 4.5% |
| `java.lang.String` | 68.5 | 3.3% |
| `int[]` | 61.9 | 3.0% |
| `ConditionNode` | 31.3 | 1.5% |

### recovery thread stack

- recovery thread sample: **1,344건**, **629.4MB**, 전체의 **30.3%**
- 상위 stack:

| stack | MB | n |
|---|---:|---:|
| Hibernate `createLogicalConnection` | 91.6 | 1 |
| HTTP `SimpleClientHttpResponse.close` → `StreamUtils.drain` | 54.9 | 100 |
| `BufferedInputStream.getBufIfOpen` → HTTP header parse | 40.2 | 90 |
| `HttpClient.New` → `BufferedInputStream` | 13.6 | 24 |
| `ChunkedInputStream.<init>` | 10.6 | 21 |

- Hibernate `createLogicalConnection` 91.6MB: n=1 sample, per-workflow 일반화 금지
- HTTP response close/header parse stack: n=100/90 반복
- recovery 흐름: `LocationReservationScheduler.poll` → `recoverDue` → `processPendingWorkflow` → `RemoteLocationClient.reserve`

### drain

- load 종료 직후 PENDING **8,859**
- drain 30초 allocation profile 중 PENDING **6,273**
- 이후 60초 **2,204**, 추가 60초 **0**
- 최종 RESERVED **18,750**, PENDING **0**
- drain 30초 PNG: async-profiler allocation flamegraph

### GUI

#### load allocation

![Load allocation flamegraph](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1192/alloc-flamegraph.png)

- PNG 2400x2631, 970,012 bytes, sha256 `7779b02d74bfb55f9e0eea6a2afcd6d3de823a563cf4429d5c94cdfbc9a0a26a`
- HTML 139,996 bytes, sha256 `ef976a06b06a4a53cc6fdede53d02e67e5cb9aaded3d7da8c61a21aa5bdb7076`

#### drain allocation

![Drain allocation flamegraph](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1192/drain-alloc.png)

- PNG 2400x1700, 437,839 bytes, sha256 `e4494d8003560d12beb3a8de501843186ae6a463b2f0c9e3c443d99b843e23d1`
- HTML 44,021 bytes, sha256 `1de8a79239dc800338771239455c2f70dfaa0ac9200b63ad51f0bf55430ef052`
- 캡처 시각: 2026-12-09 09:02 KST

### 원자료 hash

| 파일 | sha256 |
|---|---|
| `app.jfr` | `791c3a247a4afb3a8d3cf9b079cb01ba3d851368e07cc650c2101cff84233ccd` |
| allocation summary | `83c071f0b30c7f7dd3746fda37cc620ba9946ef89e4712a9cbfb0ab8604b0658` |
| recovery stacks | `0fc56e0f4d1195ffd34a126fb5c1c4a6d6c7a6396314d58302114adffff6a778` |

## 해석

- recovery allocation: worker 자체보다 **location HTTP response 처리, Hibernate session 생성** 집중
- HTTP stack: `SimpleClientHttpResponse.close` body drain, header parse, chunked stream 생성 반복
- Hibernate `LogicalConnectionManagedImpl`: recovery transaction마다 새 session 생성 경로
- 정착 후 p95 13.5ms, non-profile 17.6ms: profiler arm 악화 0건
- PENDING 8,859 → 0 drain 약 150초; 30초 profile 구간 2,586건 소진
- 첫 settled 시도: Colima k6 clock jump, 503 3,365; 폐기
- clean run만 표에 사용

## 한계

- app 1대, 단일 호스트, n=1
- profiler on/off arm은 시간 순서가 달라 paired 비교 미해당
- Hibernate 91.6MB는 n=1 sample; 반복 비용 근거 0건
- drain profile은 30초만 캡처했고, 전체 150초 drain과 같은 비율이라는 보장 0건
- HTTP client 교체, Hibernate batch, JDBC timestamp binding의 효과는 범위 밖
- allocation weight는 JFR 표본 추정

## 재현

```sh
load-tests/profiling/fetch-async-profiler.sh
PROFILE=1 PROFILE_EVENT=alloc WARMUP_SETTLE=1 RATES=300 DURATION=60s STOCK=1000000 \
OUT="${OUT:?set OUT to a scratch directory}" \
bash load-tests/run-hot-sku-coordinator.sh
python3 load-tests/profiling/allocation-summary.py "$OUT/rate-300/app.jfr"
python3 load-tests/profiling/allocation-stacks.py "$OUT/rate-300/app.jfr"
```

## 결론

- recovery allocation 원인: HTTP response 처리, Hibernate session 생성 stack 분리
- warmup settle clean run: p95 13.5ms, 202 17,771, PENDING 8,859
- load 이후 drain 약 150초, 최종 PENDING 0, RESERVED 18,750
- 다음 코드 후보: location HTTP client 교체, recovery transaction/session 재사용, JDBC timestamp binding. 각 후보는 별도 A/B 전 코드 변경 0건
