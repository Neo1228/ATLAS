# EXP-148: 핫 SKU 2,000/s 거절 경로 CPU 프로파일

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000 req/s`, VU `40 threads`, S/P `-`

- 상태: ✓ 완료 — clean 2026-12-04, 2,000/s 네 기준 미달
- 날짜: 2026-12-02~2026-12-04
- 관련:
  - [#963](https://github.com/Neo1228/ATLAS/issues/963)
  - [EXP-145](EXP-145-hot-sku-precheck-2000-baseline.md), [EXP-131](EXP-131-hot-sku-order-coordinator-ceiling-baseline.md), [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | - |
| rate | 2,000 req/s |
| VU/thread | 40 threads |
| duration | 60s |
| dataset | stock 1,000 |
| 공식 | 완료율 = completed / offered; drop = dropped / (completed + dropped) |
| 판정 | EXP 결론 참조 |
| 한계 | VU counts unstated; generator arms excluded |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 검증 상태

- `측정`: 2,000/s 팔별 완료/s, dropped, p95와 p99, 앱 CPU, run3/run5 JFR, 3 CPU / 40 threads 2회, clean 2026-12-04
- `가정`: 프로파일러 오버헤드(jit 22.0% + jfr-engine 2.0%), JFR wall-clock 샘플, breaker / CPU 기여 분리 불가
- `설계상 제외`: 4 실행 모두 clean window 미달, 3대 조건 k6 포화, GC / 힙 설정 변경, 200 threads
- `추가 검증`: 최적화 후보 4개(위치 timeout, 409 예외, micrometer per-request, GC pause)의 효과, issue #963

**결론: 2,000/s에서 완료 ≥1,900/s, dropped ≤1%, p95 ≤300ms, p99 ≤1s 동시 충족 조건 0건; 가장 근접한 2×2는 1,928.7/s, dropped 3.35%, p95 259.6ms, p99 2,061.5ms, 앱 CPU 최대 296.6%로 완료 / p95만 충족; 1×1은 k6 CPU 91.6%로 client 제약, 4×1은 generator 포화, 2대는 breaker fail_open 4,446으로 507.2/s 붕괴; 40 threads 유지; 보안 필터 관측 제거로 평균 앱 CPU 20%, p95 48% 개선했지만 p99는 admitted 경로 3.19s로 잔존.**

D-218의 generator CPU 한계 귀속은 철회 상태

## 하네스 결함과 교정 (2026-12-03)

- k6 `setup()`은 generator마다 실행. 기존 하네스는 모든 generator가 같은 SKU에 `PUT` seed를 보내 **stock을 1000으로 되돌리는 원인**
- 증거: measure SKU의 location reserved 77인데 RESERVED workflow 1,077. 서비스 버그가 아니라 하네스가 진행 중 재고를 초기화 결과
- 수정: generator 0만 seed하고 나머지는 stock이 보일 때까지 대기. invariant는 k6 teardown이 아니라 정착 뒤 runner가 DB에서 한 번만 판정
- 추가 결함: Idempotency-Key가 `${RUN_ID}-${__VU}-${__ITER}`라 generator마다 같은 VU/ITER가 같은 key로 충돌. generator ID를 key에 넣어 수정
- 영향: 아래 2-generator·4-generator 조건의 처리량, dropped, fail_open 수치는 seed reset과 key 충돌로 정본에서 제외. 1-generator 기준선은 setup 1회, key 충돌 0건이라 유효
- seed·key 수정 후 2×2 CPU generator 2,000/s 1차: 934.5/s, dropped 60,061, p95 8,960ms, fail_open 2,371(breaker 2,330, timeout 41), invariant true
  - 끝 load1 13.40으로 오염. 탐색값이며 clean 정본 아님
  - 기존 1,897.2/s, dropped 5.10%는 seed reset·key 충돌로 재현 불가. 정본 제외
- invariant 정의: `notOversold`는 location stock(`reserved+claimed<=initial`, `available>=0`)만 판정하고, `workflowReservedWithinCapacity`를 별도 기록. 원격 TTL이 풀린 뒤 RESERVED workflow가 stock보다 많은 경우 존재(EXP-118 고부하 pause)
- 수정 후 1차 확인(4×1 CPU, 각 500/s, 2,000/s): 143.8/s, k6 표본 평균 43%, dropped 106,970, p95 59,717ms, fail_open 3,565(breaker 3,395, timeout 170), `invariant.json` reserved 1,000·workflowReserved 1,000
  - 끝 load1 17.88로 오염. clean 판정 보류

## 문제

- [EXP-145](EXP-145-hot-sku-precheck-2000-baseline.md)의 가장 가까운 redis 조건은 1,890.5/s로 채택 기준 1,900/s의 99.5%, offered 2,000/s의 94.5% — 앱 CPU 평균 132.1%, 최대 268.6%(3 CPU 한도)로 앱 포화를 지목
- 질문: 거절 99% 경로의 앱 CPU 단일 지점 존재 여부, 2,000/s 격차의 제거 가능성, 불가 시 인스턴스 수 증가

## 측정 조건

- 하네스: `load-tests/run-hot-sku-coordinator.sh`(worktree `wt/`, EXP-145와 같은 compose)
  - 조건 공통: `RATES=2000 DURATION=60s STOCK=1000 GATE=redis`, `REDIS_KILL_AFTER` 미설정
  - 앱 1대(3 CPU/2g), 위치 1대(1 CPU/1g), 주문 DB 2 CPU/2g, 위치 DB 1 CPU/1g, k6 1 CPU/3g, redis 1 CPU/512m
- 팔별 프로파일러와 산출물. 모든 수치는 아래 `report.json`에서 독취

| 조건 | GATE | RATES | DURATION | STOCK | 프로파일러 | 산출물(원자료) |
|---|---|---|---:|---:|---|---|
| run | redis | 2000 | 60s | 1000 | JFR `profile` 180초 + JFR CPU 60초 + 3초 probe | `run/app.jfr`, `run/cpu.jfr`, `run/probe.jfr` |
| run2 | redis | 2000 | 60s | 1000 | 미해당(대조군) | `run2/report.json` |
| run3 | redis | 2000 | 60s | 1000 | async-profiler CPU 60초(collapsed) | `run3/collapsed.txt`(42.9MB), `run3/cpu.jfr` |
| run5 | redis | 2000 | 60s | 1000 | JFR `profile`(앱) + JFR JSON 덤프 | `run5/app.jfr`, `run5/samples.json`(121MB) |

- 원자료 루트: 저장소 밖 실행 디렉터리의 `<팔>/report.json`, `<팔>/rate-2000/{summary.json,load-before.txt,load-after.txt,docker-stats.log,app.log,k6.log}`. 저장소 미보관
- JFR 기록 조건: `-XX:StartFlightRecording=name=hot,settings=profile,delay=25s,duration=100s,filename=/results/hot.jfr`(하네스 `JFR=1` 분기, `run-hot-sku-coordinator.sh` 111~114행). `run/app.jfr`의 실제 기록 길이는 `jfr summary` 기준 180초
- async-profiler: 4.0, `run3/watch.log`의 `profiling 60s`, `asprof exit=0 elapsed=65s`

### clean window 판정

- 기준: 시작 load1 < 8, window 안 12 초과 0건
- 1초 주기 load 샘플은 없고 `load-before.txt`/`load-after.txt` 두 점만 있으므로, 시작·끝 값으로 판정

| 조건 | 시작 load1 | 끝 load1 | 판정 | 근거 파일 |
|---|---:|---:|---|---|
| run | 8.31 | 18.16 | 오염(시작 ≥ 8, 끝 > 12) | `run/rate-2000/load-before.txt`, `load-after.txt` |
| run2 | 7.19 | 12.09 | 오염(끝 > 12) | `run2/rate-2000/load-before.txt`, `load-after.txt` |
| run3 | 8.61 | 14.88 | 오염(시작 ≥ 8, 끝 > 12) | `run3/rate-2000/load-before.txt`, `load-after.txt` |
| run5 | 10.84 | 18.21 | 오염(시작 ≥ 8, 끝 > 12) | `run5/rate-2000/load-before.txt`, `load-after.txt` |

- 네 실행 모두 clean window 미충족. 아래 처리량·CPU 수치는 오염 window 값이며 절대 성능의 정본 미사용

### 실행 결과

| 조건 | 완료/s | dropped | 409 | 201 | 앱 CPU 평균/최대 % | 위치 CPU 평균/최대 % | k6 CPU 평균/최대 % |
|---|---:|---:|---:|---:|---:|---:|---:|
| run | 693.7 | 71,561 | 41,127 | 1,000 | 179.7/273.4 | 23.6/98.3 | 87.4/105.3 |
| run2 | 1,513.0 | 27,105 | 90,559 | 1,000 | 156.3/319.4 | 18.2/100.7 | 82.3/101.4 |
| run3 | 268.4 | 54,911 | 16,545 | 1,000 | 146.7/224.5 | 39.5/97.1 | 92.2/105.2 |
| run5 | 441.9 | 73,604 | 26,017 | 1,000 | 177.0/244.9 | 22.1/87.7 | 96.6/107.1 |

- 출처: 각 조건 `report.json`의 `completed_per_s`, `dropped`, `rejected_409`, `status_counts`, `docker_cpu_pct_app`, `docker_cpu_pct_location`, `docker_cpu_pct_k6`
- `run2`가 가장 높은 1,513.0/s지만 프로파일러 미적용, load1 12 초과 window. 조건 간 우열 비교 배제
- 201은 네 조건 모두 1,000(재고 1,000 소진). 게이트는 `gate_delta` 기준 run admitted 1,002 / fail_open 852, run5 admitted 852 / fail_open 563

## 프로파일 결과

### 카테고리와 leaf (run3, async-profiler CPU)

- 모집단: `run3/collapsed.txt` 9,474 샘플. 계산 명령은 아래 재현 절
- 카테고리는 스택을 root→leaf로 훑어 첫 매칭 규칙에 배정. 따라서 요청 경로 샘플은 거의 모두 `servlet/tomcat`으로 분류되고, 이 표는 작업 종류별 CPU 배분이 아니라 최외곽 프레임 기준 분포

| 카테고리 | 샘플 | 비중 |
|---|---:|---:|
| servlet/tomcat | 4,731 | 49.9% |
| jit(컴파일러) | 2,081 | 22.0% |
| json(jackson) | 431 | 4.5% |
| exception(스택 채우기) | 424 | 4.5% |
| gc | 420 | 4.4% |
| redis-client(lettuce) | 329 | 3.5% |
| java-core / native | 208 / 207 | 2.2% / 2.2% |
| jfr-engine | 192 | 2.0% |
| order-workflow | 192 | 2.0% |
| jdbc | 59 | 0.6% |
| admission-gate | 49 | 0.5% |
| atlas-other / spring-web / http-client / logging | 31 / 15 / 6 / 5 | 0.3% / 0.2% / 0.1% / 0.1% |

| leaf 상위 | 샘플 | 비중 |
|---|---:|---:|
| libc(memcpy/malloc 등) | 797 | 8.4% |
| `Throwable.fill_in_stack_trace` | 167 | 1.8% |
| `vframeStreamCommon::fill_from_frame` | 151 | 1.6% |
| `JfrVframeStream::next_vframe` | 133 | 1.4% |
| `frame::sender` / itable stub | 93 / 92 | 1.0% / 1.0% |
| `SymbolTable::get_table_statistics` | 82 | 0.9% |
| `JfrStackTrace::record_inner` | 74 | 0.8% |
| `Dictionary::find_class` | 72 | 0.8% |
| `java/util/HashMap.getNode` | 51 | 0.5% |

- `RedisStockAdmissionControl`를 지나는 스택은 257 샘플(2.7%). 그 안에서도 leaf는 libc 17.5%, JFR/vframe 계열 23.4%로 계측 오버헤드 혼재
- gate 카테고리 0.5%는 최외곽 매칭이 gate인 샘플 한정. admit을 지나는 전체 2.7%와 구분

### JFR hot-methods (run5)

- 명령: `jfr view hot-methods run5/app.jfr`(모집단 `jdk.ExecutionSample` 4,345). `java.util.HashMap.getNode` 51 샘플(1.17%), `Counter.builder` 25(0.58%), `Tags.isSortedSet` 24(0.55%), `DirectMethodHandle.allocateInstance` 23(0.53%), `ReentrantLock$Sync.lock` 23(0.53%)
- 상위 단일 leaf 1%대. 10% 이상을 차지하는 단일 hotspot 0건

### 호출 경로 누적 (run/cpu.jfr)

- 모집단: `run/cpu.jfr`의 `jdk.ExecutionSample` 7,245(60초 기록). 스택에 프레임이 한 번이라도 나오면 그 샘플을 1로 세는 누적 비중
- `LocationReservationController.reserve` 16.8%, `LocationReservationServiceImpl.submit` 16.8%, `LocationReservationServiceImpl.process` 9.4%, `HttpLocationClient.reserve` 5.9%, `rejectIfAdmissionExhausted` 3.4%, `RedisStockAdmissionControl.admit` 2.3%, `org.springframework.jdbc.core.JdbcTemplate.execute` 3.5%
- 요청 스레드가 아닌 샘플과 빈 스택(native) 샘플 분모 포함 — 경로 간 상대 비교 전용
- 게이트 본체(`admit`) 2.3%, 거절 분기(`rejectIfAdmissionExhausted`) 3.4% — 둘 합계 한 자릿수
- `run/app.jfr`의 요청 스레드 3,157 샘플을 같은 방식으로 나누면 spring-web 55.4%, servlet 24.4%, json 12.5%, redis-gate 4.2%

## 예외·GC·스로틀링

### 예외 (run5, 총 15,335건)

| 예외 | 건수 | 비고 |
|---|---:|---|
| `java.lang.reflect.InvocationTargetException` | 6,331 | 리플렉션 호출 래퍼 |
| `com.atlas.order.exception.OrderException` | 4,413 | 도메인 거절 |
| `java.net.SocketTimeoutException` | 1,530 | 메시지 전부 `Read timed out` |
| `java.io.IOException` / `ResourceLeakDetector$TraceRecord` | 998 / 762 | |
| `ClassNotFoundException` / `EOFException` | 508 / 350 | |
| `LocationClientException` / `HttpClientErrorException$Conflict` | 94 / 56 | 409 응답은 Conflict |

- 출처: `jfr print --json --events jdk.JavaExceptionThrow run5/app.jfr | jq ...` 집계(재현 절). `run/rate-2000/app-error-lines.txt`는 run 17, run2 8, run3 317, run5 73줄

### GC와 CPU 스로틀링 (run5)

| 지표 | 값 |
|---|---:|
| GC pause 횟수 | 25 |
| GC pause 총합 | 2.81s |
| 중앙값 | 91.0ms |
| 평균 | 113ms |
| P90 | 448ms |
| 최대 | 462ms |
| CPU elapsed / throttled slice | 1,302 / 51 |
| CPU throttled 시간 | 4.94s |

- 출처: `jfr view gc-pauses run5/app.jfr`, `jfr view container-cpu-throttling run5/app.jfr`
- 25회 중 소수 긴 pause가 평균 상승 요인. 총 2.81s는 60초 window의 4.7%다

## 1대 분리 측정과 확장 조건 (다중 generator 조건 정본 제외)

- 공통: `GATE=redis RATES=2000 DURATION=60s STOCK=1000`. 앱 3 CPU/2g, 위치 1 CPU/1g(별도 표기 제외), 주문 DB 2 CPU/2g, 위치 DB 1 CPU/1g, redis 1 CPU/512m
- 모든 조건의 시작 load1 < 8, 끝 load1 ≤ 12. dropped 비율은 `dropped / (완료 iteration + dropped)`
- `k6 CPU`는 컨테이너 한도 대비 %, `위치 CPU`는 위치 컨테이너 한도 대비 %다

| 조건 | 앱 대수 | k6 CPU | 위치 CPU | 시작→끝 load1 | 완료/s | dropped | dropped 비율 | p95 ms | p99 ms | 앱 CPU 평균/최대 | 주문 DB 평균/최대 | k6 평균/최대 | 위치 평균/최대 | 판정 |
|---|---:|---:|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|
| control | 1 | 1 | 1 | 4.44→3.72 | 1,950.8 | 2,909 | 2.42% | 21.3 | 932.2 | 93/232 | 7/57 | 51/65 | 7/101 | 기준선 |
| control2 | 1 | 1 | 1 | 6.15→5.45 | 1,946.9 | 3,129 | 2.61% | 18.6 | 939.3 | 92/215 | 7/46 | 49/83 | 7/105 | 재현 |
| ctrl-k6c2 | 1 | 2 | 1 | 6.52→7.85 | 1,890.5 | 6,477 | 5.40% | 67.3 | 2,059.3 | 129/300 | 8/47 | 64/116 | 8/62 | 앱 CPU 포화 |
| ctrl-loc2 | 1 | 1 | 2 | 7.00→7.90 | 1,926.7 | 4,330 | 3.61% | 98.3 | 1,025.2 | 123/288 | 7/61 | 52/70 | 9/125 | 위치 2 CPU |
| two | 2 | 1 | 1 | 3.49→5.83 | 1,905.3 | 5,609 | 4.67% | 90.7 | 1,484.1 | 156/447 | 9/49 | 60/96 | 8/92 | k6 96% 근접 |
| three | 3 | 1 | 1 | 5.09→8.97 | 953.5 | 62,300 | 51.93% | 2,781.3 | 3,986.5 | 302/505 | 23/56 | 88/104 | 23/97 | k6 포화, 판정 제외 |
| two-k6c2 | 2 | 2 | 1 | 7.58→9.34 | 1,638.6 | 21,581 | 17.98% | 2,415.3 | 3,739.7 | 246/402 | 27/82 | 90/156 | 31/97 | fail_open 1,004 |

- 앱 CPU 평균/최대는 replica별 `docker stats`를 같은 시각 합계. 단일 인스턴스 조건은 그 컨테이너 값과 동일
- gate counters는 actuator를 스크레이프한 첫 replica 한정. 총 admitted/rejected는 표에 쓰지 않고 RESERVED 1,000으로 판독

### dropped 2.4~2.6% 분리 (다중 generator 제외)

- 기준선은 k6 1대(1 CPU)로 2,000/s 사용. k6 CPU 최대 65~83%, 앱 CPU 최대 215~232%, dropped 2.42~2.61%, fail_open 0건
- generator를 2대로 나누고 각 2 CPU를 준 조건은 k6 CPU 최대 95%(2 CPU 한도)로 여유 확보. 대신 앱 CPU가 294%까지 오르고 fail_open 857건이 발생해 dropped 5.10%, p99 2,865ms로 악화
- 같은 2-generator 구성의 1,800/s 조건도 앱 CPU 299%, fail_open 279건, dropped 7.57%, p99 3,276ms. 도착률을 낮춰도 앱 CPU 포화와 breaker 동시 발생
- 따라서 기준선 dropped 2.4%는 서버 자원 하나의 평형값 미해당. generator가 1 CPU 한도에 가까워 서버를 밀지 못한 값이고, generator 여유를 주면 앱 CPU 포화와 gate breaker 선노출
- 3대 조건의 dropped 51.93%는 k6 CPU 최대 104%로 generator 포화라 앱 용량 근거 미사용

| 조건 | 앱 | generator | k6 CPU 한도 | 완료/s | dropped | dropped 비율 | p95 ms | p99 ms | 앱 CPU 최대 | fail_open | breaker_open | timeout |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 기준선 | 1 | 1×1 CPU | 100% | 1,950.8 | 2,909 | 2.42% | 21.3 | 932.2 | 232 | 0 | 0 | 0 |
| 기준선 재현 | 1 | 1×1 CPU | 100% | 1,946.9 | 3,129 | 2.61% | 18.6 | 939.3 | 215 | 0 | 0 | 0 |
| gen2-2000 | 1 | 2×2 CPU | 200% | 1,897.2 | 6,118 | 5.10% | 524.3 | 2,864.9 | 294 | 857 | 855 | 2 |
| gen2-1800 | 1 | 2×2 CPU | 200% | 1,662.5 | 8,179 | 7.57% | 1,948.7 | 3,276.3 | 299 | 279 | 276 | 3 |
| gen4-2000 | 1 | 4×1 CPU | 각 100% | 823.4 | 45,517 | 37.94% | 20,175.6 | 22,426.5 | 313 | 1,176 | 1,141 | 35 |

- 모든 조건의 시작 load1 < 8, 끝 load1 ≤ 12. 표의 값은 `report.json`과 generator별 `summary-g*.json` 합산
- 2-generator 이상 조건은 위 stock reseed 결함으로 정본 제외. 1-generator 행만 유효
- k6 CPU의 평균은 generator 컨테이너 전체 표본의 평균, 최대는 컨테이너 1개의 최댓값. 4개 합계 미해당
- fail_open은 표의 첫 인스턴스 값. 1대 조건은 전체와 동일

### 위치 CPU와 p99

- 기준선에서 위치 CPU는 최대 101~105%로 1 CPU 한도 도달. 전체 요청의 0.85%(1,000/117,094)만 위치 호출 경로
- 위치를 2 CPU로 올린 조건은 완료 1,926.7/s, dropped 3.61%, p99 1,025ms, 위치 CPU 최대 125%(2 CPU 한도)다. p99와 dropped가 개선 0건
- 따라서 위치 CPU 1코어 포화만으로 기준선 p99 932ms를 설명 불가. p99는 admitted 1,000건의 tail이 전체 분위수에 걸린 값이며, 앱, DB, GC, generator 중 어느 비중인지는 미분해

### gate fail_open 조건

- fail_open은 다섯 조건에서 발생. 1대+2-generator 2,000/s(857건), 1대+2-generator 1,800/s(279건), 1대+4-generator 2,000/s 기본 cooldown(1,176건), 1대+4-generator 2,000/s 200ms cooldown(259건), 2대+2-generator 1,800/s(7,070건)
- 발생하지 않은 조건: 1대+1-generator 2,000/s 2window(0건), 2대+2-generator 2,000/s 탐색 window(오염, 7,098건)
- reason 분해: breaker_open 대부분. 1대 2,000/s 855/857, 1대 1,800/s 276/279, 2대 1,800/s 6,733/7,070
- timeout 소수 — 1대 2,000/s 2건, 1대 1,800/s 3건, 1대 4-generator 35건, 2대 1,800/s 337건. timeout이 2초 breaker를 열고, 그 뒤 요청이 fail_open으로 DB 경로 집중
- 2대 1,800/s clean window은 앱 CPU 합계 341%(2대 한도 600%), 주문 DB 최대 84%, Hikari pending 최대 26
- 인스턴스별 breaker_open 3,408과 3,325로 양쪽 동시 개방
- 2대 2,000/s window은 끝 load1 12.52로 오염. 값은 297.6/s, dropped 80.55%, fail_open 7,098로 같은 방향의 탐색값만 기록
- 조건: client 동시성이 커져 앱 CPU가 294~313%(1대)에 닿거나 DB·Hikari 대기가 커지는 2대 구성 — 이때 소수 Redis timeout이 breaker를 열고 fail_open 증폭. Redis 명령 지연의 최초 원인은 미확정
- 코드 조건: `RedisStockAdmissionControl.admit`의 `catch (RuntimeException)`은 timeout/error 1건에 `breakerOpenUntilNanos`를 `breaker-cooldown`(기본 2초)만큼 연장. 그동안 `admit`은 즉시 `fail_open`으로 true를 반환
- half-open: cooldown 만료 뒤 probe 1건만 Redis로 보내고, 동시에 들어온 나머지는 `fail_open{reason="half_open"}`으로 즉시 우회(Azure Circuit Breaker pattern)
- 2,000/s에서 2초 우회는 최대 4,000건이 gate를 건너뛰어 DB 경로로 가는 구조. 다중 인스턴스는 breaker가 분리되어 양쪽 동시 개방
- 이전 window 참조: 2대 p99 1,484ms, 1대+k6 2 CPU p99 2,059ms, 3대 fail_open 499, 기준선 재현 p99 939ms, 3대 경고 14/33건, 오류 클래스 `RedisCommandTimeoutException`

### command timeout·fail-closed 비교 (정본 제외)

- 정책만 바꾼 조건을 1대 앱, 2×2 CPU generator, 총 2,000/s clean window에서 비교
- fail-closed는 `atlas.order-inventory-reservation.admission-gate.fail-open=false`일 때 gate 판단 불가 요청을 통과 대신 409로 거절. 기본값은 true(기존 fail-open)

| 조건 | command timeout | fail-open | 완료/s | dropped 비율 | p95/p99 ms | 앱 CPU 최대 | fail_open | fail_closed | timeout |
|---|---:|---|---:|---:|---|---:|---:|---:|---:|
| 기준 fail-open | 200ms | true | 1,897.2 | 5.10% | 524/2,865 | 294% | 857 | 0 | 2 |
| no-timeout 대조 | 200ms | true | 1,914.4 | 4.23% | 456/2,552 | 297% | 0 | 0 | 0 |
| fail-closed | 200ms | false | 1,876.8 | 6.04% | 895/3,551 | 283% | 0 | 10,539 | 0 |
| 긴 timeout | 1,000ms | true | 1,858.4 | 6.73% | 860/3,284 | 291% | 0 | 0 | 0 |

- 어느 정책 조건도 timeout이 없던 fail-open 대조(4.23%)를 미달. 5.10~6.73% 차이는 단일 window 변동과 중첩
- fail-closed는 10,539건을 gate에서 409로 거절해 DB 우회를 막았지만, 완료, dropped, p99가 fail-open보다 나빠지지 않았다고 판정 불가. Hikari pending 0, 주문 DB 최대 55%로 DB 보호 효과는 확인
- command timeout 1s는 timeout을 0으로 줄였지만 p99 3,284ms로 fail-open 기준(2,865ms)보다 악화. 느린 Redis 호출을 기다리는 비용이 tail 비용
- 4-generator fail-closed 조건은 361.4/s, dropped 72.64%, p95 32,675ms였지만 끝 load1 20.34로 오염. 정책 판정에 쓰지 않고 방향만 기록
- 해석: 정책·timeout 조정은 fail_open 증폭의 형태를 바꾸지만 기준선 dropped를 개선 0건. 다음 레버는 앱 포화를 만드는 client 동시성과 Redis timeout 자체

### cooldown·동시성 증폭 조건 (정본 제외)

- `ATLAS_ORDER_INVENTORY_RESERVATION_ADMISSION_GATE_BREAKER_COOLDOWN`만 바꾼 두 조건을 clean window에서 비교
- 모든 조건은 1대 앱, 총 2,000/s, 시작 load1 < 8·끝 load1 ≤ 12

| 조건 | generator | cooldown | 완료/s | dropped 비율 | p95/p99 ms | 앱 CPU 최대 | timeout | breaker_open | fail_open |
|---|---|---:|---:|---:|---|---:|---:|---:|---:|
| gen2 기본 | 2×2 CPU | 2s | 1,897.2 | 5.10% | 524/2,865 | 294% | 2 | 855 | 857 |
| gen2 짧은 cooldown | 2×2 CPU | 200ms | 1,914.4 | 4.23% | 456/2,552 | 297% | 0 | 0 | 0 |
| gen4 기본 | 4×1 CPU | 2s | 823.4 | 37.94% | 20,176/22,427 | 313% | 35 | 1,141 | 1,176 |
| gen4 짧은 cooldown | 4×1 CPU | 200ms | 726.2 | 45.15% | 12,851/13,574 | 293% | 46 | 213 | 259 |

- gen2 짧은 cooldown 조건은 timeout 0건이라 cooldown 효과 분리는 `가정`(timeout 0건이라 분리 불가). 대신 fail_open 없이 dropped 4.23%가 나와, client 동시성만으로도 기준선 2.4%보다 dropped가 오른다는 사실 확인
- gen4 짧은 cooldown 조건은 fail_open을 1,176에서 259로 줄였지만 완료는 823.4에서 726.2/s로 낮아지고 dropped는 37.94%에서 45.15%로 상승. cooldown은 우회량을 줄이는 변수이지 붕괴 원인 자체 미해당
- 공통 조건: client process·VU 동시성이 커져 앱 CPU가 293~313%에 닿고 Redis timeout 발생. timeout 1건이 breaker를 열면 cooldown 동안 모든 admit이 우회하고, 4-client 부하에서는 timeout이 다시 발생해 자기유지
- 따라서 완화 후보는 cooldown 단축이 아니라 timeout 자체를 줄이거나 overload 시 fail-closed로 거절하는 정책. 두 대안 모두 별도 결정·측정 대상

### 확장 판정

- 2대·3대 조건은 확장 효과를 판정할 근거 부족 — 2대는 k6 CPU 최대 96%로 generator 여유가 작고, 3대는 k6 104%로 포화
- 2대 1,800/s clean window은 427/s, dropped 72.81%, p95 21,594ms로 확장 전보다 악화. 다만 gate fail_open 7,070이 원인이므로 순수 확장 효과와 분리 미해당
- 따라서 이 실험은 수평 확장의 이득 유무 미확정. 2026-12-04 clean 2대 재측정은 아래 clean 절에 별도 기록했고, 같은 fail_open 증폭으로 이득 0건
- 확장을 다시 측정하려면 generator를 분산하거나 k6 CPU를 올린 뒤, fail_open 0을 확인한 팔에서 비교 대상

## clean 재측정 (2026-12-04)

seed와 Idempotency-Key 수정 뒤 host load가 기준 안인 창에서 1대와 2대 재측정 공통: app 3 CPU/2g, Hikari 10, location 1 CPU, `GATE=redis RATES=2000 DURATION=60s STOCK=1000`, fail-open 기본. 모든 조건 시작 load1 < 8, 끝 ≤ 12, invariant true, 앱 error 0

| 조건 | app | generator | 시작→끝 load1 | 완료/s | dropped | dropped 비율 | p95 ms | p99 ms | 앱 CPU 최대 % | k6 CPU 최대 % | Hikari pending 최대 | fail_open |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1×1 | 1 | 1×1 CPU | 3.61→5.93 | 1,856.5 | 8,547 | 7.12% | 73.6 | 1,859.9 | 238.5 | 91.6 | 10 | 0 |
| 2×2 | 1 | 2×1 CPU | 4.09→6.76 | 1,928.7 | 4,026 | 3.35% | 259.6 | 2,061.5 | 296.6 | 67.7 | 0 | 0 |
| 4×1 | 1 | 4×1 CPU | 5.80→9.52 | 138.5 | 91,771 | 85.22% | 18,064.6 | 83,678.4 | 254.8 | 97.7 | 19 | 2,053 |
| 2대 2×2 | 2 | 2×1 CPU | 3.63→7.79 | 507.2 | 85,170 | 70.98% | 27,207.6 | 28,501.5 | 445.7 합계 | 85.8 | 30 | 4,446 |

- 1×1: k6 CPU 최대 91.6%로 client 한계 근접. 완료 1,856.5/s는 서버 평형값이 아니라 client 제약이 섞인 값
- 2×2: 완료 1,928.7/s로 1,900 이상이나 dropped 3.35%, p99 2,061ms로 네 기준 중 완료·p95만 충족. 앱 CPU 최대 296.6%가 3 CPU 한도
- 4×1: generator 프로세스별 CPU 최대 97.7%로 client 포화. 138.5/s·85.22% dropped는 앱 용량 판정 제외
- 2대 2×2: 앱 CPU 합계 최대 445.7%(인스턴스별 216.6, 229.2%), Hikari pending 30, fail_open 4,446. 두 replica breaker 동시 개방으로 DB 재작업 증가, 507.2/s·70.98% dropped 붕괴, clean 창에서도 수평 확장 이득 재현 실패
- 2대 gate counter는 replica별 label 분리 합산(`0:`, `1:`)
- 결론: 2,000/s에서 완료 ≥1,900/s, dropped ≤1%, p95 ≤300ms, p99 ≤1s 동시 충족 조건 0건 가장 근접한 2×2도 p99와 dropped 미달, 앱 CPU 한도이며 2대 확장은 breaker fail_open 증폭으로 단일 앱보다 열세

## 스레드 수 민감도

- 질문: `ATLAS_TOMCAT_MAX_THREADS=40`이 게이트 거절 경로에 맞는지, thread 상향이 tail과 dropped를 개선하는지
- 2026-12-03 탐색: host load 과다로 두 조건 모두 clean window 미달, 100 threads 붕괴를 thread 수 효과로 귀속 불가
- 2026-12-04 clean 창에서 같은 2×1 generator 구성으로 40과 200 비교. 공통: app 1대, location 1 CPU, `GATE=redis RATES=2000 DURATION=60s`

| threads | 시작→끝 load1 | 완료/s | dropped 비율 | p95 ms | p99 ms | 앱 CPU 최대 % | k6 CPU 최대 % | Hikari pending 최대 | fail_open |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 40 | 4.09→6.76 | 1,928.7 | 3.35% | 259.6 | 2,061.5 | 296.6 | 67.7 | 0 | 0 |
| 200 | 4.85→5.83 | 1,894.3 | 4.00% | 202.1 | 2,275.0 | 254.3 | 71.7 | 0 | 0 |

- 200 threads: p95 259.6→202.1ms, 앱 CPU 최대 296.6→254.3% 개선. 완료 1,928.7→1,894.3/s, dropped 3.35→4.00%, p99 2,061→2,275ms 악화
- 두 조건 모두 Hikari pending 0, fail_open 0. thread 증가로도 2,000/s의 p99 1s 기준 미충족
- 2026-12-03 100 threads 붕괴(Hikari pending 83, fail_open 2,131)는 시작 load1 7.10, 끝 13.65의 오염 창. thread 수 단독 인과로 재인용 금지
- 결론: 처리량, dropped, p99는 40 우세, p95와 CPU는 200 우세. 네 기준 동시 충족에 thread 상향 기여 없음, 40 유지

### 2026-12-03 탐색 (오염 창, 정본 제외)

| threads | 시작→끝 load1 | 완료/s | dropped | dropped 비율 | p95 ms | p99 ms | 앱 CPU 평균/최대 | k6 CPU 평균/최대 | Hikari pending 최대 | fail_open | timeout/breaker |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 40 | 6.85→9.65 | 1,580.4 | 24,148 | 20.1% | 1,184.8 | 4,297.5 | 169/303 | 84/116 | 0 | 0 | 0/0 |
| 100 | 7.10→13.65 | 1,200.8 | 44,172 | 37.4% | 2,679.3 | 3,612.3 | 190/303 | 92/106 | 83 | 2,131 | 120/1,938 |

- 100 threads: Hikari pending 83, Redis command timeout 120, breaker_open 1,938, fail_open 2,131. 40 threads는 셋 다 0
- `accept-count=100` 병목 신호 0건. 200 threads는 100에서 이미 붕괴해 측정 0건(`추가 검증`: issue #963, 2026-12-04 clean 창)

## 보안 필터 관측 비용과 용량 민감도 (2026-12-04)

clean 2×2 JFR에서 `ObservationFilterChainDecorator`가 요청마다 필터별 Micrometer counter를 만드는 경로가 요청 스레드 상위 leaf로 확인됐다. `SecurityObservationSettings.withDefaults()` 빈으로 필터 체인 요청 관측만 끄고 인증·인가 관측은 유지했다.

### paired A/B (3 CPU, 40 threads)

| 조건 | 시작→끝 load1 | 완료/s | dropped 비율 | p95 ms | p99 ms | 앱 CPU 평균/최대 % |
|---|---:|---:|---:|---:|---:|---:|
| baseline | 6.07→5.81 | 1,919.5 | 3.68% | 194.9 | 2,224.8 | 129.9/304.6 |
| 관측 제거 | 5.82→5.57 | 1,923.3 | 3.78% | 101.2 | 2,266.9 | 103.4/303.0 |

- 완료와 dropped는 유지, p95는 48% 감소, 평균 앱 CPU는 20% 감소. max CPU는 동일
- HTTP 서버 지표와 인증·인가 관측은 유지하고, 보안 필터 체인 요청 관측만 제거한 결과
- p99 감소 0건. p99는 거절 경로가 아니라 admitted 1,000건의 동기 location 예약 경로가 지배

### 용량 민감도 (40 threads, 2×1 generator)

| 조건 | 앱 CPU | location CPU | 시작→끝 load1 | 완료/s | dropped 비율 | p95 ms | p99 ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| 4 CPU | 4 | 1 | 5.03→5.00 | 1,903.5 | 4.61% | 147.8 | 2,529.5 |
| 4 CPU + location 2 CPU | 4 | 2 | 5.04→4.78 | 1,919.5 | 3.83% | 23.8 | 2,119.5 |
| 6 CPU + location 2 CPU | 6 | 2 | 4.85→5.49 | 1,927.5 | 3.48% | 38.7 | 1,833.6 |

- 4 CPU + location 2 CPU의 admitted p99는 3,193ms, rejected p99는 1,638ms. p99 1s 기준의 병목은 거절 경로가 아니라 admitted 경로
- 6 CPU에서도 완료 1,927.5/s, dropped 3.48%로 목표 미달. 앱 CPU 평균 106%, 최대 354.6%로 CPU 한도보다 admitted 경로의 동기 대기가 우세
- 결론: 필터 관측 제거는 CPU와 p95 개선으로 채택 후보. 2,000/s의 dropped ≤1%, p99 ≤1s는 앱 코어 증설만으로 달성하지 못하며, admitted location 예약 경로의 지연 및 동시성 구조는 별도 과제

## 예상 거절의 stack trace 제거

- `rejectIfAdmissionExhausted`의 409는 예상된 제어 흐름인데 매 요청 `OrderException` 스택 채움. run5에서 `fill_in_stack_trace` leaf 1.8%, exception 카테고리 4.5%
- `OrderException.conflictWithoutStackTrace`로 writable stack trace를 끄고, gate 거절에만 적용
- 통합시험 `gateRejectionLeavesNoWorkflowRowAndMakesNoRemoteCall`이 code `CONFLICT`, `getStackTrace()` 0건, workflow row 0, 원격 호출 0을 검증
- 탐색 1회(40 threads, 시작 load1 6.40→끝 11.01): 완료 1,609.5/s, dropped 19.5%, p95 1,935ms, 앱 CPU 평균/최대 169/281%, fail_open 701, Hikari pending 21
- 같은 40 threads 대조(1,580.4/s, dropped 20.1%, 앱 CPU 169/303%, fail_open 0)와 앱 CPU 평균이 같아 throughput 개선 분리는 `가정`(개선량 분리 불가)
- 끝 load1 11.01은 기준 안이나 fail_open 701과 Hikari 21이 섞여 효과 판정 제외. 성능 개선량 미확정

## 최적화 후보

효과는 어느 것도 이 실험에서 측정하지 않았다. 아래 수치는 규모 근거일 뿐 개선량이 아니다.

1. 위치 호출 timeout: run5 `SocketTimeoutException` 1,530건(`Read timed out`), 위치 CPU run2 100.7%·run3 97.1% — 효과 `추가 검증`(issue #963)
2. 409 예외 생성: exception 카테고리 4.5%(run3), `fill_in_stack_trace` leaf 1.8%, 409 응답 run2 90,559건 — 효과 `추가 검증`(issue #963)
3. micrometer per-request: run5 `Counter.builder` 0.58%, `Tags.isSortedSet` 0.55%, `registerMeterIfNecessary` 0.41% — 합계 2% 미만, 효과 `추가 검증`(issue #963)
4. GC pause: 25회 2.81s, P90 448ms(run5) — 힙·GC 설정 변경 미시도, 효과 `추가 검증`(issue #963)
5. 수평 확장: 2, 3대 조건은 generator 포화와 fail_open으로 판정 보류 — 후속 후보. generator 분산과 fail_open 0 조건에서 재측정 대상

## 분석 규칙 (일회성 스크립트 대체)

`collapsed.txt` 한 줄은 `frame;frame;...;leaf count`다. 전체 count를 더하고, leaf별 count와 스택에 한 번이라도 나온 프레임별 count를 센다. 카테고리는 스택을 root→leaf로 훑어 아래 규칙 중 첫 매칭에 배정한다.

| 순서 | 카테고리 | 매칭 부분 문자열 |
|---:|---|---|
| 1 | redis-client(lettuce) | `io/lettuce`, `io_lettuce` |
| 2 | admission-gate | `RedisStockAdmissionControl` |
| 3 | exception | `fillInStackTrace`, `fill_in_stack_trace`, `Throwable.<init>` |
| 4 | json | `jackson`, `JsonGenerator`, `ObjectMapper` |
| 5 | servlet/tomcat | `org/apache/catalina`, `org/apache/coyote`, `org/apache/tomcat`, `CoyoteAdapter`, `NioEndpoint`, `AbstractProtocol` |
| 6 | spring-web | `org/springframework/web`, `org/springframework/http`, `org/springframework/security` |
| 7 | logging | `ch/qos/logback`, `org/slf4j` |
| 8 | order-workflow | `com/atlas/order/service`, `com/atlas/order/persistence`, `com/atlas/order/repository` |
| 9 | jdbc | `org/postgresql`, `com/zaxxer/hikari`, `java/sql` |
| 10 | http-client | `jdk/internal/net/http`, `java/net/http`, `SocketInputStream`, `NioSocketImpl` |
| 11 | jfr-engine | `jdk/jfr`, `JfrVframeStream`, `EventWriter`, `ChunkWriter` |
| 12 | gc | `G1`, `GCThread`, `GCTask`, `ParallelTaskTerminator` |
| 13 | jit | `CompileBroker`, `PhaseChaitin`, `PhaseIdealLoop`, `PhaseLive`, `C2Compiler`, `ciMethod`, `NodeHash`, `IndexSetIterator`, `PhaseCFG`, `PhaseIterGVN`, `Matcher`, `Compilation` |
| 14 | atlas-other | `com/atlas` |
| 15 | java-core | `java/`, `jdk/`, `sun/` |
| 16 | native | `libc`, `[vdso]`, `libjvm`, `libz` |

- `RedisStockAdmissionControl`을 지나는 스택은 카테고리와 별도 집계(2.7%)
- 규칙에 없는 스택은 `other`다

## 캡처

- Grafana 캡처 없음: 이 측정은 `load-tests/compose-hot-sku-coordinator.yaml` 스택으로 실행했고 Grafana 서비스 미기동. 패널 PNG 0건
- 대신 실제 `report.json`, `summary.json`과 `jfr summary`, `jfr view` 출력을 HTML로 렌더링해 headless Chrome으로 캡처. 합성 그래프·SVG 0건
- 캡처 명령: `load-tests/evidence/capture-url.sh file://<작업 디렉터리>/report.html <png> 1600 1200` (동일하게 jfr.html)
- report·summary 표: ![exp148-report](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-971/exp148-report.png)
  - HTML sha256 `2fde877cd32e30afe536609aa7646ed514c40a8827bcc97292f425963fe3a9bc`, PNG sha256 `fdaf708400c774c95666faa15647313ce35a95e04b182900f134b99145070a47`
