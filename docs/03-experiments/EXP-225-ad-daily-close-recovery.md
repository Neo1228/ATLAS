# EXP-225 광고 전환 일별 마감의 완결성·중단 복구 검증

- 상태: 단위, 계약, PostgreSQL 통합, 로컬 재기동과 축소 정합성 재생 검증, 실제 화면 확보
- 분류: S0/P0, 용량 주장 미해당
- 전환 조건: [ADR-0204](../02-decisions/adr/ADR-0204-ad-daily-close-recovery.md#개선-후-확인과-한계), [운영 가이드](../operations-guide.md#광고-귀속과-마감의-통합-점검)
- 날짜: 2026-12-16
- 관련: [#1340](https://github.com/Neo1228/ATLAS/issues/1340), [ADR-0204](../02-decisions/adr/ADR-0204-ad-daily-close-recovery.md), [실행 계획](../plans/issue-1340-ad-close-recovery.md)

## 문제와 가정

전환 대조가 실패해도 어제 실적을 고정하던 방식에서 미반영 매출·환불과 장기 중단의 누락일을 구별할 근거 부재

| 가정 | 반증 조건 |
|---|---|
| H1. 보정 예외를 잡고 0을 반환하면 불완전한 마감 가능 | A에서도 잔여 환불이 있을 때 항상 최초 저장 차단 |
| H2. 동일한 읽기 시점과 출처별 명세가 있어야 동시 커밋의 포함 여부 판별 가능 | 후보에서 주문·결제 조회의 연결 또는 스냅숏 불일치, S 뒤 환불이 최초 금액에 혼입 |
| H3. 한 날짜가 무거워도 나머지 대상은 복구 가능 | 한 캠페인의 경합·편중 때문에 정상일 두 회차 연속 미진행 |

## 개선 전후와 판정 기준

- 기준선 A: `5d9d63ac`의 전날 일괄 집계식을 시험용 임시 표에서 재현
- 후보 B: 첫 성공 시점의 주문 항목과 보정 원천 대조 후 날짜별 최초 저장
- 합성 입력: UTC 날짜, 시드 1340, Hikari 최대 32, 테스트 JVM 1개, PostgreSQL 18.6
- 정합성: 미완결 확정, 중복, 확정 후 변조, 복구 뒤 누락, 출처 불일치 각각 0건 목표
- 복구 시간: 3일 × 3캠페인 중단 뒤 정상화 2회차 이내, 무장애 3,000쌍 2시간 이내 목표(추정)
- 제외: 보정 처리량을 잰 [EXP-208](EXP-208-remaining-limits-measurement.md)의 값을 마감 처리량으로 재사용하는 비교

## 실행 결과

로컬 macOS, Homebrew OpenJDK 25.0.5.1, Gradle 9.8.2, 2026-12-16 UTC 기준

| 시작~종료 | 명령 | 종료 코드와 결과 |
|---|---|---|
| 11:09:46~11:10:07 | 아래 ① | 0, 애플리케이션과 전체 테스트 소스 컴파일, bootJar 생성 |
| 11:10:26~11:11:08 | 아래 ② | 0, 체크스타일, 패키지, 소유권, 모듈 경계 및 단위 시험 통과 |
| 11:10:37 | `docker compose -f compose.yaml config --quiet` | 0, 기본 프로필의 설정 해석 확인 |
| 11:16:00 | 기본 프로필의 Compose JSON에서 application 조회 | 1, 해당 프로필에 postgres와 mailpit만 포함 |
| 11:16:08 | `docker compose --env-file /dev/null -f compose.yaml --profile '*' config --format json` | 0, application 설정 3조건 × 5키 일치 |
| 11:09:50~11:11:48 | 공용 측정 잠금의 `measure-lock.sh guard` | 6, 다른 작업의 Testcontainers 실행 중 |

```bash
: "${JAVA_HOME:?JDK 25 설치 경로 지정}"
export JAVA_HOME ATLAS_TEST_FORKS=1
unset ATLAS_TEST_SHARD
# ①
./gradlew --offline --no-daemon --max-workers=2 :Atlas-ad:check \
  :Atlas-application:compileTestJava :Atlas-application:bootJar --console=plain
# ②
./gradlew --offline --no-daemon --max-workers=2 :Atlas-ad:check :Atlas-application:bootJar \
  :Atlas-application:checkstyleMain :Atlas-application:checkstyleTest :Atlas-application:test \
  --tests 'com.atlas.application.service.AdConversionSchedulerTest' \
  --tests 'com.atlas.ModularDataOwnershipTest' --tests 'com.atlas.ModuleBoundaryTest' \
  --tests 'com.atlas.PackageLayoutRulesTest' --console=plain
```

- 최종 JUnit XML 집계: 총 45건, 실패, 오류, 건너뜀 각 0건
  - 광고 모듈 9건: `AdDailyCloseTest` 4건, 기존 금액·서비스 시험 5건
  - 애플리케이션 36건: 스케줄러 4건, 표 소유권 4건, 모듈 경계 11건, 패키지 17건
- 단위 검증: 시작일·한도, paused 무쓰기, shadow 대조, 실패 범위 분리, UTC 자정의 상한 유지, 재시도와 명세 해시
- V73 정적 검사: 첫 구현 커밋 `b9785b5f`에서 `python3 scripts/db/migration-lint.py --base origin/main --head HEAD` 종료 0, 지적 0건
- 설정 경로: [ADR-0127](../02-decisions/adr/ADR-0127-config-keys-must-reach-settings-and-internal-values-are-constants.md)에 따라 Compose 환경 변수와 `application.yml` 설정 키 대조
- Compose 대조 조건: 기본값, shadow와 한도 15, 7, 3, guarded와 빈 시작일, 배치 한도 0
- 판정 경계: application 서비스 환경 변수의 전달값 검증으로 한정, 실제 기동 결과와 구분
- 11시 실행 당시 보류: V73 실제 적용, PostgreSQL 통합 시험, Docker 이미지·Compose 기동, 복구 부하 및 전체 `clean check`
- 이후 재검증: [PostgreSQL 재실행과 축소 정합성 재생](#postgresql-재실행과-축소-정합성-재생)의 별도 실행 기록
- 제한: 다른 작업의 컨테이너 종료·재사용, 전역 볼륨 정리, 운영 DB 접속 금지

## 격리 환경 재현

```bash
set -euo pipefail
: "${JAVA_HOME:?JDK 25 설치 경로 지정}"
export JAVA_HOME ATLAS_TEST_FORKS=1
unset ATLAS_TEST_SHARD
source load-tests/lib/atlas-local.sh
RUN_LOG_DIR="$ATLAS_LOCAL/out/issue-1340/$(date -u +%Y%m%dT%H%M%SZ)"
unset ATLAS_OUT
mkdir -p "$RUN_LOG_DIR"
git rev-parse HEAD > "$RUN_LOG_DIR/revision.txt"
./gradlew --no-daemon --max-workers=2 :Atlas-application:test --rerun-tasks \
  --tests 'com.atlas.ad.AdDailyCloseIntegrationTest' --tests 'com.atlas.ad.AdDailyCloseRecoveryTest' \
  --tests 'com.atlas.ad.AdServingIntegrationTest' --tests 'com.atlas.schema.BaselineSchemaIntegrationTest' \
  --tests 'com.atlas.schema.EnumCheckConstraintContractTest' \
  --tests 'com.atlas.schema.FlywayConcurrentMigrationIntegrationTest' --console=plain \
  | tee "$RUN_LOG_DIR/integration.log"
ATLAS_1340_LOAD=1 ./gradlew --no-daemon --max-workers=2 :Atlas-application:test --rerun-tasks \
  --tests 'com.atlas.ad.AdDailyCloseLoadTest' --console=plain | tee "$RUN_LOG_DIR/smoke.log"
```

| 시험 | 입력·기준 |
|---|---|
| 동시성 | 한 작업이 명세 저장 직전 대기, 다른 작업이 같은 쌍에 접근. 두 번째 작업의 확정 0건, 첫 작업의 최초 행과 명세 한 세트 |
| 시점 역전 | S 뒤 별도 연결에서 10,000원 환불 완료. 최초 순액 20,000원 유지, 보정 뒤 차이 −10,000원 한 건 |
| 부분 실패 | 한 건의 보정만 실패하거나 명세 저장 직후 예외 발생. 해당 쌍은 미확정, 정상 캠페인은 7,000원 확정 |
| 전체 롤백 | 두 번째 전환 직전 예외로 첫 번째까지 롤백, 해당 회차 전체 마감 차단 |
| 누락일 | 최신 날짜 먼저 저장 후 중간 날짜 한 쌍 실패. 30초 뒤 그 쌍만 재처리 |
| 복구 | 잠금 시간 초과 뒤 재개, 반복 실패 5회 뒤 세대 일치 조건으로 수동 재개, 기존 행과 후발 증거의 변경 거부 |
| 출처 | 같은 합계의 다른 환불, 부분 항목, 적격 주문이 남은 닫힌 클릭은 검토 분리 |
| 조회 | 0원 무거래일 제외, 전액 환불일 표시, UTC 하루 경계 ±1µs 판별 |

## PostgreSQL 재실행과 축소 정합성 재생

2026-12-16 UTC, `f654f0d3` 고정 작업트리에서 별도 실험 태그로 잠금을 확보했다. 이전에는 다른 작업 때문에 가드가 차단했고, 이번에는 실제 가드가 검사한 실행 중 실험 컨테이너가 0개였다. 새 PostgreSQL 18.6 컨테이너에서 클래스별 독립 DB를 만들었으며, 종료 뒤 컨테이너가 사라진 것을 가드로 확인했다.

| 시작~종료 UTC | 실행 | 종료 코드와 증거 |
|---|---|---|
| 12:03:07~12:04:07 | 아래 ③ | 0, 7개 클래스의 40건 통과, 실패, 오류, 건너뜀 0건 |
| 12:04:19~12:04:49 | 아래 ④ | 0, `AdDailyCloseLoadTest` 1건 통과, 내부 균등·편중 재생 10회 |

```bash
: "${JAVA_HOME:?JDK 25 설치 경로 지정}"
export JAVA_HOME ATLAS_TEST_FORKS=1
export DOCKER_HOST="$(docker context inspect colima --format '{{.Endpoints.docker.Host}}')"
export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
unset ATLAS_TEST_SHARD ATLAS_1340_SIZE ATLAS_1340_REALTIME
source load-tests/lib/atlas-local.sh
RUN_LOG_DIR="$ATLAS_LOCAL/out/issue-1340/$(date -u +%Y%m%dT%H%M%SZ)"
unset ATLAS_OUT
mkdir -p "$RUN_LOG_DIR"
# ③
timeout -k 20s 8m ./gradlew --offline --no-daemon --max-workers=2 --console=plain \
  :Atlas-application:test --tests com.atlas.ad.AdDailyCloseIntegrationTest \
  --tests com.atlas.ad.AdDailyCloseRecoveryTest --tests com.atlas.ad.AdServingIntegrationTest \
  --tests com.atlas.schema.BaselineSchemaIntegrationTest \
  --tests com.atlas.schema.EnumCheckConstraintContractTest \
  --tests com.atlas.schema.FlywayConcurrentMigrationIntegrationTest \
  --tests com.atlas.application.config.ConfigEnvVarReachabilityTest | tee "$RUN_LOG_DIR/integration.log"
# ④
ATLAS_1340_LOAD=1 timeout -k 20s 5m ./gradlew --offline --no-daemon --max-workers=2 \
  --console=plain :Atlas-application:test --tests com.atlas.ad.AdDailyCloseLoadTest | tee "$RUN_LOG_DIR/smoke.log"
```

- 실제 Flyway 적용: 빈 스키마에 66개 migration 적용, 마지막 `v73`, 애플리케이션 표 109개와 Flyway 이력 표 1개
- 마감, 복구 시험 12건: 같은 연결, 스냅숏, 두 작업자의 같은 쌍 경합, 전체, 부분 롤백, 잠금 시간 초과, 보류, 재개, 후발 차이, 자정 경계 확인
- 광고 회귀 16건, 스키마 계약 8건, Compose 환경 변수 도달 4건
- 최초 결과 보존: `ad_conversion_daily_snapshot` 변조 거부, V73에 최초 명세 보관, 늦은 환불은 원래 순액과 별도 차이 행

| 분포 | 비교 쌍 | A 저장/누락 | B 저장/누락 |
|---|---:|---:|---:|
| 균등 | 4 | 12/36 | 48/0 |
| 한 캠페인 80% 편중 | 4 | 8/40 | 48/0 |
| 합계 | 8 | 20/76 | 96/0 |

- 입력: 회당 합성 전환 36건과 대상 12쌍. 분포별 예열 1회씩 포함 총 전환 360건, 대상 120쌍
- B의 비교 8회: 재생 호출 1회차에서 각각 12쌍 확정. 원천 전환·항목 ID와 금액 양방향 일치, 후발 차이 0건
- 해석: 누락 수는 거래 없는 날도 포함한 마감 대상 쌍 수. 누락 매출이나 환불 건수와 구분
- 원자료: 실행 ID `20261216T120305Z`, 결과 ID `close-2529558904323728202`, 같은 실행의 JUnit XML 및 셸 로그와 종료 코드
- SHA-256: `timeline.csv` `c4d5ea90f5ce7b96ffc4e2d595e67d75e75dd9da8d92af8e312bc58c76e5893d`, `snapshots.csv` `b60a2d655dd295d7dcf4a1cc512358940b1c3f68c13575ba7b2411d9e9a9b4cc`
- 판정 한계: 호스트 부하 1분 평균 8.92~10.90 관찰, 부하 실험의 시작 기준 `< 8` 미충족. 축소 시험은 정합성만 확인했으며 지연, 처리량, 용량 개선 근거에서 제외

## 로컬 Compose 전환·재기동

새 Compose 프로젝트 `atlas1340exp20261216120518`에서 합성 자료로 검증했다. 내부 네트워크, 루프백 관리 주소, 결제 제공자·LLM 비활성, 별도 PostgreSQL 볼륨을 사용했다. 기본 Docker 엔진 빌더로만 이미지를 만들었다. 작업트리 기준 `5d9d63ac`의 JAR에 V73이 있고 #1346의 정산 V2가 없음을 아카이브에서 직접 확인했다.

| 시작~종료 UTC | 명령·입력 | 종료 코드와 결과 |
|---|---|---|
| 12:05:26~12:05:54 | `docker compose ... build --builder default application` | 0, 전용 이미지 생성 |
| 12:05:54~12:06:15 | `up -d --no-build postgres mailpit application`; readiness·Flyway 이력 조회 | 0, `paused`, `UP`, V67, V73 표 미생성 |
| 12:06:15~12:06:31 | 합성 전환·기존 마감 주입, `up -d --no-build --no-deps --force-recreate application` | 0, V73 적용, `shadow` 일치 지표 1건, 진행 표 0행, 기존 마감 1행 유지 |
| 12:06:31~12:06:44 | `guarded`로 동일 서비스 재생성, 해당 날짜와 캠페인만 조회 | 0, `SEALED`·`LEGACY_REVIEW` 각 1행, 신규 순액 20,000원과 최초 명세 2행, 후발 차이 0행 |
| 12:06:44 | `kill -s SIGKILL application`, 완료 환불 10,000원 입력·커밋, `start application` | 각 0, 이 시점의 재기동 완료 여부는 미확인 |
| 12:06:44~12:08:33 | 초기 재기동 readiness와 전용 프로젝트 정리 | 각 1, Colima 중단으로 Docker 소켓 연결 실패 |
| 12:08:37~12:08:55 | `timeout -k 10s 120s colima start -p default` | 0, 기존 VM 1회 재기동, 18초 |
| 12:09:29~12:09:33 | 기존 프로젝트 ID, 레이블 대조와 `start postgres mailpit`, 환불 존재 조회 | 0, 새 DB, 재시드 없이 기존 WAL 복구, 최초 순액 20,000원과 완료 환불 1행 |
| 12:09:33~12:10:22 | 동일 앱 `start application`, 루프백 포워딩으로 readiness 조회, 실제 DB 대조 | 0, `UP`, 최초 순액 20,000원·명세 2행 유지, 후발 차이 `ADDED` −10,000원 1행, 기존 90 micros `UNKNOWN_BASELINE` 유지 |

- 실제 장애 증거: Colima 로그의 12:06:47 UTC 마지막 상태 기록 뒤 중단, `colima status`와 `docker info` 각 1. 중단 원인 미확인, 앱 종료와 VM 중단 사이 인과관계 주장 제외
- PostgreSQL 원자료: 12:09:30 UTC 비정상 종료 탐지, WAL redo·복구 체크포인트 뒤 12:09:31.002 UTC 연결 수락. VM 재시작 전 DB에 커밋한 합성 환불 1행의 재시드 없이 조회
- 복구 후 애플리케이션과 관리 연결: 동일 컨테이너에서 앱 기동 확인, 내부망의 호스트 게시 포트가 열리지 않아 확인용 `127.0.0.1` 포워딩을 임시로 연결·해제
- 원자료 실행 ID: `20261216T120518Z`, `20261216T120927Z`
- 무결성: JAR SHA-256 `269deb5f1b399a9c8d47ad2b03e0fd0f07db7292311e33175df9cc637a3587e2`, 전용 앱 이미지 digest `sha256:2683f054a2d973a31d271b53d4ab2b33db343cac61c263e7444cbac8572c06c0`
- 재현 명령과 SQL: 원자료 `steps.tsv`, `compose.override.yml`, `seed.sql`, `refund.sql`; 재현 절차 ID `20261216T115900Z`
- 남은 검증: `./gradlew clean check` 전체, 100캠페인 × 30일, 10만 건 본실험, 실시간 30초 주기 복구 목표, #1338, #1339 통합 SHA의 회귀 검증

## 실제 화면 시도와 재현 기준

- 최초 시도: 12:10:22~12:12:53 UTC, `timeout -k 10s 150s docker compose ... up -d --no-build grafana`, 종료 124
- 차단 지점: 공식 renderer의 396.7 MB 레이어 다운로드 완료 뒤 압축 해제 중 상한 초과, renderer 이미지 조회 1, Prometheus 조회 가능 표본 0개·PNG 0장
- 정리: 12:12:54 UTC `down --timeout 15 --volumes` 종료 0, 전용 프로젝트의 컨테이너, 볼륨, 내부 네트워크만 제거. 12:13:11 UTC 남은 자원 0개, 잠금 해제 확인
- 재현 조건: 다른 실험이 없는 창에서 공식 renderer digest를 분리해 내려받고 `docker image inspect`로 이미지 확인 후 다음 합성 전환 재현
- 화면의 표본 기준: 실제 Prometheus의 `up{job="Atlas-application"}` 및 `atlas_ad_close_difference_total{kind="ADDED"}`에서 각 4개 이상 원본 표본 확인, 목표값과 조회 데이터 일치 검사
- 캡처 범위: 지표의 첫, 마지막 원본 표본 epoch ms와 최대 한 번의 수집 간격 이내 여유. 실제 값과 시각을 저장하고, `render-panel.sh`의 해상도, 범위를 고정한 뒤 빈 데이터 여부 직접 확인
- 시간 비교 금지: 새 측정의 캡처는 12:10:22 UTC의 재기동과 별개인 후속 합성 재현. 원래 실행의 SQL·WAL 기록 유지
- 검증 가능한 SHA-256: `late-difference.log` `ca2fcd87878e56d6467f49a46d7324849a53440d0e0967a3b8b5c6b12cfa9e94`, `pg-crash-recovery.log` `5ead16830e0a5c50aab29db5f0265906abf62b7f84c77e5b53ff61a9ee381fe6`

### 후속 합성 재현의 실제 Grafana 화면

별도 실행 `20261216T123052Z`에서 같은 구현의 이미지를 새 V73 시험 DB에 기동했다. 원천 자료를 새로 적재하고 소유 앱을 강제 종료한 뒤 완료 환불을 커밋하고 다시 기동했다. 이 화면은 앞서 기록한 Colima 중단의 화면이 아니라, 같은 마감 계약을 재확인한 후속 합성 시험이다.

| 단계 | UTC | 종료 코드와 결과 |
|---|---|---|
| 실제 가드와 구성 | 12:30:55~12:30:56 | 각 0, 다른 실험 컨테이너 0, 공식 renderer digest 확인 |
| `docker compose ... up -d --no-build grafana` | 12:30:56~12:30:59 | 0, 새 애플리케이션과 관측 스택 기동 |
| 최초 마감과 앱 중단·재기동 | 12:31:09~12:31:47 | 각 0, 순액 20,000원과 명세 2행 보존, 10,000원 환불의 `ADDED` 차이 1행 |
| Prometheus 원본 표본 조회 | 12:31:47~12:32:03 | 0, `up` 11점 및 `ADDED` 4점 검증 |
| 공식 renderer의 5초 정렬 재렌더 | 완료 12:33:56 | 0, 실제 패널 PNG 두 장과 오프라인 증거 검사 통과 |
| `docker compose ... down --timeout 15 --volumes` | 12:33:57~12:33:59 | 0, 전용 컨테이너와 볼륨 및 네트워크 정리, 잠금 해제 |

| 화면 | 원본 Prometheus 범위 UTC | 최종 화면 범위 UTC(절대 epoch ms) | 보는 법 |
|---|---|---|---|
| `exp225-app-reachability.png` | 12:31:12.177~12:32:02.176, 11점 | 12:31:15~12:32:05 (`1797424275000`~`1797424325000`) | `up`의 1→0→1. 원본 첫 0은 12:31:32.176, 재기동 뒤 첫 1은 12:31:47.179 |
| `exp225-late-refund-count.png` | 12:31:47.179~12:32:02.176, 4점 | 12:31:50~12:32:05 (`1797424310000`~`1797424325000`) | 후발 `ADDED` 누적 횟수 1의 연속 관측, 환불 네 건이 아닌 한 건의 누적 횟수 |

원본 scrape 시각과 Grafana 쿼리의 표시 시각은 다르다. 5초 표시 간격에 맞춰 각 원본의 첫 값과 마지막 값을 그래프에 담고 양쪽 빈 구간을 제거했다. 그래프에서 보이는 구간을 정확한 장애 시간이나 실제 서비스 복구 시간으로 해석하지 않는다.

- 데이터 교차 확인: `up{job="Atlas-application"}`과 `atlas_ad_close_difference_total{kind="ADDED"}`의 원본 Prometheus 결과, 같은 실행의 실제 SQL `20000000000 | ADDED | -10000000000 | 2`
- 패널 `exp225-ad-close-actual`: Prometheus 데이터 소스 `atlas-prometheus`, 5초 표시 간격
- 공식 renderer `sha256:cfa6c8f63e6d626f90208f2880f15bd5facc279daec1b9bb642af07aa850d95e`, 두 화면 `image/png` 1600×720, 실제 범례와 시리즈 확인 및 텍스트·EXIF 메타데이터 0
- 증거 SHA-256: `exp225-app-reachability.png` `6f5710e20e2be257b8b2a76e50e6ff4b8014602eb85b9cf7d12b22df6c6729a9`, `exp225-late-refund-count.png` `81f58b8f15010bed5abdd86f2cc94ed427f45c286b736f0b5455c89ea59d4af3`
- 원본 SHA-256: `prometheus-up.json` `4e2c2e1ba867c10e501254cabe323428c650a4cf4e03152a1ed94e1b3dbcc7e7`, `prometheus-adjustment.json` `2345680f7d30d75237339d31ab171a5df589bc87c701a0372e09d3e0036a6f36`
- 제외본: 기본 15초 표시 간격의 한 점짜리 Grafana 화면과 빈 Prometheus 대안. 초기 자동 검토는 종료 3이며 최종 독립 재렌더와 검사에만 종료 0 적용

```bash
source load-tests/lib/atlas-local.sh
CAPTURE_DIR="$ATLAS_LOCAL/out/issue-1340/20261216T123052Z"
: "${GRAFANA_URL:?격리 Grafana의 루프백 주소 지정}"
export RENDER_WIDTH=1600 RENDER_HEIGHT=720 RENDER_TZ=UTC RENDER_THEME=light
bash load-tests/evidence/render-panel.sh exp225-ad-close-actual 1 \
  1797424275000 1797424325000 "$CAPTURE_DIR/exp225-app-reachability.png"
bash load-tests/evidence/render-panel.sh exp225-ad-close-actual 2 \
  1797424310000 1797424325000 "$CAPTURE_DIR/exp225-late-refund-count.png"
```

## 후보별 트랜잭션 통합 뒤 검증 범위

위 전체 롤백 기록과 Grafana 화면은 #1340의 독립 커밋에서 얻었다. [PR #1346](https://github.com/Neo1228/ATLAS/pull/1346)과 [PR #1354](https://github.com/Neo1228/ATLAS/pull/1354)의 후보별 커밋을 받아들인 뒤에는 같은 이름의 마감 작업이라도 전환 쓰기 경계가 다르다.

| 통합 후 확인 대상 | 판정 |
|---|---|
| 두 후보 중 뒤 후보 롤백 | 먼저 성공한 전환과 해당 캠페인의 마감 유지, 실패 후보만 다음 실행에서 재시도 |
| 점검 앞당기기 | 커밋한 전환과 새 전표가 가리키는 원 전환의 이벤트 ID만 전달, 롤백한 후보의 전달 0건 |
| 영향 범위 | 전환은 결제 귀속일이나 확인 가능한 클릭 창, 보정은 원 전환 UTC 날짜, 전역 조회 실패는 전체 차단 |
| 중단 | 귀속 `pause`나 외부 트랜잭션에서 신규 마감 불가, 기존 고객 환불 유지 |

위 조건은 [통합 시험](../../Atlas-application/src/test/java/com/atlas/ad/AdDailyCloseIntegrationTest.java)의 독립 판정이다. 이 통합본의 DB 검증 결과와 결과 화면은 앞선 실행 결과에서 가져오지 않는다.

## 부하 조건과 한계

- 축소 시험: 회당 4캠페인 × 3일, 전환 36건
- 본 실험: 위 부하 명령에 `ATLAS_1340_SIZE=full` 추가, 회당 100캠페인 × 30일과 전환 10만 건
- 분포: 균등, 단일 캠페인 80% 편중을 각각 1회 예열 후 AB, BA, BA, AB 순서로 4쌍 비교, 마지막 캠페인은 무전환 대조군
- 원자료: 시험 출력의 `close-*` 아래 `input.csv`, `barriers.csv`, `snapshots.csv`, `late-diff.csv`, `timeline.csv`, `resources.json`
- 입력 생성기에서 원금과 건수의 기대값을 독립 계산하고, 전환별 원본 ID, 항목 ID, 금액과 양방향 차집합 확인
- A의 임시 표 준비 시간과 B의 추가 원천 조회 비용이 다르므로 단순 속도 배수 비교 금지
- 기본 실행은 회차 사이 대기 없는 수동 복구. 실제 30초 간격 비교는 별도 실행에 `ATLAS_1340_REALTIME=1` 추가
- 대량 시험의 원천은 전환과 항목으로 한정, 지연 환불·출처 변경은 별도 통합 시험에서 검증
- 컨테이너 CPU와 메모리 한도는 자동 추정 대신 별도 수집, 누적 DB 크기와 캐시 온도에 따른 편향 분리
- 미측정: 정상, 장애 30회씩, 경합, 중단 경계 각 100회, 프로세스 강제 종료, 재시작, 단계별 p50/p95/p99와 실제 2시간 복구 목표
- 운영 전제: 실험 결과와 시작일 승인 전 `paused` 유지
