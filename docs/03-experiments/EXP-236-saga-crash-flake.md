# EXP-236: saga crash 시험 간헐 실패 원인

- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md) — rate `N/A(요청률 개념 0건, 상태 공간 열거)`, VU `1 thread(결정적 재생)`, S/P `S0/P0`
- 상태: 기전 확정(증폭 재현과 대조군), 수정과 회귀 시험 반영, 수정 뒤 반복 실행 통과, 자연 조건 재현 0회
- 날짜: 2026-12-18
- 관련: [EXP-186](EXP-186-saga-crash-point-enumeration.md), [EXP-231](EXP-231-process-manager-cutover-load.md), [ADR-0218](../02-decisions/adr/ADR-0218-process-manager-cutover-gate-result.md), [#1364](https://github.com/Neo1228/ATLAS/issues/1364), PR #1408의 CI run 50210586910

## 트래픽 가정

| 항목 | 값 |
|---|---|
| 프로필 | S0/P0 (기능 시험의 간헐 실패 조사) |
| rate | 미해당 (요청률 개념 0건) |
| VU/thread | 시험 스레드 1개, 재현 조건에서는 process manager scheduler 스레드 4개가 같은 행을 경합 |
| duration | class 전체 1회 약 50~75초, 지점 하나만 재생하는 필터 run 약 11초 |
| dataset | seller 1, SKU 1, 지점마다 새 fixture, `CANCEL_AFTER_APPROVAL_LOCAL` 68 지점(경계 34개, 앞뒤) |
| 공식 | 공식 미적용 (용량 산출 0건) |
| 판정 | 실패 서명 일치, 대조군 통과, 수정 뒤 반복 통과 |
| 한계 | 단일 호스트, 자연 조건 재현 0회, 기전은 증폭 조건에서만 재현 |
| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |

## 질문

- 사건: PR #1408의 CI run 50210586910 시도 1, job `Application tests (2/4)`
  - `SagaCrashLocalInventoryIntegrationTest > everyBoundaryConvergesWhenOnlyWorkersRecover() > CANCEL_AFTER_APPROVAL_LOCAL`이 `SagaCrashEnumerationBase.java:318`의 `AssertionError`로 1회 실패
  - 같은 run의 시도 2는 통과
- 질문 1: 어느 crash 지점에서 어떤 상태가 남았는가
- 질문 2: 원인이 운영 코드(worker 순서, lease 시각, sweep 순서)인가, 하네스의 가정인가
- 질문 3: 같은 class의 이전 실패가 있는가

## 사건 기록

Gradle 로그의 실패 줄은 `java.lang.AssertionError at SagaCrashEnumerationBase.java:318`뿐이고 메시지가 없다. 메시지 전문은 시도 1 artifact `test-results-app-2`의 JUnit XML에서 읽었다.

| 항목 | 값 |
|---|---|
| 결과 | `167 tests completed, 1 failed, 2 skipped`, 실패 class 43.1초 |
| 실패 지점 | `CANCEL_AFTER_APPROVAL_LOCAL`, variant `V1_WORKERS_ONLY`, 경계 `25/BEFORE` |
| 경계 내용 | `DB_COMMIT [payment_attempt, payment_recovery_job] @ PaymentServiceImpl.finalizePhase <- performPhase` (void 결과 저장 직전) |
| 결과 행 | 수렴 라운드 0, 재요청 0, 복구 중 경계 7개, 295 ms |
| 남은 상태 | checkout과 order `CANCEL_PENDING`, attempt `VOID_PENDING`(authorization active), job `PROVIDER/PENDING`, pool `reserved=1` |
| 위반 | I1(종료 상태 아님), I2(재고 보존), I7(풀리지 않은 lease 1건), I8(재생 때 상태 변경과 `POST .../void x1`) |

- 이상 1: 수렴 라운드 0과 경계 7개는 "일이 없는 라운드 한 번"의 값. 일이 남지 않은 마지막 경계 근처 6개 지점(시나리오당 2개)이 같은 값(라운드 0, 경계 7)
- 이상 2: 라운드가 끝난 시점에 attempt는 `VOID_PENDING`, job은 `PENDING`이고 lease도 남아 있는데 수렴으로 판정
- 이상 3: 곧바로 이어진 재생(I8)에서 void 호출 1건과 상태 변경이 관찰. 시험 스레드가 일하지 않는 사이 다른 실행자가 void를 보내는 중이었다는 신호

## 가설

| ID | 가설 | 사전 예측 | 반증 조건 |
|---|---|---|---|
| H1 | 하네스 컨텍스트에 살아 있는 process manager scheduler 스레드가 되감기로 due가 된 `checkout_payment_process` 행을 먼저 잡고 void를 보내는 중에, 시험 스레드의 라운드가 "변화 없음"으로 종료 | 증폭 조건에서 사건과 같은 서명 재현, scheduler를 끄면 소멸 | 증폭 조건 재현 0건, 또는 scheduler를 꺼도 재현 |
| H2 | 운영 코드의 worker 순서나 lease 시각 결함 | scheduler를 꺼도 같은 지점 실패 | scheduler를 끈 조건에서 25/BEFORE 정상 수렴 |
| H3 | 시험 스레드 안의 시간 의존(sleep, 고정 대기) | 하네스에 대기 코드 존재 | 하네스 `Thread.sleep` 0건 |

- H3은 코드 검색으로 먼저 기각: `crash` 패키지의 `Thread.sleep` 0건, 수렴 판정은 상태 지문과 외부 호출 수 비교
- 가설은 CI 결과 행의 서명과 코드 독해로 세웠고 증폭 실행은 그 뒤. 사전 등록 커밋 0건

## 조건

- 코드: 이 worktree의 기준 `079a4633`(PR #1408 병합 커밋, CI 실패 run은 병합 전 head). 시험은 `SagaCrashLocalInventoryIntegrationTest`와 `SagaCrashRemoteLocationIntegrationTest`(둘 다 `SagaCrashEnumerationBase` 상속)
- 환경: macOS arm64 11 CPU, Colima, JDK 25, PostgreSQL Testcontainers, PayPal과 location은 프로토콜 수준 MockWebServer
- 측정 잠금: 성능 측정이 아니라 불변식 시험이므로 호스트 전체 잠금 미사용
- 하네스의 가정: 복구 worker를 시험 스레드가 동기로 호출하고, `CrashSwitch`는 시험 스레드(`owner`)의 경계와 외부 호출만 집계
  - 다른 스레드의 호출과 commit은 집계와 수렴 판정에서 관찰 0건
- 컨텍스트에 남아 있던 worker
  - `atlas.scheduling.enabled` 기본값이 켜짐이라 `CheckoutPaymentProcessScheduler`, `OrderPaymentProcessScheduler`, `RefundPaymentProcessScheduler`, `RefundPaymentPreparationScheduler`가 조건 없이 1초 주기(`fixedDelay`)로 가동
  - 하네스가 이미 끈 worker: payment recovery, PayPal 대조, webhook retry, 만료 poll(PT24H), 원격 location recovery
- 되감기: `rewind()`가 lease, backoff, provider 호출 claim을 3시간 앞당겨 모든 행을 한 번에 due로 전환. 그 순간 어느 스레드든 행을 선점
- 증폭 조건
  - 4개 scheduler의 poll 간격 `PT0.005S`(환경 변수 `ATLAS_CHECKOUT_PAYMENT_PROCESS_POLL_INTERVAL` 외 3개)
  - stub의 void 응답에 body delay 200 ms를 거는 임시 변경 4줄(저장소에 없음)
  - `ATLAS_CRASH_ONLY=CANCEL_AFTER_APPROVAL_LOCAL:25`로 사건 지점만 재생
- 시작 load1: 모든 run에 기록. 형제 작업이 호스트를 쓰고 있어 4.4~74.3으로 변동, 통과 여부는 호스트 부하와 무관한 불변식이라 그대로 사용

## 결과

### 조건별 반복 실행

| 조건 | 코드 | n | 실패 | 비고 |
|---|---|---|---|---|
| CI 시도 1과 2 | 수정 전 | 2 | 1 | 시도 1만 25/BEFORE 실패 |
| 자연 조건, LocalInventory class 전체 | 수정 전 | 10 | 0 | 시작 load1 4.9~9.8 |
| void 지연 200 ms, poll 기본 1초, 25번 지점 | 수정 전 | 10 | 0 | 시작 load1 4.4~9.6 |
| poll 5 ms, void 지연 없음, 25번 지점 | 수정 전 | 3 | 0 | 25/BEFORE의 복구 중 경계가 22개에서 10~13개로 감소(scheduler가 일부 선점) |
| poll 5 ms와 void 지연 200 ms, 25번 지점 | 수정 전 | 11 | 10 | 서명 일치, 25/AFTER는 전부 통과 |
| 같은 증폭에 scheduler만 환경 변수로 차단 | 수정 전 | 6 | 0 | 라운드 1, 경계 22로 정상 |
| 같은 증폭, 25번 지점 | 수정 후 | 10 | 0 | 시작 load1 5.8~22.9 |
| 같은 증폭, LocalInventory class 전체 | 수정 전 | 1 | 1 | 위반 범위는 아래 |
| 같은 증폭, LocalInventory class 전체 | 수정 후 | 2 | 0 | 두 번째 run 시작 load1 56 |
| 자연 조건, `*SagaCrash*`(두 class) | 수정 후 | 4 | 0 | class마다 9/9, 시작 load1 10.4~24.1 |
| 자연 조건, LocalInventory class 전체 | 수정 후 | 10 | 0 | 시작 load1 6.2~64.2 |
| 같은 증폭, RemoteLocation class 전체 | 수정 전 | 2 | 2 | 열거 시험 실패 3건과 2건, 위반 범위는 아래 |
| 같은 증폭, RemoteLocation class 전체 | 수정 후 | 2 | 0 | 시작 load1 21.3~49.3 |

### 실패 서명 비교

| 항목 | CI 시도 1 | 증폭 재현(수정 전 10건 전부) |
|---|---|---|
| 지점 | `CANCEL_AFTER_APPROVAL_LOCAL 25/BEFORE` | 동일 |
| 수렴 라운드, 재요청, 복구 중 경계 | 0, 0, 7 | 0, 0, 7 |
| 남은 상태 | checkout과 order `CANCEL_PENDING`, attempt `VOID_PENDING`, job `PROVIDER/PENDING`, pool `reserved=1` | 동일 |
| 위반 문구 | I1 4건, I2, I7 lease 1건, I8 상태 변경과 `void x1` | 문구 전체 동일 |
| 소요 | 295 ms | 689~994 ms(void 지연 200 ms 포함) |

### 증폭 조건 수정 전 위반 범위

- 대상: LocalInventory class 전체 1회
- `CANCEL_AFTER_APPROVAL_LOCAL`: 22/AFTER, 23/BEFORE, 23/AFTER, 24/BEFORE, 24/AFTER, 25/BEFORE의 6 지점이 같은 서명으로 실패
  - 전부 void 호출이 진행 중인 구간(경계 22~25)
- `REFUND_LOCAL`: `crash points that never fired` 2건
  - scheduler 스레드가 단계를 먼저 가져가 시험 스레드의 경계 번호가 어긋난 결과
- 같은 조건의 수정 후 2회는 전부 통과
- RemoteLocation class 전체(같은 증폭, 수정 전 2회): `PAY_REMOTE`의 `never fired` 3건과 1건, `PAY_CLAIM_REJECTED`의 `never fired` 2건(1회차), `REFUND_REMOTE`의 준비 단계가 `PAID`에 도달하지 못한 실패(`PAYMENT_PENDING`, 2회 모두)
  - 수정 후 같은 증폭 2회는 전부 통과

### 이전 CI 실패 이력

- 범위: Backend CI 1000 run(2026-12-02~12-18) 중 실패했거나 재시도가 있었던 78 run, 실패 job 218건의 로그에서 `SagaCrash*` 실패 줄 검색
- 결과: 11 job에 `SagaCrash*` 실패 줄
  - 단일 지점 실패와 같은 서명(수렴 라운드 0, `VOID_PENDING`, I7, I8): 2 job. 이 사건과 run 50087334805의 RemoteLocation class `CANCEL_AFTER_APPROVAL_REMOTE 23/BEFORE`
  - 같은 부류의 앞선 사건: run 48441979515, 대조 worker의 PayPal 호출이 I8 집계에 혼입(하네스 코드 주석의 기록, artifact 만료로 직접 확인 0건, 해당 worker는 이미 꺼 둠) 1 job
  - 개발 중 브랜치에서 여러 지점과 여러 시험이 한꺼번에 실패한 8 job(run 49677882848, 49780120062, 49820600725, 50079394947)
    - 두 class에서 같은 모양으로 깨지는 결정적 회귀라 간헐 실패 분류에서 제외
    - 일부 행에 같은 서명이 섞여 있으나 귀속 0건
- 검색의 한계: 로그에 `SagaCrash` 줄이 없는 job과 만료된 로그(빈 로그 4건), 재시도로 가려진 시도는 포착 0건

## 해석

- 질문 1: 25/BEFORE는 void 결과 저장 직전. 그 상태(`VOID_PENDING`, provider 호출 claim, process lease)에서 복구가 시작되고 첫 라운드의 되감기가 모든 행을 due로 전환
- 질문 2: H1 성립, H2 기각
  - H1: 서명 일치 10/10, 대조군(scheduler 차단) 6/6 정상
  - H2: scheduler를 끈 조건에서 같은 지점이 정상 수렴(라운드 1, 경계 22), 수정 전 자연 조건 10회도 전부 통과. 운영 코드 변경 0건
- 기전
  1. 시험 스레드가 라운드를 시작하며 `rewind()`로 `checkout_payment_process`, `payment_recovery_job`, attempt claim을 모두 due로 전환
  2. 1초 주기의 `CheckoutPaymentProcessScheduler` 스레드가 `processes.claim`(원자적 갱신)을 먼저 성공. `resolveProviderVoid` 안의 PayPal void 호출과 여러 commit도 이 스레드 소속
  3. 시험 스레드의 `process()`는 claim 실패로 false 반환. `CrashSwitch`는 다른 스레드를 집계하지 않아 외부 호출 수와 crash 수 불변
  4. worker 한 바퀴 뒤 지문과 외부 호출 수가 그대로라 `settle()`이 라운드 1에서 "더 할 일 없음"으로 0을 반환
  5. 감사(I1, I7)는 scheduler 스레드의 void 진행 중 상태를 읽고, 이어진 재생(I8) 구간에 그 스레드의 void 응답과 commit이 떨어져 `x1`과 상태 변경으로 관찰
- 운영 의미: 두 실행자의 행 경합은 lease와 provider 호출 claim이 허용하는 설계된 동작. 이번 실패에서 운영 불변식 위반 증거 0건
  - 틀린 가정은 "worker는 시험 스레드만 돈다"는 하네스 쪽
- 자연 조건에서 드문 이유
  - 실패 조건 1: poll 시각이 되감기 뒤 시험 스레드 라운드 말미 수십 ms 안에 도달
  - 실패 조건 2: 그 스레드의 void 작업이 시험 스레드의 지문 비교보다 오래 지속
  - 호스트가 느리면(CI 러너, provider 지연) 창이 넓어짐
- CI 원 사건이 같은 기전이라는 판단은 서명 일치에 근거한 추정. CI 실행에 스레드 기록 0건이라 직접 관찰한 것이 아님

## 수정

- `SagaCrashEnumerationBase.commonProperties`에 `atlas.scheduling.enabled=false` 한 줄 추가(두 구체 class 공유)
  - 이 키는 `SchedulingConfiguration`의 `@EnableScheduling` 조건의 실제 키
  - 광고 시험(`AdAttributionRaceIntegrationTest`, `AdCloseFixture`)이 이미 같은 키 사용
- 회귀 시험 `noBackgroundSchedulerCanRaceTheWorkersDrivenByTheTest`: 컨텍스트에 `ScheduledAnnotationBeanPostProcessor` 부재를 단정
  - 수정을 되돌리면 두 class 모두 실패 2/2, 수정하면 통과 2/2
  - 앞선 부류의 사건에서 만든 `noBackgroundReconciliationCanTouchTheProviderCallCounts`와 같은 모양의 결정적 검사
- 변경 0건: 운영 코드, 다른 시험 class, 기존 개별 worker 차단(recovery, 대조, webhook, 만료 poll)

## 한계

- 자연 조건 재현 0회
  - 수정 전 코드의 자연 조건 LocalInventory class 전체 10회와 void 지연만 준 10회가 모두 통과
  - 기전은 poll 간격 축소와 void 지연을 함께 건 증폭 조건에서만 재현, 그 실패율 10/11은 CI 발생률이 아님
- CI 발생률 산정 0건: 수정 전 CI에서 이 class가 몇 번 돌았는지 모름(이력 검색은 실패 job만 집계)
- 호스트 CPU 압박 조건 실행 0건: 같은 시각 형제 작업이 호스트 측정 잠금을 쥐고 있어 CPU 점유 프로세스 기동 0건
- 증폭 재현 범위: `CANCEL_AFTER_APPROVAL_LOCAL:25` 필터와 LocalInventory class 전체 1회
  - 다른 시나리오의 창은 전체 class 증폭 1회의 위반 목록이 전부
- run 50087334805의 지점(`CANCEL_AFTER_APPROVAL_REMOTE`)은 현재 RemoteLocation class의 시나리오 목록(`PAY_REMOTE`, `PAY_CLAIM_REJECTED`, `REFUND_REMOTE`)에 없어 같은 지점 증폭 재현 0건
- 같은 가정(시험 스레드만 worker 호출)을 쓰는 다른 시험: 시험 코드 전체에서 `resumePending(` 호출 파일이 이 하네스 1개
- CI 로그가 단정 메시지를 보여 주지 않는 현상은 범위 밖이라 변경 0건(메시지는 artifact XML에서만 확인)

## 재현

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@25 DOCKER_HOST=unix://$HOME/.colima/default/docker.sock TESTCONTAINERS_RYUK_DISABLED=true
# 수정 전 코드에서 사건 지점만 증폭 재현 (필터는 시나리오:경계 번호)
ATLAS_CRASH_ONLY=CANCEL_AFTER_APPROVAL_LOCAL:25 \
ATLAS_CHECKOUT_PAYMENT_PROCESS_POLL_INTERVAL=PT0.005S ATLAS_ORDER_PAYMENT_PROCESS_POLL_INTERVAL=PT0.005S \
ATLAS_REFUND_PAYMENT_PROCESS_POLL_INTERVAL=PT0.005S ATLAS_REFUND_PREPARATION_POLL_INTERVAL=PT0.005S \
./gradlew :Atlas-application:cleanTest :Atlas-application:test --no-build-cache --tests '*SagaCrashLocalInventoryIntegrationTest'
# 수정 뒤 확인
./gradlew :Atlas-application:cleanTest :Atlas-application:test --no-build-cache --tests '*SagaCrash*'
```

- 증폭의 void 지연: `PayPalIntegrationTestSupport`의 void 응답에 `MockResponse.setBodyDelay(200, MILLISECONDS)`를 거는 임시 변경이며 저장소 반영 0건
  - 수정 전 코드 재현의 선행 조건은 `commonProperties`의 `atlas.scheduling.enabled` 줄 제거
  - 수정 후 코드에서는 같은 증폭을 걸어도 scheduler 스레드가 없어 통과
- 사건 메시지 확인: 실패한 시도의 artifact `test-results-app-2`, 파일 `TEST-com.atlas.crash.SagaCrashLocalInventoryIntegrationTest.xml`의 `<failure message>`
- Gradle은 `cleanTest`와 `--no-build-cache`가 없으면 캐시로 시험을 건너뜀

## 결론

- 원인: 운영 결함이 아니라 하네스의 가정 위반
  - process manager scheduler 4개가 시험 스레드와 같은 일을 다른 스레드에서 병행
  - `CrashSwitch`가 그 스레드를 집계하지 않아 시험 스레드가 "일 없음"을 수렴으로 판정
- 수정: 하네스 컨텍스트의 `@Scheduled` worker 전체 차단과 결정적 회귀 시험 1개
- 확신도: 기전은 증폭 재현과 대조군으로 확정, CI 원 사건은 서명 일치로 같은 기전이라고 판단, 자연 조건 재현과 발생률은 확보 0건

## 주장 표

| 주장 | 증거 | 확신도 |
|---|---|---|
| CI 실패는 `25/BEFORE`의 void 진행 중 상태를 읽은 결과 | 시도 1 artifact XML | 관찰 1건 |
| scheduler 스레드가 시험 스레드와 같은 행을 경합하면 같은 서명이 재현 | 증폭 10/11, 수정 전 코드 | 측정 11회(증폭 조건) |
| scheduler가 없으면 같은 증폭에서도 실패 0 | 수정 전 코드 차단 6/6, 수정 후 10/10과 전체 2/2 | 측정 18회 |
| 운영 코드의 worker 순서나 lease 결함이 아님 | scheduler를 끈 조건의 정상 수렴(라운드 1, 경계 22), 자연 조건 수정 전 10/10 통과 | 측정, 운영 코드 변경 0건 |
| 수정 뒤 `*SagaCrash*` 통과 | 4회 연속 class별 9/9, LocalInventory 전체 10/10, 증폭 RemoteLocation 전체 2/2 | 측정 |
| 자연 조건 발생률과 CI 재발 방지 | 미해당 | 주장 0건 |

## 검증 상태

- 실행한 시험: 수정 전 자연 조건 10회 통과, 증폭 재현 10/11 실패, 대조군 6/6 통과, 수정 후 증폭 10/10과 LocalInventory 전체 2/2와 RemoteLocation 전체 2/2 통과, `*SagaCrash*` 4/4, LocalInventory 전체 10/10
- 회귀 시험: 수정을 되돌리면 두 class 모두 실패, 수정하면 통과
- 실행 0건: 자연 조건 재현, CPU 압박 조건(형제 작업의 측정 잠금 때문)
- RemoteLocation class: 증폭 전체 재생이 수정 전 2/2 실패, 수정 후 2/2 통과. 이전 CI의 `CANCEL_AFTER_APPROVAL_REMOTE` 지점은 현재 시나리오 목록에 없어 같은 지점 재현 0건
- 원자료: 저장소 밖 작업 폴더에 보관(run별 XML, 열거 TSV, CI artifact 사본), 이 문서의 표가 정본