- JFR summary, GC, throttling: ![exp148-jfr](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-971/exp148-jfr.png)
  - HTML sha256 `74513962372daed9f3e899e9af52b73d1ee835ec19a8ccb7c2818d8437d5dfe8`, PNG sha256 `e6baf09ba01d21daaa4c61928576631e6b5fda195189104b41d763b08dbfd7a2`
- CPU 프로파일 top method: ![exp148-profile-top](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-971/exp148-profile-top.png)
  - 원자료: `run5/app.jfr`, `jdk.ExecutionSample` 4,345건 전체
  - HTML sha256 `fff8a06bb4a2a27cc684ff2a4b110ae8ae2a19b4931f8b0d8b5c3c9651ed130d`, PNG sha256 `309fb305e88d34355b355ffa2b5161241de98b31f876b02115f157f871b950df`
- CPU 프로파일 flamegraph: ![exp148-profile-flame](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-971/exp148-profile-flame-pkg2.png)
  - 원자료: 같은 JFR의 요청 스레드(`http-nio-8080`) 3,724건, 패키지 단위로 접은 실제 스택
  - HTML sha256 `602662615cb6843c2979e2924d168b334ad435971f4df1f386b0ef3f54f96f4a`, PNG sha256 `8b44b8b38174cf6421b60403e52a1d55c16135ef851f381a99f2dbf55f4242a8`
