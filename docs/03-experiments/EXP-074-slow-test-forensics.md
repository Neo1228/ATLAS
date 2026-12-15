# EXP-074: 앱 테스트 대기 구간 정체와 간헐 실패 원인

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `-`, VU `-`, S/P `-`

- 질문 1: EXP-069 잔여 사실의 정체
  - 같은 클래스의 2~4초와 22~35초 교차
  - 클래스 시간 합의 절반이 테스트 메서드·Spring 기동 밖
- 질문 2: `LocationFaultConvergenceIntegrationTest`의 CI 3회 실패 원인
  - 테스트 대기 부족 대 수렴 결함
- 상태: 조사와 테스트 코드 수정, 시간 측정은 로컬(8 vCPU Mac, Colima) 값, CI 러너는 `운영 게이트`(GitHub 호스티드 러너 실행 필요, 수용 기준 = fork 2·shard 값)
- 날짜: 2026-11-24
- 관련: Issue #608, [EXP-069](EXP-069-ci-shard-imbalance.md), [EXP-030](EXP-030-ci-build-duration.md), [ADR-0070](../02-decisions/adr/ADR-0070-parallel-backend-ci.md)

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능·장애) |
| rate | 미해당 |
| VU/thread | 미해당 |
| duration | - |
| dataset | 115 test classes |
| 공식 | 공식 미적용 (부하 0건) |
| 판정 | EXP 결론 참조 |
| 한계 | Forensics; local timing, CI unverified |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 한 줄 결론

- 비싼 구간 정체: 스레드 덤프로 확정
- 메커니즘: 끝난 클래스의 Spring 컨텍스트가 캐시에 잔류
  - 그 컨텍스트의 `@Scheduled` 작업이 사라진 컨테이너 DB에서 Hikari `getConnection`(기본 30초) 대기
  - 테스트 워커는 그 컨텍스트의 일시 정지, 퇴출, 종료 순간 작업 종료 대기
- 수정: 클래스 종료 때 컨텍스트를 바로 닫는 리스너 1개
  - 클래스 시간 합: 약 390초 → 225초
  - 최대/최소 편차: 0.65초 → 0.15초
- 간헐 실패: 로컬 재현(base 5/930, 수정 0/930)
  - 원인: 테스트가 한 번만 부르고 끝내는 호출을 실제 호출자는 재호출
- 제품 결함 여부: 미확정(아래 절)

## 방법: 재현 하네스(저장소 밖 `$TMPDIR/slow`)

- 대상: `:atlas-application:test`를 fork 1개로 실행
- 기록: 같은 시각의 클래스 시작·종료와 스택
- 하네스 위치: 저장소 미포함(실험 도구, CI 불필요)
- Gradle init script 수집 항목
  - 클래스 시작, 종료 시각(ms)
  - 테스트 JVM(`Gradle Test Executor`)의 `jcmd <pid> Thread.print`, 2초 간격(덤프 자체 0.13~0.27초)
  - `docker ps` 수, load average, PostgreSQL 컨테이너의 `pg_stat_activity`
- 실행 조건: 전역 잠금(`$TMPDIR/atlas-fullcheck.lockdir`) 아래 `--no-build-cache`, load는 시작→끝 기록
- 집계: 스레드 이름, Test worker 스택 단계 분류(시간 = 덤프 간격 근사)는 스크립트

## 비싼 구간의 정체(스레드 덤프 증거)

- 기준 실행 `base1`(fork 1, 클래스 115개)
  - `SellerOrderDiscoveryIntegrationTest`: 22초, 테스트 메서드는 0.3초
  - 그 22초 동안 모든 덤프에서 Test worker는 컨텍스트 캐시 안

