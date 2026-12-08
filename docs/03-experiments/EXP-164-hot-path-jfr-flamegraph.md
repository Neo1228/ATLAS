# EXP-164: hot path JFR·async-profiler 캡처

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `300/s`, VU `max 500`, S/P `S3/P2`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: 측정 완료, 단일 인스턴스
- 날짜: 2026-12-08
- 관련: [#1129](https://github.com/Neo1228/ATLAS/issues/1129), [EXP-163](EXP-163-redis-sentinel-app-failover.md)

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
| 한계 | PENDING 8,434 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- hot-SKU 주문 경로 부하 중 JVM CPU 샘플을 JFR과 async-profiler로 같은 실행에서 남길 수 있는가
- 실제 상위 CPU method를 재현 가능한 캡처로 남길 수 있는가

## 조건

- app 1대, order PostgreSQL 1대, location 1대
- `RATES=300`, `DURATION=60s`, `STOCK=1000000`, `SKUS=1`
- `PROFILE=1`, `JFR=1`
- async-profiler 4.0 linux-arm64, CPU event, PID 1
- JFR `profile` 설정, 100초 파일
- k6 1 generator, max VUs 500
- measure-lock 단독 실행
- 실행: `load-tests/run-hot-sku-coordinator.sh`

## 결과

### 처리량

- offered 300/s, completed 18,001, dropped 0
- 202 18,001, p95 5.2ms, p99 16.2ms
- app CPU avg/max 60/101%
- PostgreSQL CPU avg/max 40/46%
- invariant true
- workflow: RESERVED 9,567, PENDING 8,434, nonterminal 8,849

### JFR

- 파일: `app.jfr`, 7.9MB
- `jdk.ExecutionSample`: **988**
- `jdk.ObjectAllocationSample`: 17,606
- `jdk.NativeMethodSample`: 4,855
- `jdk.ThreadPark`: 19,935

상위 CPU method:

| method | samples | percent |
|---|---:|---:|
| `java.util.HashMap.getNode` | 14 | 1.42% |
| `java.lang.invoke.Invokers$Holder.invokeExact_MT` | 13 | 1.32% |
| `java.util.concurrent.ConcurrentHashMap.get` | 10 | 1.01% |
| `java.lang.invoke.DirectMethodHandle.allocateInstance` | 10 | 1.01% |
| `java.util.concurrent.ConcurrentHashMap.putVal` | 10 | 1.01% |
| `java.util.regex.Pattern.lambda$negate$0` | 9 | 0.91% |
| `ch.qos.logback...TurboFilterList.getTurboFilterChainDecision` | 8 | 0.81% |
| `java.lang.StringLatin1.toLowerCase` | 7 | 0.71% |
| `jdk.internal.util.ArraysSupport.mismatch` | 7 | 0.71% |
| `OncePerRequestFilter.doFilter` | 7 | 0.71% |

### async-profiler flamegraph

원본 HTML은 async-profiler가 실제 샘플로 생성했다. PNG는 그 HTML을 Playwright로 캡처했다.

![CPU flamegraph](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1135/flamegraph-crop.png)

- HTML: 211KB, sha256 `6db579870e2a66ff0cee5d265bdf6f57752a2bd3bd42551f50e48371c23a83ff`
- PNG: 2400x1700 crop, sha256 `57a56cd4832a91b6230d7d1f1806b3b080e2f00531cfc43885e3ffb7377b1de0`
- JFR sample: 988
- async-profiler: `-e cpu -o flamegraph -d 60s`

## 해석

- CPU 상위 method: 넓게 분산, 단일 hotspot method 1.4% 이하
- `HashMap.getNode`, `ConcurrentHashMap.get`, `InvokeExact`는 Spring/Jackson/로깅 공통 경로
- `logback TurboFilter`와 PostgreSQL `sendBind`는 관측 가능한 후보
- JFR ExecutionSample 988건: 60초 창 방향 확인에 충분, method별 결론에는 표본 부족

## 한계

- app 1대, 단일 호스트, n=1
- workflow PENDING 8,434: 정착 전 프로파일, 제출·recovery 경로 혼재
- async-profiler와 JFR을 동시에 켠 오버헤드
- allocation flamegraph, lock contention profile, JFR flamegraph는 범위 밖
- 상위 method 표는 실제 JFR `jfr view hot-methods` 결과이며, 성능 개선 주장 0건

## 재현

```sh
load-tests/profiling/fetch-async-profiler.sh
PROFILE=1 RATES=300 DURATION=60s STOCK=1000000 \
OUT="${OUT:?set OUT to a scratch directory}" \
bash load-tests/run-hot-sku-coordinator.sh
load-tests/profiling/capture-flamegraph.sh \
  "$OUT/rate-300/flamegraph.html" \
  "$OUT/rate-300/flamegraph.png" 1600 1000
```

## 결론

- JFR `ExecutionSample` 988건과 실제 async-profiler flamegraph 캡처 완료
- 상위 CPU method 1.4% 이하 분산, 단일 hot method 병목 근거 0건
- 다음 단계: allocation profile과 정착 후 재측정