- 캡처 시각: 2026-12-02 23:53~23:58 KST. 명령은 `jfr print --events jdk.ExecutionSample --stack-depth 64 app.jfr > samples.txt` 후 HTML 생성, `capture-url.sh file://... 1600/3000`
- Grafana CPU·HTTP 패널 PNG 없음: 이 측정 window에는 Grafana 미기동. 다른 window의 패널 대체 미사용
- dropped·fail_open 분해 표: ![exp148-dropped](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-972/exp148-dropped.png)
  - 원자료: 6팔의 `report.json`과 generator별 `summary-g*.json` 직접 읽기
  - HTML sha256 `70525c9b6daf55cd4b265286527fe20a12f791bbc944b3c1cd1db6f45b3e069d`, PNG sha256 `b5ad7313410064b79e3ef9c76a2b984e8a152bfeb116661059bd3b6a4dd55e33`
  - 캡처 시각 2026-12-03 06:52 KST. 명령 `capture-url.sh file://<작업 디렉터리>/dropped.html <png> 1600 1200`
- HTML은 저장소 밖 생성물이며 PNG만 `evidence` 브랜치 `pr-971/`에 보관
- 원자료 sha256은 캡처 안에 포함: `app.jfr` `d55554f978e2e243ffdd111619900f88ec58fbe2b28473e52c280a4fef3c48ad`, 각 조건 `report.json`, `summary.json` 14건