```text
"Test worker" #3 ... TIMED_WAITING (parking)
  at java.util.concurrent.CountDownLatch.await(CountDownLatch.java:276)
  at org.springframework.context.support.DefaultLifecycleProcessor$LifecycleGroup.stop(DefaultLifecycleProcessor.java:654)
  at org.springframework.context.support.DefaultLifecycleProcessor.stopBeans(DefaultLifecycleProcessor.java:448)
  at org.springframework.context.support.DefaultLifecycleProcessor.onPause(DefaultLifecycleProcessor.java:330)
  at org.springframework.context.support.AbstractApplicationContext.pause(AbstractApplicationContext.java:1602)
  at org.springframework.test.context.cache.DefaultContextCache.pauseIfNecessary(DefaultContextCache.java:313)
  at org.springframework.test.context.cache.DefaultContextCache.pauseOnContextSwitchIfNecessary(DefaultContextCache.java:293)
  at org.springframework.test.context.cache.DefaultContextCache.put(DefaultContextCache.java:213)
  at org.springframework.test.context.cache.DefaultCacheAwareContextLoaderDelegate.loadContext(...)
```

- 같은 덤프의 이전 클래스 컨텍스트 스케줄러 스레드(발췌)

```text
"atlas-scheduler-4" ... TIMED_WAITING (parking)
  at java.util.concurrent.SynchronousQueue.poll
  at com.zaxxer.hikari.util.ConcurrentBag.borrow
  at com.zaxxer.hikari.pool.HikariPool.getConnection
  at org.springframework.jdbc.core.JdbcTemplate.queryForObject
  at com.atlas.settlement.repository.SettlementPayoutRepository.negativePayableExposure
  at com.atlas.settlement.service.impl.SettlementPayoutServiceImpl.riskSnapshot
```

- 일시 정지 단계 덤프 26개 전부: 이 스케줄러 스레드가 같은 위치
- 다른 비싼 구간: `DefaultContextCache.evictLruContextIfNecessary → HikariDataSource.close → HikariPool.shutdown → awaitTermination`(퇴출 컨텍스트의 풀 종료)
  - EXP-069 H4 기각("캐시가 찼다")의 반증: 캐시 32 도달 전에도 컨텍스트 생존
  - 퇴출 단계 덤프 12개: `HikariPool-N:connection-adder`의 죽은 DB 재연결 대기 스택 169회
- 누적(`base1`, 풀 수는 서로 다른 `HikariPool-N` 이름 수)
  - 클래스 순번 15: Hikari 풀 10개, 스레드 129개
  - 클래스 순번 120: 풀 31개, 스레드 355개
  - 순번 120의 내역: `atlas-*` 스케줄러 스레드 124개, `HttpClient-SelectorManager` 87개
  - 클래스 경과에 따른 단조 증가
  - 로그: `HikariPool-N - Failed to validate connection`이 풀 8개에서 5~10회씩
- JVM 종료 시 같은 현상
  - `base1`: 마지막 클래스 뒤 약 78초, Test worker의 종료 훅이 남은 컨텍스트 종료
  - CI 로그(run 45348273434, shard 4개): `ionShutdownHook` 로그 구간 31~63초
  - 이 시간은 클래스 시간 합에서 제외, shard step 시간에는 포함
- 컨테이너: `@Container static`이라 클래스 종료 시 소멸
  - DataSource URL은 `@DynamicPropertySource`로 그 컨테이너 지시 → 다른 클래스 재사용 불가
  - 캐시 잔류 컨텍스트: 어떤 클래스에도 무용
  - 규모: 앱 테스트 클래스 120개 중 `@SpringBootTest`+static `@Container` 52개

## 가설과 실험(한 번에 하나, 같은 하네스)

| 가설 | 바꾼 것 | 결과 | 판정 |
| --- | --- | --- | --- |
| H5. 일시 정지(Spring 7.0 context pausing)의 죽은 DB 스케줄러 대기 | `-Dspring.test.context.cache.pause=never` | 정지 0초, 벽시계 동일 | 일부 지지: 증상 이동 |
| H6. 대기 시간은 Hikari `connectionTimeout`(30초) | `spring.datasource.hikari.connection-timeout=3000` | `JdbcExpirySweepLockRepositoryTest` 34 → 2초 | 지지 |
| H7. 막히는 작업은 `PayoutRiskMetrics.refresh` | 그 `@Scheduled`의 initial-delay, poll-interval을 24시간으로 | 클래스 합 274초, 정지 0초(`D1`, 1회) | 지지(표본 1회) |
| H8. 클래스 종료 시 컨텍스트 종료 | `ContainerBoundContextCloser`(아래) | 클래스 합 223, 226, 226초 | 지지 |

