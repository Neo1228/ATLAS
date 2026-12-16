# EXP-225 광고 전환 일별 마감의 완결성·중단 복구 검증

- 상태: 단위·계약 검증 완료, PostgreSQL 실험 보류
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
| 11:10:26~11:11:08 | 아래 ② | 0, 체크스타일·패키지·소유권·모듈 경계 및 단위 시험 통과 |
| 11:10:37 | `docker compose -f compose.yaml config --quiet` | 0, 기본 프로필의 설정 해석 확인 |
| 11:16:00 | 기본 프로필의 Compose JSON에서 application 조회 | 1, 해당 프로필에 postgres와 mailpit만 포함 |
| 11:16:08 | `docker compose --env-file /dev/null -f compose.yaml --profile '*' config --format json` | 0, application 설정 3조건 × 5키 일치 |
| 11:09:50~11:11:48 | 메인 저장소의 `.omp/scripts/measure-lock.sh guard` | 6, 다른 작업의 Testcontainers 실행 중 |

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@25 ATLAS_TEST_FORKS=1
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

- 최종 JUnit XML 집계: 총 45건, 실패·오류·건너뜀 각 0건
  - 광고 모듈 9건: `AdDailyCloseTest` 4건, 기존 금액·서비스 시험 5건
  - 애플리케이션 36건: 스케줄러 4건, 표 소유권 4건, 모듈 경계 11건, 패키지 17건
- 단위 검증: 시작일·한도, paused 무쓰기, shadow 대조, 실패 범위 분리, UTC 자정의 상한 유지, 재시도와 명세 해시
- V73 정적 검사: 첫 구현 커밋 `b9785b5f`에서 `python3 scripts/db/migration-lint.py --base origin/main --head HEAD` 종료 0, 지적 0건
- 설정 경로: [ADR-0127](../02-decisions/adr/ADR-0127-config-keys-must-reach-settings-and-internal-values-are-constants.md)에 따라 Compose 환경 변수와 `application.yml` 설정 키 대조
- Compose 대조 조건: 기본값, shadow와 한도 15·7·3, guarded와 빈 시작일·배치 한도 0
- 판정 경계: application 서비스 환경 변수의 전달값 검증으로 한정, 실제 기동 결과와 구분
- 미실행: 컨테이너 기동이 필요한 V73 실제 적용, PostgreSQL 통합 시험, Docker 이미지·Compose 기동과 스모크, 복구 부하 및 전체 `clean check`
- 다음 조치: 기존 작업 종료 후 잠금 소유권·컨테이너 격리 확인, 새 시험 DB에서 아래 순서로 재검증
- 제한: 다른 작업의 컨테이너 종료·재사용, 전역 볼륨 정리, 운영 DB 접속 금지

## 격리 환경 재현

```bash
set -euo pipefail
export JAVA_HOME=/opt/homebrew/opt/openjdk@25 ATLAS_TEST_FORKS=1
unset ATLAS_TEST_SHARD
export ATLAS_OUT="$PWD/.local/out/issue-1340/$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$ATLAS_OUT"
git rev-parse HEAD > "$ATLAS_OUT/revision.txt"
./gradlew --no-daemon --max-workers=2 :Atlas-application:test --rerun-tasks \
  --tests 'com.atlas.ad.AdDailyCloseIntegrationTest' --tests 'com.atlas.ad.AdDailyCloseRecoveryTest' \
  --tests 'com.atlas.ad.AdServingIntegrationTest' --tests 'com.atlas.schema.BaselineSchemaIntegrationTest' \
  --tests 'com.atlas.schema.EnumCheckConstraintContractTest' \
  --tests 'com.atlas.schema.FlywayConcurrentMigrationIntegrationTest' --console=plain \
  | tee "$ATLAS_OUT/integration.log"
ATLAS_1340_LOAD=1 ./gradlew --no-daemon --max-workers=2 :Atlas-application:test --rerun-tasks \
  --tests 'com.atlas.ad.AdDailyCloseLoadTest' --console=plain | tee "$ATLAS_OUT/smoke.log"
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

## 부하 조건과 한계

- 축소 시험: 회당 4캠페인 × 3일, 전환 36건
- 본 실험: 위 부하 명령에 `ATLAS_1340_SIZE=full` 추가, 회당 100캠페인 × 30일과 전환 10만 건
- 분포: 균등·단일 캠페인 80% 편중을 각각 1회 예열 후 AB·BA·BA·AB 순서로 4쌍 비교, 마지막 캠페인은 무전환 대조군
- 원자료: `$ATLAS_OUT/close-*` 아래 `input.csv`, `barriers.csv`, `snapshots.csv`, `late-diff.csv`, `timeline.csv`, `resources.json`
- 입력 생성기에서 원금과 건수의 기대값을 독립 계산하고, 전환별 원본 ID·항목 ID·금액과 양방향 차집합 확인
- A의 임시 표 준비 시간과 B의 추가 원천 조회 비용이 다르므로 단순 속도 배수 비교 금지
- 기본 실행은 회차 사이 대기 없는 수동 복구. 실제 30초 간격 비교는 별도 실행에 `ATLAS_1340_REALTIME=1` 추가
- 대량 시험의 원천은 전환과 항목으로 한정, 지연 환불·출처 변경은 별도 통합 시험에서 검증
- 컨테이너 CPU와 메모리 한도는 자동 추정 대신 별도 수집, 누적 DB 크기와 캐시 온도에 따른 편향 분리
- 미측정: 정상·장애 30회씩, 경합·중단 경계 각 100회, 프로세스 강제 종료·재시작, 단계별 p50/p95/p99와 실제 2시간 복구 목표
- 운영 전제: 실험 결과와 시작일 승인 전 `paused` 유지
