# EXP-166: hot path allocation profile

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `300/s`, VU `max 500`, S/P `S3/P2`

- 상태: 측정 완료, 단일 인스턴스
- 날짜: 2026-12-09
- 관련: [#1190](https://github.com/Neo1228/ATLAS/issues/1190), [EXP-164](EXP-164-hot-path-jfr-flamegraph.md)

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
| 한계 | PENDING 7,918 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- 같은 hot-SKU 조건에서 allocation flamegraph와 JFR allocation sample을 실제 부하 중에 남길 수 있는가
- CPU profile에서 보이지 않던 allocation 집중이 어느 thread와 class에 있는가
- recovery workflow가 정착하지 않은 60초 창의 allocation이 주문 요청 경로와 어떻게 다른가

## 조건

- app 1대, order PostgreSQL 1대, location 1대
- `RATES=300`, `DURATION=60s`, `STOCK=1000000`, `SKUS=1`
- `PROFILE=1`, `PROFILE_EVENT=alloc`, `JFR=1`
- async-profiler 4.0 linux-arm64, allocation event, PID 1
- JFR `profile` 설정, 100초 파일
- k6 1 generator, max VUs 500
- measure-lock 단독 실행
- 실행: `load-tests/run-hot-sku-coordinator.sh`

## 결과

### 처리량

- offered 300/s, completed 18,001, p95 4.8ms, p99 10.5ms
- 202 17,988, 409 13
- app CPU avg/max 42/79%
- PostgreSQL CPU avg/max 24/31%
- Hikari pending max 0
- invariant true
- workflow: RESERVED 10,070, PENDING 7,918, nonterminal 8,358

### JFR

- 파일: `app.jfr`, 8.45MB
- `jdk.ExecutionSample`: **753**
- `jdk.ObjectAllocationSample`: **19,499**
- `jdk.NativeMethodSample`: 4,925
- `jdk.ThreadPark`: 19,936
- JFR window: 2026-12-09 06:29:23 KST, 100초

### allocation 집중

JFR weighted sample 합계 **2,325.7MB**. JFR allocation weight는 표본 기반 추정이며 heap 전체 할당량과 같지 않다.

상위 class:

| class | MB | 비중 |
|---|---:|---:|
| `byte[]` | 533.5 | 22.9% |
| `java.time.Instant` | 195.3 | 8.4% |
| `java.lang.Object[]` | 184.8 | 7.9% |
| `java.lang.String` | 92.0 | 4.0% |
| `int[]` | 65.1 | 2.8% |
| `AbstractQueuedSynchronizer$ConditionNode` | 44.0 | 1.9% |
| `ConcurrentHashMap$Node` | 34.7 | 1.5% |
| `PgPreparedStatement` | 28.7 | 1.2% |

상위 thread:

| thread | MB | 비중 |
|---|---:|---:|
| `atlas-order-inventory-recovery-2` | 696.6 | 30.0% |
| `atlas-order-inventory-recovery-1` | 76.5 | 3.3% |
| `http-nio-8080-exec-3` | 51.1 | 2.2% |
| `http-nio-8080-exec-1` | 50.3 | 2.2% |
| `http-nio-8080-exec-2` | 49.8 | 2.1% |

- recovery 2개 thread 합계 773.1MB, 전체 weighted sample의 33.2%
- recovery-2의 상위 class: `byte[]` 312.7MB, `String` 45.5MB, `ConditionNode` 39.9MB
- HTTP worker는 thread당 48~51MB로 넓게 분산
- allocation 상위가 recovery thread에 몰린 것은 CPU hot method가 넓게 분산된 EXP-164와 다른 신호

### allocation flamegraph

async-profiler allocation event로 만든 실제 HTML을 Playwright로 캡처했다.

![Allocation flamegraph](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1190/alloc-flamegraph.png)

- HTML: 139,851 bytes, sha256 `15827423712d444f6702f4d816035d585eb80a15f3d6c62a8f2be9917496d0b2`
- PNG: 2400x2583, 945.5KB, sha256 `0f1ca2b23e37cd86f87bfc5737ae3ac1e77b061af1e3f3a24c1e641fead1119d`
- `app.jfr`: 8,449,184 bytes, sha256 `ca0cd46943f308ce07eeff86780bb6720710818157bb578dd2a2be9c402e9758`
- allocation summary: `/tmp/alloc-summary.txt`, sha256 `8d28839e27b3d0703e927a7d882938d18216adaa2ffbc57e8ee69bb03623c5c6`
- 캡처 시각: 2026-12-09 06:35 KST
- 상단 시계열은 async-profiler HTML의 누적 flamegraph를 그대로 사용하며 합성 그래프 0건

## 해석

- 이 조건 CPU 상위 method 1%대 분산; allocation은 recovery thread 집중
- recovery thread: 60초 창 PENDING 7,918 처리; 주문 제출 thread와 다른 allocation 분포 관측
- recovery-2 `byte[]`, `String`, `ConditionNode` 집중: workflow 조회, lease 경쟁, 직렬화 후보
- stack-level 원인 분리: 미실시
- HTTP worker allocation: 20개 안팎 thread에 48~51MB씩 분산; 단일 요청 경로 hotspot 근거 0건
- allocation weight는 JFR 표본 추정; heap peak·GC 원인 직접 일반화 금지

## 한계

- app 1대, 단일 호스트, n=1
- PENDING 7,918: 정착 전 창, recovery·제출 경로 혼재
- JFR allocation sample: 표본 가중치
- 할당 총량·live heap과 동일 0건
- async-profiler allocation event와 JFR을 동시에 켠 overhead
- recovery thread의 stack별 원인 분리, GC pause와의 인과, 정착 후 재측정은 범위 밖
- CPU arm EXP-164, allocation arm 이 문서: 같은 실행 on/off 비교 미해당

## 재현

```sh
load-tests/profiling/fetch-async-profiler.sh
PROFILE=1 PROFILE_EVENT=alloc RATES=300 DURATION=60s STOCK=1000000 \
OUT="${OUT:?set OUT to a scratch directory}" \
bash load-tests/run-hot-sku-coordinator.sh
load-tests/profiling/capture-flamegraph.sh \
  "$OUT/rate-300/alloc-flamegraph.html" \
  "$OUT/rate-300/alloc-flamegraph.png" 2400 1700
python3 load-tests/profiling/allocation-summary.py "$OUT/rate-300/app.jfr"
```

## 결론

- allocation flamegraph와 JFR allocation sample: 실제 300/s 부하 캡처
- allocation weighted sample 33.2% recovery thread 2개 집중; HTTP worker 분산
- 다음 단계: [EXP-167](EXP-167-recovery-allocation-and-settled-rerun.md) recovery thread stack별 allocation 원인 분리, 정착 후 재측정
- 코드 변경: 그 근거 뒤 실시