- H5 상세: 정지 단계 107, 89초 → 0초
  - 클래스 합 411, 367 → 298, 293초
  - 퇴출 단계 38 → 73초, 종료 단계도 증가
  - 벽시계 거의 동일(500, 447 → 439, 470초)
- H6 상세: 클래스 합 275, 266초, 벽시계 349, 342초
  - 공백이 시간 제한에 비례해 감소
- H8 상세: 벽시계 230, 232, 232초
- H7 근거: 스택의 `riskSnapshot` 호출자와 `PayoutRiskMetrics.refresh`의 일치
- H7·H6 공통 구조
  - 컨텍스트 수명 > 컨테이너 수명
  - 10초 뒤부터 30초 간격 작업이 죽은 DB를 두드림 → 풀 대기 30초
  - 그 순간 워커 스레드의 컨텍스트 접근 → 동시 대기
  - 비싼 클래스 판정: 직전 컨텍스트의 작업 대기 여부에 따라 실행마다 변동
  - EXP-069 사실 5(같은 클래스 2초와 32초 교차)의 설명
- 기각: EXP-069 H2(fork CPU 경쟁), EXP-069 H4(캐시 한도 32)
- `가정`: 스케줄러 풀 종료 대기는 `waitForTasksToCompleteOnShutdown(true)`+10초(설정 확인)
  - 대기 중 정확한 잠금(스케줄러 `stop`의 10초 대 풀 종료)은 `설계상 제외`(라이브러리 소스 확인 범위 밖, 덤프 스택까지만 확인)

## 수정: 클래스 종료 시 컨텍스트 종료

- `ContainerBoundContextCloser`: 테스트 `TestExecutionListener`, `META-INF/spring.factories` 등록
- 동작: `afterTestClass`에서 테스트 클래스(와 상위 클래스)에 static `@Container` 존재 시 `markApplicationContextDirty(EXHAUSTIVE)`
  - 결과: 컨텍스트를 캐시에서 제거하고 종료
  - 조건: 컨테이너 생존 중 종료 → 풀 정상 종료
- 어노테이션 순서 정리: `@SpringBootTest`, `@Testcontainers` 순서 4개 클래스
  - `AccountAuthenticationIntegrationTest`, `CatalogIntegrationTest`, `ProductCategoryHierarchyIntegrationTest`, `PayPalReportMatchQueryIntegrationTest`
  - 변경: 나머지 48개와 같은 `@Testcontainers`, `@SpringBootTest` 순서
  - 근거: JUnit 확장 `afterAll`의 등록 역순 호출
- `main` 코드: 무변경
- 버린 대안
  - 전역 `pause=never`: 증상 이동뿐(H5)
  - `connectionTimeout` 3초: 대기 감소, 풀·스케줄러 스레드 누적, 의미 있는 연결 실패도 3초에 절단(H6은 원인 확인용)
  - 모든 클래스 `@DirtiesContext`: 9개 클래스에 이미 존재, 호출 규칙은 사람 판단
  - 리스너 채택: 규칙 1개로 차단, `@Container static` 클래스 한정 → 컨테이너 없이 컨텍스트 공유 테스트 무영향

### 전후 측정(같은 하네스, fork 1, 전역 잠금)

- 실행 조건: `--no-build-cache`, 각 실행은 전역 잠금 아래

| 실행 | 벽시계(초) | 클래스 합(초) | 15초 초과 클래스 | 최대 클래스(초) | Split | JdbcExpiry | LocFault | 일시 정지 단계(초) | 최대 Hikari 풀 | load 시작→끝 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| A1 기준 | 500 | 411 | 6 | 34.1 | 13.1 | 34.1 | 18.2 | 107 | 32 | 3.68→2.41 |
| A2 기준 | 447 | 367 | 6 | 34.3 | 12.1 | 34.3 | 18.4 | 89 | 32 | 2.80→3.42 |
| F1 수정 | 230 | 223 | 1 | 17.3 | 7.7 | 1.6 | 14.3 | 0 | 1 | 14.80→5.67 |
| F2 수정 | 232 | 226 | 1 | 17.1 | 7.7 | 1.6 | 14.2 | 0 | 1 | 5.67→5.11 |
| F3 수정 | 232 | 226 | 2 | 17.2 | 9.2 | 1.7 | 15.4 | 0 | 1 | 5.11→4.96 |

