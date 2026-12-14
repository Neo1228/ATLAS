# EXP-157: 다중 SKU precheck JFR

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `2,000/s`, VU `max 3,000`, S/P `S3/P2`

- 트래픽·용량 가정: [2026-12 실험 트래픽·용량 가정](traffic-assumptions-2026-12.md)

- 상태: ✓ 완료, CPU 분포 프로파일. 성능 조건은 JFR 오버헤드로 정본 제외
- 날짜: 2026-12-07
- 관련:
  - [#1084](https://github.com/Neo1228/ATLAS/issues/1084)
  - [EXP-156](EXP-156-hot-sku-multi-sku-gate.md), [EXP-148](EXP-148-hot-sku-cpu-profile.md), [EXP-145](EXP-145-hot-sku-precheck-2000-baseline.md)
  - [ADR-0066](../02-decisions/adr/ADR-0066-redis-admission-gate.md)

**결론: 요청 스레드 CPU는 단일 메서드에 몰리지 않는다. 상위 leaf는 2.25% 이하이고, 스택 기준으로 보안 필터 81.5%, Micrometer 23.1%, JSON 9.9%, JDBC 7.7%, 위치 client 5.2%가 겹친다. 409 거절 경로는 precheck 3.8%, reject 5.3%, OrderException leaf 0.2%로 CPU hotspot이 아니다. admitted 위치 호출의 SocketTimeout 623건이 p99와 dropped를 지배한다.**

## 문제

EXP-156의 SKU 10개 조건은 완료 1,916.5/s였지만 앱 CPU가 paired 최대 237.1%, VU 6,000 조건 최대 303.6%였다. precheck 다중 SKU 경로의 CPU가 요청 처리, 409 거절, 보안 필터, JSON, admitted 위치 예약, GC/JIT/JFR 오버헤드 중 어디에 쓰이는지 JFR로 분해한다.

## 질문

1. `jdk.ExecutionSample` leaf 상위 메서드
2. 요청 스레드의 409 거절·admitted 예약 경로 비중
3. 보안 필터, Micrometer, JSON, Tomcat, 예외 생성 비중
4. GC pause·CPU throttling의 60초 window 점유 시간
5. 다음 최적화 후보와 A/B 검증 방법

## 측정 조건

- 하네스: `load-tests/run-hot-sku-coordinator.sh` 재사용, `JFR=1`
- `SKUS=10 STOCK=100 RATES=2000 DURATION=60s GATE=precheck GENERATORS=2 POLL=0`
- `ATLAS_ORDER_INVENTORY_RESERVATION_ASYNC_SUBMIT=false`, `MAX_VUS=3000`, `PRE_VUS=`, `K6_MEM_LIMIT=3g`
- 앱 1대 3 CPU/2g, 위치 1대 1 CPU, 주문 DB 2 CPU, 위치 DB 1 CPU, k6 2대
- JFR: `settings=profile`, `delay=25s`, `duration=100s`, 파일 `/results/hot.jfr`
- 측정 잠금 `measure-lock.sh` 단독 실행
- 시작/끝 load1: 5.25 → 10.84. 같은 시간 다른 `atlasexp` 스택 0건

## 실행 결과 (프로파일 조건)

| 항목 | 값 |
|---|---:|
| 완료 | 1,718.4/s |
| dropped | 16,884 (14.1%) |
| 201/409 | 1,000 / 102,100 |
| p95 / p99 | 1,944.4 ms / 3,588.2 ms |
| 앱 CPU 평균/최대 | 225.8% / 320.2% |
| 위치 CPU 평균/최대 | 30.1% / 49.4% |
| 주문 DB CPU 평균/최대 | 59.4% / 86.7% |
| Hikari pending 최대 | 26 |
| Hikari timeout | 5 |
| nonterminal | 0 |
| 재고 불변식 | `available=0`, `reserved=1,000`, `claimed=0` |

- JFR 기록 overhead·끝 load1 10.84: EXP-156 비프로파일 팔(1,916.5/s, dropped 4.2%, p95 495.4 ms)과 성능 비교 제외
- 프로파일 분포용 조건, 네 기준 판정 조건 아님

## 프로파일 모집단

- `jdk.ExecutionSample` 3,684건, 기록 100초
- 요청 스레드 `http-nio-0.0.0.0-8080-exec-*`: 3,382건 (91.8%)
- 관리 포트 `8081-exec-*`: 37건 (1.0%)
- 나머지 thread: 265건 (7.2%, JFR scheduler, JIT, GC, poller 등)
- `jfr view hot-methods` 상위 leaf

| Method | Samples | Percent |
|---|---:|---:|
| `java.util.concurrent.ConcurrentHashMap.get` | 79 | 2.14% |
| `java.util.HashMap.getNode` | 70 | 1.90% |
| `org.springframework.web.filter.OncePerRequestFilter.doFilter` | 47 | 1.28% |
| `ConcurrentHashMap.putVal` | 42 | 1.14% |
| `ServletRequestWrapper.getAttribute` | 39 | 1.06% |
| `ThreadLocal$ThreadLocalMap.getEntryAfterMiss` | 36 | 0.98% |
| `StringLatin1.regionMatchesCI` | 35 | 0.95% |
| `Http11OutputBuffer.write` | 32 | 0.87% |
| `ArraysSupport.mismatch` | 31 | 0.84% |
| `ObjectUtils.nullSafeEquals` | 29 | 0.79% |

- 3% 이상 leaf 0건. 상위 10개 합계 약 12.0%
- 요청 스레드 집계 leaf 순위 동일

## 컴포넌트 존재 비중 (요청 스레드 3,382건)

스택에 해당 문자열이 한 번이라도 있는 샘플의 비중이다. 합계가 100%가 아니며, 중첩 호출을 각각 센다.

| 컴포넌트 | 샘플 | 비중 |
|---|---:|---:|
| servlet/Tomcat | 3,357 | 99.3% |
| Spring web/DispatcherServlet | 3,100 | 91.7% |
| Spring Security | 2,755 | 81.5% |
| Micrometer/Observation | 780 | 23.1% |
| `LocationReservationServiceImpl` | 670 | 19.8% |
| JSON(Jackson) | 335 | 9.9% |
| Hibernate/JDBC | 261 | 7.7% |
| `HttpLocationClient` | 177 | 5.2% |
| `rejectIfAdmissionExhausted` | 179 | 5.3% |
| `PrecheckStockAdmissionControl` | 130 | 3.8% |
| Logback/SLF4J | 47 | 1.4% |
| `OrderException` | 7 | 0.2% |
| JFR event writer | 12 | 0.4% |

- Spring Security: 거의 모든 요청 통과, 존재 비중 상위; CPU leaf 특정 필터 집중 0
- 409 거절 경로: precheck 3.8%, reject 5.3%, `OrderException` leaf 0.2%; `conflictWithoutStackTrace` 적용 뒤 예외 생성 CPU hotspot 아님
- admitted 위치: `HttpLocationClient` 5.2%, CPU 비중 5.2%; 아래 timeout이 tail 지배

## 예외, GC, throttling

| 항목 | 값 |
|---|---:|
| GC pause 횟수 | 43 |
| GC pause 총합 | 1.42s |
| GC median / P95 / max | 21.9 ms / 184 ms / 236 ms |
| CPU throttled slice | 168 / 1,158 |
| CPU throttled time | 22.5s |

- `jdk.JavaExceptionThrow` 상위: `InvocationTargetException` 9,003, `OrderException` 6,574, `SocketTimeoutException` 623, `EOFException` 183, `NoSuchElementException` 63
- `OrderException` 6,574: stack trace를 끈 409 제어 흐름, CPU leaf 0.2%와 일치
- `SocketTimeoutException` 623: admitted 1,000의 62.3%, 위치 호출 timeout의 p99·dropped 기여 후보
- GC 총 1.42s: 100초의 1.4%; throttled 22.5s는 JFR overhead와 부하 중첩 값, 비프로파일 고정 비용 일반화 제외

## 해석

- 앱 CPU: 단일 hotspot 아님; servlet, security, JSON, JDBC, metrics 넓은 분포, 단일 메서드로 2,000/s 격차 제거 근거 0
- 409 예외: 이 조건 기여 소(`OrderException` leaf 0.2%, `fillInStackTrace` 상위 leaf 0)
- 보안/Micrometer: 스택 존재 비중 큼; `SecurityObservationConfiguration`은 filter chain 요청 관측 off, authn/z만 유지, 추가 제거는 authn/z A/B 검증
- JSON 9.9%: 409 응답 body·actuator scrape 혼합, 거절 body 단순화는 별도 A/B
- admitted 623 timeout: CPU보다 tail 문제; 위치 CPU 최대 49.4%로 포화 아님, timeout, 연결 재사용, 동시성 검토 대상
- 앱 CPU 최대 320.2%: 3코어 한도; JFR 제외 실제 한계는 EXP-156 237.1~303.6% 범위

## 다음 최적화 후보

1. 인증·인가 observation A/B: `SecurityObservationSettings`에서 authn/authz 관측을 끈 조건과 비교, 효과 `추가 검증`
2. 409 응답 JSON 단순화: error body 필드와 `ProblemDetail` 생성 비용 비교, 효과 `추가 검증`
3. 위치 호출 timeout·연결 재사용: `SocketTimeoutException` 623건의 timeout 분포와 keep-alive 재사용 확인, 효과 `추가 검증`
4. GC/throttling: 힙·GC 설정 변경 없이 현재 43 pause/1.42s의 기여 분리, 효과 `추가 검증`
5. JFR overhead 분리: 같은 조건 JFR on/off paired, 효과 `추가 검증`

## GUI 캡처

- 도구: Docker `grafana/pyroscope:1.17.0` (호스트 설치 0건), Docker `mcr.microsoft.com/playwright:v1.50.0-noble` Chromium
- 원자료: JFR `jdk.ExecutionSample`을 5초 구간 folded profile로 변환해 Pyroscope `/ingest?format=folded`로 적재
- 시간 범위: `from=1796627820`, `until=1796627900` (2026-12-07 16:17:00~16:18:20 KST)
- 화면: 1920×1080, deviceScaleFactor 2, Pyroscope UI의 Top Table과 Flame Graph
- 상단 시계열: folded 적재의 샘플별 timestamp 부재로 빈 구간 발생; 프로파일 내용 영역만 캡처, 정확한 시간 범위는 위에 기록
- HTML 표, 직접 그린 차트, 합성 이미지 0건

![EXP-157 Pyroscope Top Table](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1085/exp157-pyro-table.png)

![EXP-157 Pyroscope Flame Graph](https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1085/exp157-pyro-class-flame.png)

- `exp157-pyro-table.png`: 3840×1576, sha256 `d34dd8bcb16bfd49060f5abc64eeb1026e66c511dc4ba010ac6da5a5f074f6ab`
- `exp157-pyro-class-flame.png`: 3840×1680, sha256 `1a6d06cdb08e55b8db7e31dbf49163046176ba6e557517836118d2b4b1974640`
- `app.jfr`: 11 MB, sha256 `22f69a0af4223609f0109793a963ce222588d2257e5ed627b12ab2ad9b165142`
- 캡처 시각: 2026-12-07 16:42 KST. 원자료와 스크린샷은 저장소 밖 측정 디렉터리에 보관

## 한계

- 조건당 n=1. JFR on/off paired 아님
- JFR overhead: 처리량, CPU, dropped가 비프로파일 조건과 다름, 분포 해석 전용
- 시작/끝 load1 5.25 → 10.84, 중간 load 시계열 0건
- `jdk.ExecutionSample`: wall-clock 표본, CPU 시간 비율과 완전 일치 아님
- 스택 존재 비중: 중첩 호출 각각 집계, 합계 100% 아님
- folded 적재: 샘플별 timestamp 부재, Pyroscope 시계열 5초 합산점, 상단 차트 캡처 제외
- Pyroscope UI: 긴 메서드명 box 폭 절단, 전체 이름은 Top Table과 JFR hot-methods 표에 기록
- GUI 캡처: Docker Chromium; 원자료 JFR은 호스트 JDK 25 `jfr` 도구로 읽기

## 검증 상태

- JFR 100초, 요청 스레드 3,382 samples: `측정`
- 상위 leaf 2.25% 이하: `측정`
- 보안 81.5%, Micrometer 23.1%, JSON 9.9%, JDBC 7.7%: `측정`(스택 존재 비중)
- 409 경로 CPU 비중: `측정`(precheck 3.8%, reject 5.3%, OrderException 0.2%)
- SocketTimeout 623건: `측정`
- GC 43회 1.42s, throttled 22.5s: `측정`
- 최적화 효과: `추가 검증`
