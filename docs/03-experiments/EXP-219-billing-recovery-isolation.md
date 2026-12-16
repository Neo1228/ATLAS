# EXP-219 결제 승인 복구 지연과 구독 청구서 발행 격리

- 상태: 빌드와 PostgreSQL 기능 계약 검증 완료, B1 기능 재현과 시각 증거 확인, 정식 pilot과 반복 지연 비교 **미실행**
- 관련 이슈와 계획: [#1334](https://github.com/Neo1228/ATLAS/issues/1334), [실행 계획](../plans/issue-1334-billing-recovery-isolation.md)
- 기존 결정과 검증: [ADR-0196](../02-decisions/adr/ADR-0196-failure-propagation-isolation.md), [EXP-217](EXP-217-failure-propagation-verification.md)
- 트래픽 인벤토리: [rate/VU/가정](traffic-scenario-inventory.md), 단일 프로세스 JUnit 계약 시험, `S0/P0`, 용량 주장 미해당
- 수치 범위: 실행 결과 표를 제외한 **추정 입력·판정선** 또는 산술 결과, 운영 설정 변경 0건

## 문제 정의

결제 상태를 확인하는 동안 관련 없는 구독자의 청구서도 늦어지는지 확인한다. 현재 두 작업은 다른 실행기를 쓴다. [기존 검증](EXP-217-failure-propagation-verification.md)은 빈 분리를 확인했지만 고객이 처음 청구서를 보는 시점은 재지 않았다. 두 스레드로 나눠도 공용 connection pool이나 행 잠금에서 발행이 막히는지 따로 봐야 한다.

## 비교 조건

[청구서 발행](../../Atlas-application/src/main/java/com/atlas/application/service/SubscriptionBillingScheduler.java)과 [복구](../../Atlas-application/src/main/java/com/atlas/application/service/PaymentRecoveryScheduler.java)는 실제 빈과 서비스를 실행한다. 자동 등록을 끈 다음 같은 예정 시각에 두 작업을 예약한다. A에서만 청구서 발행도 복구 작업의 실행기에 넣는다. 과거 커밋끼리 비교하면 재시도와 오류 처리 변경까지 섞인다. 이번 비교에서는 스레드 수를 늘리거나 청구서 발행 전에 대기를 넣지 않는다.

| 조건 | 청구서 발행 실행기 | 결제 상태 조회 8건 |
|---|---|---|
| A0 | 복구와 공유, 1스레드 | 추가 지연 0초 |
| A1 | 복구와 공유, 1스레드 | 주문당 최초 GET 헤더 3초 지연 |
| B0 | 현행 분리, 각 1스레드 | 추가 지연 0초 |
| B1 | 현행 분리, 각 1스레드 | 주문당 최초 GET 헤더 3초 지연 |

## 환경과 시간축

- 전용 환경: JDK 25, Python 3.9 이상과 표준 라이브러리, 로컬 Unix 소켓 Docker, 동시 작업 0건
- 격리: 조건마다 새 JVM과 PostgreSQL 18.6, 결제·환율은 [JUnit용 loopback HTTP 대역](../../Atlas-application/src/test/java/com/atlas/payment/PayPalIntegrationTestSupport.java) 한정
- [대역 금지 범위](../../load-tests/REAL_PROVIDER.md): k6 및 애플리케이션 서버 기동 제외, 실제 계정과 Sandbox 미사용
- 해석 범위: 용량, 비용, SLA 산정 제외
- [실험용 설정](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryFixtures.java): 자동 등록 off, 청구서 발행 on(10초마다 50개), 복구 on(1초마다 10개)
- 복구 등록과 점유: 등록 지연 0초, 점유 60초
- 운영 기본값: 청구서 발행 off·주기 1분
- 제한: 연결 10개, 획득 500ms, 잠금 5초, SQL 30초, 결제 연결/읽기 2초/10초, 별도 읽기 전용 세션의 관찰 주기 약 200ms
- [조건별 통합시험](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryIsolationIntegrationTest.java): 각 업무 1건 웜업, 승인 대기 8건, 활성 구독 25건과 음성 대조 3건
- 실제 입력: D=S+3초, 승인 만료 S−1초, 관찰 구독의 기간 D−30일부터 D까지, 정지·취소 구독은 D, 미래 구독은 D+30일, S 전에 준비 트랜잭션 커밋
- 실행 시각: 복구 시작 S, 청구서 발행 첫 예약 S+4초, 독립 표식 S+4초와 S+14초, 반복 예약은 **직전 종료+간격**
- 지연 주입 조건: 첫 복구 1회가 두 표식을 모두 포함, 주문별 GET 1회와 응답 경과 각각 2,990ms 이상(10ms 여유 추정)
- 관찰 마감: 공통 C=S+84초와 첫 복구 종료 F+60초 중 늦은 시각까지 관찰, C 이후 발행은 C의 누락으로 분류

8×3초인 24초는 응답 지연만 합한 값이다. 첫 복구 작업이 실제로 24초 만에 끝난다는 뜻이 아니다. 예약 간격은 직전 종료 기준이라 밀린 호출이 두 개 쌓이지 않는다.

## 실행 순서

깨끗한 워크트리 루트와 사용 중인 자원이 없는 환경을 준비한다. 기존 서버나 컨테이너를 종료해서 환경을 맞추지 않는다. 실제 연결 설정을 담은 파일도 읽지 않는다. Colima에서는 [README](../../README.md#로컬-개발)의 Docker 환경 변수를 현재 셸에만 지정한다. [계획의 기존 회귀 시험](../plans/issue-1334-billing-recovery-isolation.md#실행-명령과-증거)과 아래 대조를 먼저 실행한다. 단계가 실패하거나 XML에 skipped가 있으면 다음 단계로 가지 않는다.

```sh
unset ATLAS_TEST_SHARD FX_STUB_LATENCY_MS PAYPAL_BASE_URL ATLAS_PAYPAL_CAPTURE_BASE_URL
unset ATLAS_PAYMENT_PAYPAL_BASE_URL ATLAS_PAYMENT_PAYPAL_CAPTURE_BASE_URL ATLAS_PAYMENT_BOK_ECOS_BASE_URL
unset SPRING_DATASOURCE_URL SPRING_DATASOURCE_HIKARI_JDBC_URL SPRING_DATASOURCE_JNDI_NAME
unset SPRING_FLYWAY_URL SPRING_APPLICATION_JSON ATLAS_DB_SLOW_QUERY_THRESHOLD_MS
unset BILLING_ISOLATION BILLING_CONDITION BILLING_OUT BILLING_BATCH BILLING_CONTROLS
export ATLAS_TEST_FORKS=1
ATLAS_LOCAL="$(git rev-parse --show-toplevel)/.local"
RUN="$ATLAS_LOCAL/out/issue-1334/$(date -u +%Y%m%dT%H%M%SZ)"
./gradlew --no-daemon :Atlas-application:test --tests '*BillingRecoveryWiringTest'
python3 -B -m unittest discover -s Atlas-application/src/test/experiments -p 'test_billing_isolation.py'
for n in 49 50 51 250; do
  BILLING_BATCH="$n" ./gradlew --no-daemon :Atlas-application:test --rerun-tasks --tests '*BillingRecoveryBatchIntegrationTest' || break
done
BILLING_CONTROLS=1 ./gradlew --no-daemon :Atlas-application:test --rerun-tasks --tests '*BillingRecoveryControlsIntegrationTest' --tests '*BillingRecoveryRestartIntegrationTest'
BILLING_ISOLATION=1 BILLING_CONDITION=B1 BILLING_OUT="$RUN/pilot" ./gradlew --no-daemon :Atlas-application:test --rerun-tasks --tests '*BillingRecoveryIsolationIntegrationTest'
```

| 관문 | 필수 관찰 |
|---|---|
| [연결 계약](../../Atlas-application/src/test/java/com/atlas/application/config/BillingRecoveryWiringTest.java) | 실제 annotation의 pool 이름과 주기, 자동 등록 0건, 스레드 접두사 분리, 각 pool 크기 1 |
| [배치](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryBatchIntegrationTest.java) | 회차별 새 DB, D−1ms에는 0건, D부터 최대 50개, D+1ms에 잔여 처리. 51건은 2회, 250건은 5회 처리한 뒤 각각 기간 1회 전진 |
| [오류 대조](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryControlsIntegrationTest.java) | 합성 한 행의 임시 제약에 따른 전체 배치 rollback과 1회 발행, 기존 기간과 진입 순서 반전에도 중복 0건, 연결 고갈 시 pool 대기와 행 차단 시 DB 잠금 구별 |
| 결제 시간 초과 | 단일 GET에 12초 지연, UNKNOWN 시 동일 시도와 재고 점유 유지, 매입 0건, 작업 상태와 횟수 및 다음 시각 기록, 정상 조회 뒤 VOIDED와 예약 반환 |
| [재기동](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryRestartIntegrationTest.java) | 클래스 전체 실행, APPLY 전 컨텍스트 종료, 같은 DB에서 점유 만료, 새 점유 아래 오래된 토큰 완료 거절, 완료 뒤 멱등 true와 구별, 재발행·결제 재호출 0건 |
| pilot | B1의 실행기 2개와 GET 8건, 복구 점유와 첫 발행 겹침, 시계와 대사 결과 확인, 경고와 파일 검증, 비교 표본 제외 |

대조와 pilot을 마치면 [비교 도구](../../Atlas-application/src/test/experiments/billing_isolation.py)를 같은 셸에서 실행한다. `matrix`는 실행을 마친 뒤 보고서를 쓰고 `report`는 원자료만 읽는다. `report`에서 Gradle과 Docker를 새로 호출하지 않는다.

```sh
python3 -B Atlas-application/src/test/experiments/billing_isolation.py matrix --seed 20261216 --blocks 8 --out "$RUN"
python3 -B Atlas-application/src/test/experiments/billing_isolation.py report --out "$RUN"
./gradlew --no-daemon check
```

## 판정과 보존

| 항목 | 기준 |
|---|---|
| 독립 표본 | A0, A1, B0, B1 한 블록, 최소 5회와 기본 8회. 1=A0, 2=A1, 3=B0, 4=B1로 치환한 1243, 2314, 3421, 4132를 두 번씩 배치한 뒤 묶음 순서만 무작위화 |
| 대사 | 시험 전에 저장한 약정값과 [행 대사](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryAudit.java)·[SQL](../../Atlas-application/src/test/resources/billing-isolation/audit.sql)의 결과 비교 |
| 발행 | OPEN 1건, 시도 0회, 금액 78,000원, 기간 1회 전진과 실패 횟수 유지. 음성 대조는 발행 0건, 합성 금액 1,950,000원은 매출 산정 제외 |
| 복구 | 8건 APPLY 완료, 결제 VOIDED, 주문과 checkout FAILED, 각 재고 1/0/0(가용/예약/확정), 매입과 정산 각각 0건 |
| [시간축](../../Atlas-application/src/test/java/com/atlas/payment/BillingRecoveryTimeline.java) | 진입 대기, 연결 획득, 모델 생성부터 커밋, 커밋부터 최초 관찰을 분리. 주 지표는 D 대비 `pg_xact_commit_timestamp(xmin)` 지연, nearest rank의 p50, p95, p99 및 최대값. 한 트랜잭션의 25건을 독립 표본으로 집계 금지 |
| 효과 판정 | ΔA=p95(A1)−p95(A0), ΔB=p95(B1)−p95(B0), 차분=ΔA−ΔB, A0·B0 각각 p95≤20초. 모든 유효 묶음에서 ΔA≥10초, B1 p95≤20초, ΔB≤5초, B1의 발행과 복구 겹침 및 업무 대사 성립 시 `supported` |
| 반증 | B가 보호선 밖이면 `not-protected`, A에서 공유 경합이 재현되지 않으면 `inconclusive`, 무장애 대조 초과 시 중단 |
| 무효 | XML skip, 파일 누락, 주입 실패, 자동 등록, 시간 역전, 시계 오차 상한 10ms 초과 및 초당 평균 관찰 1회 미만. 원본을 보존하고 같은 순서로 최대 1회 재시도, 관찰 목표 약 200ms와 최장 공백 기록 |
| 실패 | 발행이나 복구 누락, 금전 또는 재고 이상, 연결 실패와 경고는 무효와 별도 기록, `unsafe`면 다음 조건 중단 및 재시도 금지 |
| 실행 설정과 보고서 | `$RUN/matrix.json`에 SHA, 환경, 시드와 순서 기록. `report.json`에 묶음별 판정과 배제 이유, 차분의 n과 중앙값 및 범위 기록 |
| 조건별 원자료 | `block-NN-회차/순번-조건/`에 `launch.json`, `manifest.json`, `timeline.csv`, `pools.csv`, `billing.csv`, `recovery.csv`, `scheduler.log`, 필터링한 `gradle.log`와 XML 보존 |

합성 UUID를 대사 파일에만 둔다. 원시 결제 본문, 비밀, 요청 매개변수는 보고서로 복사하지 않는다.

## 실행 결과

2026-12-16 검증에는 구현 `927e2986e2193bbaac0cf9e003e8ea75e3107905`을 사용했으며 범위는 빌드와 단위 계약으로 한정했다. Apple arm64 호스트는 11 CPU와 18GiB, 로컬 Colima는 4vCPU와 6GiB였으며 Temurin JDK 25.0.5+8을 사용했다. 아래 명령의 `JDK25_HOME`에는 해당 JDK 설치 경로를 지정한다.

```sh
export JAVA_HOME="${JDK25_HOME:?Set JDK25_HOME to the Temurin 25.0.5+8.0.LTS installation}"
export PATH="$JAVA_HOME/bin:$PATH" ATLAS_TEST_FORKS=1
unset ATLAS_TEST_SHARD JAVA_TOOL_OPTIONS JDK_JAVA_OPTIONS GRADLE_OPTS
python3 -B -m unittest discover -s Atlas-application/src/test/experiments -p 'test_billing_isolation.py'
./gradlew --offline --no-daemon --max-workers=2 -Dorg.gradle.java.installations.auto-download=false :Atlas-application:compileTestJava :Atlas-application:bootJar :Atlas-application:checkstyleTest
./gradlew --offline --no-daemon --max-workers=2 -Dorg.gradle.java.installations.auto-download=false :Atlas-application:test --tests '*BillingRecoveryWiringTest' --tests '*SchedulingConfigurationTest' --tests '*PaymentRecoverySchedulerTest'
```

| 검증 | 결과 |
|---|---|
| Python 분석기 | exit 0, 6/6 통과 |
| Java 빌드 | exit 0, 테스트 소스 컴파일과 bootJar, 테스트 Checkstyle 성공 |
| 스케줄러 계약 | exit 0, 신규 wiring 1건, 기존 scheduling 1건, 기존 결제 복구 scheduler 8건 통과. 실패와 건너뜀 각각 0건 |
| PostgreSQL, pilot, 비교 | **실행하지 않음**: repo 측정 guard exit 6, 소유자가 다른 Testcontainers PostgreSQL과 기존 BuildKit 실행 중, host load1 8 초과 |
| 배포와 부하 | 애플리케이션 이미지 제작과 Compose 기동 미실시, k6와 외부 결제 호출 0건, 운영 코드 변경 0건 |

측정 종료 후 남는 컨테이너를 임의로 정리하지 않았다. 저장소의 lock 스크립트 기본 acquire/release는 전역 anonymous volume prune을 시도하므로 호출하지 않았다. 비교를 재개하려면 기존 소유자의 작업이 끝나고, 다른 컨테이너와 부하가 없는 시간에 repo guard와 lock의 prune 비활성 옵션을 먼저 확인해야 한다. 그때 PostgreSQL 계약 시험과 B1 pilot부터 실행한 뒤 8묶음 결과를 남긴다.

### 격리 DB 후속 검증

2026-12-16 11:52–12:02 UTC에 별도 PostgreSQL 18.6에서 기능 계약을 확인했다. 최초 배치 시험 51건과 49건은 기존 Testcontainers 포트 기본값을 사용했다. 이후 DB 포트를 127.0.0.1에 무작위로 배정하고 `atlasexp=dot-exp219-1334`로 소유자를 표시한 뒤 두 배치를 포함한 네 조건을 다시 검사했다. 이 구간에서는 Ryuk을 끄고 테스트가 자기 컨테이너만 종료했다.

첫 시간 초과 대조에서는 worker가 4.65ms에 반환해 지연 GET에 진입하지 않았다. 이후 검증 코드를 보정해 준비 단계가 실제 서비스로 만료 승인을 `PENDING` 상태로 전환하고 DB 시계 기준 작업 가능 시각에 진입했는지 확인하도록 바꿨다. 시간 초과와 승인 재개 순서를 분리한 것이며 실제 HTTP 조회나 마감 검사는 대역으로 대체하지 않았다.

수정 커밋 `84a4a7e11a0ccfb5ef39d17d4d92f3c4d6ebf24c`의 시간 초과 대조는 결과 불명 시 매입 0건과 재고 점유 유지를 확인한 뒤 같은 시도를 정상 응답으로 종결했다. 웜업만 같은 준비 방식을 쓰며 본 비교는 기존의 승인 대기 8건과 겹침 기준을 유지한다. 예약 전에 10ms 시계 오차 한도를 벗어나면 해당 회차를 즉시 무효 처리한다.

| 검증 | 실제 결과 |
|---|---|
| 배치 경계 | 51, 49, 50, 250건의 독립 PostgreSQL 회차 4/4 통과, exit 0 |
| 실패와 재기동 대조 | 첫 회차 5/6, exit 1. 테스트용 만료 준비 보정 후 새 JUnit XML 6/6, exit 0 |
| 시험 DB 마이그레이션 | Testcontainers의 전용 DB에서 Flyway 적용 후 각 Spring 컨텍스트와 테스트 동작 확인 |
| Gradle 캐시 복구 | offline exit 1(`org.springframework.boot` 4.1.2 플러그인 미발견), 공개 의존성 해석 후 소스 컴파일과 Checkstyle exit 0 |
| 로컬 이미지 | 기존 검증 bootJar로 `atlas-application:dot-exp219-1334-smoke-20261216-1152` 빌드 성공, image ID `sha256:8b78fbaa13fd86777ac653c3bdc8155952fa65c6de76cb0cd519205bd3545bed` |
| Compose smoke | 재시도 중 PostgreSQL 또는 새 앱 이미지 미발견으로 exit 1, 앱 기동 및 HTTP 상태 미검증 |
| pilot과 반복 비교 | 호스트 load1 15.07 및 기존 BuildKit 1개 실행, 유휴 환경 조건 미충족으로 미실행 |
| 외부 호출과 정리 | 테스트 결제와 환율은 loopback 대역만 사용, 실제 결제사 호출 0건, 자체 컨테이너와 잠금 정리, 전역 prune 0건 |

후속 실행의 Gradle 셸은 `env -i`로 만들었다. JDK 25, PATH, 로컬 Docker 연결과 테스트에 필요한 변수만 넘겼으며 기존 프로젝트나 Compose 환경 파일은 읽지 않았다. 아래는 여러 실행에 사용한 명령이다. 실제로는 시험 묶음마다 잠금을 다시 확보했다. 잠금 스크립트와 Docker build context, Compose 파일의 위치는 워크트리마다 달라 변수로 표시했다.

```sh
export JAVA_HOME="${JDK25_HOME:?Set JDK25_HOME to the Temurin 25.0.5+8.0.LTS installation}"
export PATH="$JAVA_HOME/bin:$PATH" ATLAS_TEST_FORKS=1
export DOCKER_HOST="$(docker context inspect colima --format '{{.Endpoints.docker.Host}}')"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
export TESTCONTAINERS_HOST_OVERRIDE=127.0.0.1 TESTCONTAINERS_RYUK_DISABLED=true
ATLAS_MEASURE_NO_DOCKER=1 bash "$LOCK" acquire dot-exp219-1334 15
bash "$LOCK" guard dot-exp219-1334
for n in 51 49 50 250; do
  BILLING_BATCH="$n" ./gradlew --offline --no-daemon --max-workers=2 -Dorg.gradle.java.installations.auto-download=false :Atlas-application:test --rerun --tests '*BillingRecoveryBatchIntegrationTest'
done
./gradlew --no-daemon --max-workers=2 -Dorg.gradle.java.installations.auto-download=false :Atlas-application:compileTestJava :Atlas-application:checkstyleTest
BILLING_CONTROLS=1 ./gradlew --no-daemon --max-workers=2 -Dorg.gradle.java.installations.auto-download=false :Atlas-application:test --rerun --tests '*BillingRecoveryControlsIntegrationTest' --tests '*BillingRecoveryRestartIntegrationTest'
ATLAS_MEASURE_NO_DOCKER=1 bash "$LOCK" release dot-exp219-1334
docker --context colima buildx build --builder colima --network none --load --progress plain --label atlasexp=dot-exp219-1334 -t atlas-application:dot-exp219-1334-smoke-20261216-1152 "$BUILD_CONTEXT"
docker compose --project-name dot-exp219-1334-smoke-20261216-1152 --project-directory "$SMOKE_DIR" --env-file /dev/null -f "$SMOKE_DIR/compose.yaml" config --quiet
docker compose --project-name dot-exp219-1334-smoke-20261216-1152 --project-directory "$SMOKE_DIR" --env-file /dev/null -f "$SMOKE_DIR/compose.yaml" up -d --wait --wait-timeout 45 --no-build --pull never
```

- 실제 PostgreSQL 이미지 digest: `sha256:e3d24f6906d0760bf4da0dae872415391ededefad23fd471c47dc53b0ddf3c42`
- 최초 배치에서 사용한 Ryuk 0.14.0 digest: `sha256:7c1a8a9a47c780ed0f983770a662f80deb115d95cce3e2daa3d12115b8cd28f0`
- Dockerfile의 JRE digest: `sha256:ecdc0adb37bde1a281c4d245a3cd535004b1fc8322d560f5b09463b248c81df0`
- 실행 ID `validation-20261216T115234Z`: 네 배치와 오류 대조의 종료 코드, XML 결과 요약, Gradle 및 Docker 로그 보존. 원자료 커밋 제외
- 시각 자료: 지연 비교 표본 미수집으로 Grafana 캡처 제외, 실제 검증 증거로 JUnit 결과와 이미지 빌드 로그 사용

### B1 기능 재현과 시각 자료: API 변경 전 기록

2026-12-16 12:47:45–12:49:38 UTC에 `554ccdc6785568d78b8388d09f2a2c067adf4280`의 B1 조건을 한 번 실행했다. Colima 4vCPU와 6.2GB, Temurin JDK 25.0.5, PostgreSQL 18.6을 사용했다. 잠금 확보 시 호스트 load1은 4.87이었지만 기존 BuildKit이 실행 중이라 유휴 환경 기준을 충족하지 못했다. 별도 PostgreSQL과 JUnit의 loopback 대역만 사용했고, 이 회차는 정식 pilot과 비교 표본에서 제외했다.

| 확인 | 실제 결과 |
|---|---|
| JUnit과 대사 | Gradle exit 0, JUnit 1/1·건너뜀 0건, 분석기 무효와 실패 각 0건 |
| 청구서 발행 | 같은 배치의 25건 모두 마감 전 PostgreSQL 커밋, 첫 커밋 12:48:16.578621 UTC, 예정 시각 대비 1,100.740ms 후 |
| 결제 복구 | 3초 헤더 지연을 넣은 GET 8건, 첫 복구 poll 24.785초, 첫 청구서 발행과 복구 poll 겹침, 마감 전 복구 종결 8건 |
| 음성 대조 | 오발행, 추가 POST, 매입, 정산, 재고 이탈 각 0건 |
| 관찰 표본 | 전체 430개, 최장 공백 257.531ms, DB와 JVM 시계 오차 상한 2.799ms |
| Prometheus import | `promtool` exit 0, 4개 series·608개 실제 표본, Prometheus API에서 렌더링 대상 각 152개와 양 끝 시각 대조 |
| Grafana renderer | 내부 네트워크에서 호스트 loopback 포트 미할당으로 첫 회차 exit 1, 같은 원자료와 TSDB로 loopback 포트에 다시 연결한 회차 exit 0, PNG 2장·1600×720, 육안 및 `evidence-check.py --offline` 통과 |
| 관측 스택 종료 | 자체 관측 컨테이너와 네트워크 종료, 측정 잠금 해제, 전역 prune과 외부 결제사 호출 각 0건 |

위 [전용 DB 실행 환경](#격리-db-후속-검증)에서 JUnit만 실행한 뒤 정제 XML과 분석기 대사를 먼저 확인했다. 아래 `GUI_DIR`에는 유효한 B1 원자료에서 변환한 OpenMetrics와 빈 TSDB 디렉터리를 둔다. Prometheus는 수집 대상 없이 TSDB만 열고, Grafana는 공식 renderer를 사용했다.

```sh
ATLAS_MEASURE_NO_DOCKER=1 bash "$LOCK" acquire dot-exp219-1334 15
bash "$LOCK" guard dot-exp219-1334
BILLING_ISOLATION=1 BILLING_CONDITION=B1 BILLING_OUT="$RUN/b1" ./gradlew --offline --no-daemon --max-workers=2 -Dorg.gradle.java.installations.auto-download=false :Atlas-application:test --rerun --tests '*BillingRecoveryIsolationIntegrationTest'
docker run --pull=never --rm --network none --label atlasexp=dot-exp219-1334 --user "$(id -u):$(id -g)" -v "$GUI_DIR/tsdb:/prometheus" -v "$GUI_DIR/samples.openmetrics:/samples.openmetrics:ro" --entrypoint /bin/promtool prom/prometheus:v3.5.0 tsdb create-blocks-from openmetrics /samples.openmetrics /prometheus
ATLAS_MEASURE_NO_DOCKER=1 bash "$LOCK" release dot-exp219-1334
```

첫 렌더링에서 호스트 loopback 포트를 열지 못해 자체 관측 스택만 종료했다. 원자료 해시를 대조한 뒤 잠금을 다시 확보하고 같은 TSDB로 두 패널을 렌더링했다.

```sh
ATLAS_MEASURE_NO_DOCKER=1 bash "$LOCK" acquire dot-exp219-1334 8
bash "$LOCK" guard dot-exp219-1334
RENDER_WIDTH=1600 RENDER_HEIGHT=720 RENDER_TZ=UTC bash load-tests/evidence/render-panel.sh exp219-contract 1 1797425290500 1797425322260 "$GUI_DIR/exp219-b1-visible-invoices.png"
RENDER_WIDTH=1600 RENDER_HEIGHT=720 RENDER_TZ=UTC bash load-tests/evidence/render-panel.sh exp219-contract 2 1797425290500 1797425322260 "$GUI_DIR/exp219-b1-recovery-timer.png"
python3 "$RULES/evidence-check.py" --offline --files "$GUI_DIR/exp219-b1-visible-invoices.png" "$GUI_DIR/exp219-b1-recovery-timer.png"
ATLAS_MEASURE_NO_DOCKER=1 bash "$LOCK" release dot-exp219-1334
```

**실제 실행 원자료의 사후 import, 실시간 scrape 아님, 기능 증거, 성능 효과 아님.** 캡처는 12:48:10.500178–12:48:42.260301 UTC의 실제 관찰 표본을 썼다. 시각은 UTC 밀리초로 저장했다. TSDB에서 표본을 보간하거나 빈 구간을 채우지 않았다. 화면의 계단은 표본 사이를 잇는 표시이며 새로운 관찰값이 아니다. 테스트 데이터 식별자와 자격 증명은 두 화면에서 제외했다.

| 패널과 보는 법 | 값의 생성 기준 | SHA-256 |
|---|---|---|
| 커밋 뒤 처음 보인 청구서, 0 → 25건 | 관찰 시각까지 첫 관찰을 마친 `billing.csv.seen` 행의 구독별 건수 | `4d11ba555c7561f60f0cfeb78f32f30e1f4da656a0fdbee183e828778f66025e` |
| 결제 복구 시간 누적, 160.407584 → 24,925.717043ms | `pools.csv.recovery_ms`의 실제 `atlas.payment.recovery.duration` 합계, 웜업 포함, 개별 요청 지연 지표 아님 | `837738e645d5a82132a0580c07fe34a496a1c51328eaf7a885ebbb2d8e99e7f1` |

- 실행 ID: `gui-20261216T124743Z`
- 관찰 원자료 SHA-256: `pools.csv` `22a13b6a19dfc95e10395f7750937c05ca91fa3eddf12688533b14fb939ee84f`, `billing.csv` `f4d3d962531dbde761e7f0451bd0f80d2646451382e981c066fc35901d22ffb0`
- OpenMetrics SHA-256: `23ac45fa310674db8c76fde23526cbd40975955d5b4f20e94d6700b68d4d0e67`
- Prometheus 3.5.0 digest: `sha256:63805ebb8d2b3920190daf1cb14a60871b16fd38bed42b857a3182bc621f4996`
- Grafana 12.1.1 digest: `sha256:a1701c2180249361737a99a01bc770db39381640e4d631825d38ff4535efa47d`
- 공식 renderer digest: `sha256:cfa6c8f63e6d626f90208f2880f15bd5facc279daec1b9bb642af07aa850d95e`
- 판정 범위: 같은 트랜잭션의 청구서 25건을 독립 표본으로 계산하지 않으며, A0, A1, B0와 반복 B1이 없는 단일 관찰로 격리 효과 판정 불가

## 현재 main과의 호환

- 호환 기준: `de9e9c25a01fb6f04a804f692661793ecb39ae72`
- 승인 재개 API: `resumeExpiredApprovalWaits(int)`에서 DB 시계 사용
- 시험 데이터 준비: 같은 트랜잭션에서 승인 만료를 `CURRENT_TIMESTAMP`보다 1µs 앞에 두고 실제 재개 메서드 호출
- 재개 대조: PENDING, `APPROVAL_WINDOW_EXPIRED`, 재시도 창 시작과 가용 시각의 DB 시계 일치
- 중복 제거: 웜업, 시간 초과 대조, 재시작 준비에서 같은 재개 fixture 사용
- 재시작 보존: 만료된 lease의 늦은 완료 거절, 주문과 재고 대조, 청구서 중복 및 매입 효과 0건 검사
- 시험 DB 범위: 주 DB의 `classpath:db/migration`만 적용, 별도 정산 projection과 해당 Flyway 실행 0건
- 기존 그림: API 변경 전 B1 단건의 기록으로 보존, 현재 호환 수정의 실행 근거나 성능 비교로 사용 금지

## 저장소 규약과 대조

- 모듈 경계: `Atlas-application/src/test`와 문서만 변경, 기존 Spring 빈과 도메인 서비스 재사용
- 운영 계약: 의존 방향, 패키지, API 식별자와 오류 코드 변경 0건
- 트랜잭션: 기존 청구서 발행 단위 유지, 외부 HTTP 순서 변경 0건, 대사와 테스트 행 준비는 전용 DB 세션으로 분리
- 설정: loopback 대역과 스케줄 설정은 테스트 한정, 기존 운영 설정과 Flyway 변경 0건
- 로그: 원시 응답 제외, 경고 분류와 시각 및 상태 보존
- 검증 근거: 기존 승인 이탈, 구독과 복구 통합시험의 서비스 흐름 대조
- 운영 정책: [ADR-0136](../02-decisions/adr/ADR-0136-subscription-lifecycle-and-invoice-dunning.md)과 [ADR-0196](../02-decisions/adr/ADR-0196-failure-propagation-isolation.md) 유지
- 증거 강도: [변경 증거 기준](../00-governance/change-evidence-standard.md)에 따른 계약 검증과 실측 구분

## 실패 시 조치와 한계

- 금전·재고 이상: 다음 예약 중단, 진행 중 트랜잭션만 반환 대기, 발행과 복구 대사, 임의 INSERT 및 완료 처리 금지
- 발행 지연: 미발행 최고 연령 20초 초과 표시, 첫 진입 → 연결 획득·대기 및 DB 잠금 → 모델 시각과 커밋 → GC 누적 변화 순의 대조
- 해석 한계: 발생 시각만으로 원인 단정 금지, 200ms보다 짧은 대기 누락 가능성
- 검증 범위 밖: 공용 자원 증설, 다중 인스턴스 재배포, 실거래와 운영 SLA
- 의존성: [#1341](https://github.com/Neo1228/ATLAS/issues/1341)의 구독 상태 전이 변경 전 기준선, [#1337](https://github.com/Neo1228/ATLAS/issues/1337)의 재배포와 [#1336](https://github.com/Neo1228/ATLAS/issues/1336)의 pool 시험은 별도 시간대, [#1342](https://github.com/Neo1228/ATLAS/issues/1342) 승인과 [#1344](https://github.com/Neo1228/ATLAS/issues/1344) 환율 대역 병합 시 GET 지연의 단회 소비·초기화 재확인
- 다음 기록의 조건: 실제 SHA, VM과 JVM, DB 설정, 관찰 비용과 대조 결과
- 다음 기록의 수치: 묶음별 네 p95와 ΔA, ΔB 및 차분, C와 F+60초의 발행 및 종결 건수, 최대 대기, 경고와 배제 근거

**격리 효과는 아직 확인하지 못했다.** 이 기록의 테스트 통과를 운영 환경의 개선율이나 SLA 근거로 쓰지 않는다.