- 기준 A: 2회뿐(3회째는 다른 측정에 장비 이관으로 중단)
- 실행 간 최대-최소 차이 평균
  - 기준: 0.65초(최대 30.7초, `PoolExhaustionResponseIntegrationTest`)
  - 수정: 0.15초(최대 1.5초)
  - 기준 표본 2개 → 분산 추정 거침
- `base1`(리스너, init script 이전 첫 전체 실행): 클래스 합 328초, 벽시계 약 410초
  - `base1`과 A1, A2 사이 100초 가까운 차이 → 기준 자체의 변동, EXP-069와 동일
  - 수정 후 세 실행: 합 223~226초로 수렴
- 실험 H5~H8의 나머지 값
  - B1, B2: 합 298, 293
  - C1, C2: 275, 266
  - D1: 274
- 수정 후 15초 초과 클래스: `LocationReservationServiceIntegrationTest`(17초), `LocationFaultConvergenceIntegrationTest`(14초), `BuyerFlowIntegrationTest`(14초)
  - 이쪽은 테스트 메서드 시간이 대부분
- 수정 F 세 실행: 시작 시 load 14.8(직전 CPU 점유 실험 직후)
  - 오염 속에서도 수정 쪽 우세, 조건은 불완전 동일
  - 값은 로컬 8 vCPU, CI 러너(ubuntu-latest)는 `운영 게이트`(GitHub 호스티드 러너 실행 필요)
  - CI 감소분: 추정(CI 종료 훅 31~63초와 shard 편차의 동일 원인은 정황까지만)
- 수정 후 `:atlas-application:test` 전 실행: 실패 0건

## 수렴 테스트 간헐 실패

### CI 세 실행의 공통점

- 대상: `LocationFaultConvergenceIntegrationTest`
- 아티팩트: `test-results-app-3` 확인