## 재현

```bash
cd <측정 worktree>
# 기준 조건
RATES=2000 DURATION=60s STOCK=1000 GATE=redis \
  OUT=<원자료 디렉터리>/run6 load-tests/run-hot-sku-coordinator.sh
# 프로파일 팔(앱 JFR). cpu.jfr는 60초 JFR CPU 기록
RATES=2000 DURATION=60s STOCK=1000 GATE=redis JFR=1 \
  OUT=<원자료 디렉터리>/run6 load-tests/run-hot-sku-coordinator.sh
```

```bash
# 카테고리·leaf 재계산(run3/collapsed.txt, 9,474 샘플). 스택 root→leaf 첫 매칭 배정
# 일회성 분석 스크립트는 저장소에 두지 않는다. 규칙은 아래 "분석 규칙" 절에 원문으로 남긴다.
python3 <분석 스크립트> <원자료 디렉터리>/run3/collapsed.txt
```

```bash
# hot-methods·GC·스로틀링
jfr view hot-methods <원자료 디렉터리>/run5/app.jfr
jfr view gc-pauses <원자료 디렉터리>/run5/app.jfr
jfr view container-cpu-throttling <원자료 디렉터리>/run5/app.jfr
# 예외 집계
jfr print --json --events jdk.JavaExceptionThrow <원자료 디렉터리>/run5/app.jfr \
  | jq -r '.recording.events[] | .values.thrownClass.name' | sort | uniq -c | sort -rn
```