- 실행 3건
  - 45181797918(main 2026-11-23 13:13)
  - 45231697943(main 17:48)
  - 45342680146(PR #578, 2026-11-24 06:46)
- 공통 shard: `Application tests (3/4)`
- 공통 실패: `concurrentClaimAndCancelOnTheSameWorkflowNeverDiverge(boolean) faulty=true`의 311번 줄 단언
  - 단언: `[order holds stock the location does not] expected: 0 but was: 1`
- 세 실행 공통 상태: `in_flight_after_recovery=0`, `thrown=0`, `orphan=0`, `dangling=1`
  - 예: `states={CANCELLED=37, CLAIMED=2, RESERVED=1}`
- 해석: 복구 루프 400회 소진 아님(inFlight는 이미 0), 테스트 시간 정상 범위(1.1~1.3초)
- 같은 파일 다른 8개 테스트: 통과

### 로컬 재현

- 기준: main `8f41d0e7` + 실패 시 DB 상태·두 location 요청 이력 진단 출력 + `faulty=true` 반복(30회, 300회)
- 변경: 반복 횟수만, 로직 그대로
- 결과: R0 1/30, RB1 0/300, RB2 1/300
  - RBH 3/300(CPU 점유 프로세스 8개, load 7→20)
  - 합계 5/930
- 실패 형태: 모두 동일

```text
DANGLING claimOutcome=PENDING order=RESERVED a=CLAIMED b=RESERVED workflow=RESERVED attempts=1 error=INVENTORY_HTTP_503
  commands=...01:CLAIMED,...02:RESERVED
HISTORY A [reservations:OK 201, claim:OK 200]
HISTORY B [reservations:OK 201, claim:HTTP_503]
```

- 실패 경로
  - claim이 location A에 적용, B에서 503 수신 → `PENDING` 반환
  - workflow는 `RESERVED` 잔류
  - 같은 시각 cancel 2건: 효과 0
- 근거: `LocationReservationRepository.requestCancellation`은 claim 호출 중 lease를 미탈취(코드 주석: claim 결과 기록 뒤 취소가 claim을 rollback)
- 이후: 장애 주입 중단, 테스트의 cancel 재전송 없음 → 감사 `dangling=1` 집계

### 분류

- 테스트 대기 부족 아님: 400회 루프가 inFlight 0으로 종료, 타임아웃 증가 무효 → 타임아웃 무변경
- 테스트의 호출자 재시도 누락
  - 실제 호출자 2곳
    - `CheckoutPaymentServiceImpl.claimRemoteInventory`: PENDING이면 결제 상태 유지
    - `finishRemoteCancellation`, `CheckoutFinalizationServiceImpl.compensate`: cancel 응답 비종결 시 미종료 반환
  - 호출자 구조: 종결 실패 시 체크아웃 상태 유지, 나중에 재호출
  - 테스트: 각 호출 1회 전송 후 종료
- 수정: 미종결 claim, cancel의 최대 20라운드 재전송(복구 루프 `recoverDue`와 같은 25ms 간격)
  - 결과: 0/930(RF1 0/300, RF2 0/300, CPU 점유 RFH 0/300)
- 통계: 기준 5/930 대 수정 0/930
  - 근거: 같은 신호, 같은 메커니즘
  - 한계: 표본 작음, 기준 실행 간 변동(0/300과 3/300)

### 제품 결함 가능성(미확정, 보고)

- 전제: "호출자가 항상 다시 부른다"
- 확인: 두 호출자의 비종결 응답 반환(코드)
- `추가 검증`: 체크아웃 상태 기계의 전 경로 claim/cancel 재구동(특히 `CANCEL_PENDING` 체크아웃의 재시도 주체, Issue #608)
- 잔류 상태: 한 location만 claim, cancel 무시된 workflow가 `RESERVED`인 동안 재고는 한 location에서 `CLAIMED` 점유
- 재시도 주체 부재 시: 제품 결함
- 후속 제안: "claim 중 lease로 무시된 cancel의 `CANCEL_PENDING` 기록, claim 종료 후 복구 워커 처리" 확인

## 한계와 약한 곳

- 시간 값: 8 vCPU Mac(Colima VM 8 vCPU, 12.6GiB) fork 1개
  - CI(ubuntu-latest, `ATLAS_TEST_FORKS=2`, shard): `운영 게이트`(러너 실행 필요, 수용 기준 = 로컬 대비 클래스 합·종료 훅)
  - 종료 훅 31~63초: CI 로그의 정황, 동일 원인 미증명
- 표본: 기준 A 2회, H6과 H7(C, D) 2회와 1회
  - "최소 3회" 충족: 수정 F만
  - H7: 표본 1회 → 확정 대신 일치
- load: 다른 에이전트의 Docker, Gradle 작업과 겹침 여지
  - 전역 잠금으로 Gradle 직렬화, load는 2.4~5.7 변동
- `PayoutRiskMetrics` 유일 막힘 작업: 미증명(스택 관측 대상, 그 작업 중지 실험 D1의 정지 단계 0)
- `ContainerBoundContextCloser`: 클래스 간 컨텍스트 캐시 재사용 차단
  - 적용 범위: 이미 재사용 없던 컨텍스트(서로 다른 컨테이너 URL)
  - 향후 JVM당 1회 컨테이너 공유 클래스: 리스너가 이점 제거 → 조건(static `@Container`) 재검토
- 일시 정지: Spring Framework 7.0 신규 기능(공식 문서 확인)
  - 적용 기간: Spring Boot 4.1.2, Spring Framework 7.0.9 사용 동안

## 롤백

- 삭제 대상: `META-INF/spring.factories`와 `ContainerBoundContextCloser*.java` → 원래 동작 복귀
- 독립 롤백: 어노테이션 순서 4곳, `LocationFaultConvergenceIntegrationTest`의 재시도, 진단 출력
- 다른 테스트의 컨텍스트 종료 의존 시: 해당 클래스만 실패(전체 실행에서 미발견)

## 검증 상태

- 로컬 시간 값: `측정`(같은 하네스, fork 1, 기준 A 2회 / 수정 F 3회)
- 정체 메커니즘: `측정`(스레드 덤프, 일시 정지 단계 26개 전부 동일 스택)
- 간헐 실패 재현: `측정`(기준 5/930, 수정 0/930)
- CI 러너 시간: `운영 게이트`(GitHub 호스티드 러너)
- 재시도 주체 전 경로: `추가 검증`(Issue #608)
- 제품 결함 판정: `가정`(호출자 재호출 전제, 재시도 주체 부재 시 결함)