```bash
# 호출 경로 누적(run/cpu.jfr)
jfr print --json --events jdk.ExecutionSample --stack-depth 64 \
  <원자료 디렉터리>/run/cpu.jfr \
  | jq -c '.recording.events[]' > <작업 디렉터리>/cpu-samples.jsonl
```

- 큰 원자료는 저장소 미포함. 경로와 sha256만 기록
  - `run3/collapsed.txt` 42.9MB, `0e7cd5aff516b78db473e9b10a3fe01f26596edb12a512ab6dc2c8b837f25418`
  - `run5/app.jfr` 14.1MB, `d55554f978e2e243ffdd111619900f88ec58fbe2b28473e52c280a4fef3c48ad`
  - `run/app.jfr` 11.5MB, `eb0a1827c196d025ed4c13a2a5a1240edc9bf9dcc08e4c1f914ffe547f5f875b`
  - `run5/samples.json` 121.1MB, `run3/cpu.jfr` 3.9MB, `run/cpu.jfr` 3.2MB는 경로만 기록

## 한계

- 프로파일러 오버헤드: run3 카테고리의 jit 22.0% + jfr-engine 2.0%는 애플리케이션 로직이 아니라 계측·컴파일 비용이고, `SymbolTable::get_table_statistics`, `JfrVframeStream` 같은 leaf도 같은 성격. 카테고리 비중은 오버헤드를 뺀 실제 분포와 상이
- 네 실행 모두 clean window 미달. 시작 load1 7.19~10.84, 끝 12.09~18.21로 조건 간 처리량 비교에 사용 곤란
- 팔마다 프로파일러와 호스트 상태가 달라 동일 조건 반복 미해당. run2만 무계측이고, run3·run5의 계측 종류 상이
- 1개 window(60초) 한정. window 내부 load1 시계열이 없어 오염 시점과 구간 특정은 `가정`(후보만 기록)
- JFR `jdk.ExecutionSample`은 스레드별 균등 샘플이 아니라 wall-clock 주기 샘플. 요청 스레드 외 샘플이 분모에 혼재
- GC pause P90 448ms는 `jfr view` 출력값. 25회 표본이라 분위수 추정 불안정
- 확장 조건 각 1회. 3대 조건은 k6 1 CPU 포화로 용량 판정에서 제외하고, 서비스 측 악화만 기록
- gate counters는 첫 replica 한정 스크레이프. 다중 인스턴스의 총 admitted/rejected는 이 계측 판정 미사용
- 위치 서비스 CPU는 1대 팔에서도 최대 101~105%로 1 CPU 한도 도달. p99 932ms의 일부는 위치 경로 가능성, 분해 미실시
- 2026-12-04 clean 조건은 각 1회, 60초 window. 4×1은 generator 프로세스별 CPU 97.7%로 client 포화 혼재, 2대 조건은 gate counter를 replica별 합산
- clean 2대 실패는 앱 CPU 한도와 breaker fail_open의 동시 작용 결과. breaker 제거 대조가 없어 두 요인 기여 분리는 `가정`(분리 측정 0건)
