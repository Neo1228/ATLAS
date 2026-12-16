# EXP-224 누적 전환 이력에 따른 광고 환불 반영 지연

- 날짜: 2026-12-16
- 트래픽 인벤토리: [S0/none](traffic-scenario-inventory.md), 소량 진단 1쌍, 용량 행렬 0회, 용량 주장 미해당
- 상태: 빌드와 단위 시험, PostgreSQL 복구 및 소량 A/B 진단 완료. 전체 용량 행렬 미실행
- 추적: [#1339](https://github.com/Neo1228/ATLAS/issues/1339), [실험 계획](../plans/issue-1339-ad-refund-scaling.md), [ADR-0183](../02-decisions/adr/ADR-0183-ad-conversion-refund-adjustment.md), [ADR-0186](../02-decisions/adr/ADR-0186-ad-dispute-allocation-and-daily-snapshot.md)

## 문제 정의

오늘 끝난 환불 건수가 같아도 과거 주문이 많으면 광고주의 매출 화면에 환불액이 늦게 반영될 위험이 있다. 지연의 원인이 과거 전환을 다시 읽는 비용인지, 앞선 작업의 점유 시간인지 분리해야 한다. 광고 장애가 고객의 환불까지 지연시켜서는 안 된다.

## 개선 전과 가설

[기존 보정](../../Atlas-ad/src/main/java/com/atlas/ad/service/impl/AdServingServiceImpl.java)은 매번 처음부터 페이지를 넘긴다. 한 전환을 대조할 때마다 별도 트랜잭션에서 예약을 잠근다. [스케줄러](../../Atlas-application/src/main/java/com/atlas/application/service/AdConversionScheduler.java)는 전환, 보정 및 일별 캡처가 끝난 시점부터 30초를 기다린다.

[EXP-205](EXP-205-ad-conversion-adjustment.md)의 600건에 세 번의 poll이 필요하다는 가정은 현재 코드와 다르다. 페이지가 200건이어도 한 번에 끝까지 읽는다. [EXP-208](EXP-208-remaining-limits-measurement.md)에서 600건 전체의 첫 처리 4,450.4ms와 재실행 1,591.1ms는 각 1회 측정값이다. 개별 환불의 p95도, 최악 지연의 상한도 아니다.

| 가정 | 비교 대상 | 반증 조건 |
|---|---|---|
| H1. 과거 이력 때문에 신규 환불 지연 증가 | 변경 600건 고정, 이력 0건 / 1만 건 / 10만 건의 유휴 순회와 정상 유입 | 차이를 설명하는 주된 원인이 선행 작업 대기, GC 또는 계측 비용인 경우 |
| H2. 페이지 확대로는 건별 잠금 비용 절감 곤란 | A 200건과 B 600건의 페이지 조회, 예약 잠금 및 SQL 횟수 | B만으로 정상군의 지연, 정합성 및 원천 보호 기준 충족 |
| H3. 변경 우선 대조의 추가 상태를 정당화할 비용 차이 | A/B 한계 확인 후에만 C와 같은 조건 비교 | 한계 미확인, 시각 열 추가 미승인 또는 복구 실패 |

## 변경 범위

실험과 테스트만 바꿨다. 광고의 주문 조회 방향, 원장 키, 환불 금액 계산, 스케줄러 기본값과 Flyway 파일은 그대로다. 광고 모듈의 운영 SQL도 [소유권 검사](../../Atlas-application/src/test/java/com/atlas/ModularDataOwnershipTest.java)에 포함했다. 테스트의 독립 판정기는 운영 모듈을 거치지 않고 합성 입력과 주문 원천을 읽는다.

| 구성 | 역할 |
|---|---|
| [데이터 준비](../../Atlas-application/src/test/java/com/atlas/ad/AdAdjustmentDataset.java)와 [시드 SQL](../../Atlas-application/src/test/resources/ad-adjustment/seed.sql) | 매 실행 전용 PostgreSQL 18.6과 Flyway, 제약과 트리거 유지, 서비스로 만든 전환과 일괄 시드의 소량 대조 후 웜업 롤백 |
| [유입·관측](../../Atlas-application/src/test/java/com/atlas/ad/AdAdjustmentTraffic.java) | 고정 도착 시각, 독립 트랜잭션의 실제 환불 상태 변경, 별도 연결의 미완료 키 재조회 |
| [계측](../../Atlas-application/src/test/java/com/atlas/ad/AdAdjustmentTelemetry.java) | 실행 단계별 JDBC 호출과 예약 잠금, DB와 Hikari 통계, JVM 자원과 컨테이너 CPU |
| [실행기](../../Atlas-application/src/test/java/com/atlas/ad/AdAdjustmentScaleIntegrationTest.java)와 [판정기](../../Atlas-application/src/test/experiments/ad_adjustment_report.py) | 교차 실행, 차집합, 순액과 원본 해시 검사, 회차별 지연과 불완전한 증거 분리 |
| [복구 시험](../../Atlas-application/src/test/java/com/atlas/ad/AdAdjustmentRecoveryIntegrationTest.java) | 같은 시각의 페이지 경계, 늦은 완료와 전환, 확정 손실 상한, 보정 롤백과 잠금 제한, 앱 교체와 경합, 일별 스냅숏 불변성 |
| [환불 수명주기 시험](../../Atlas-application/src/test/java/com/atlas/order/OrderRefundLifecycleIntegrationTest.java) | 테스트 DB의 광고 원장과 예약을 잠근 채 로컬 결제 대역으로 고객 환불 및 재시도, 재고와 분개 확인 |

### 조건과 입력

모든 규모와 기준은 운영 관측값이 아닌 **추정**이다. A/B는 AB → BA → BA → AB 순서로 네 쌍을 비교한다. 매 실행마다 DB를 다시 만들며, 이미지 ID, JDK와 메모리가 같은 실행을 비교한다. 원본 해시, 시드와 커밋도 일치해야 한다. `track_commit_timestamp`와 `pg_stat_statements`를 쓰므로 공유 PostgreSQL에 설정을 덮어쓰지 않는다.

- 자원: DB 2 vCPU·4GiB, JDK 25, 시험 JVM 힙 1GiB, Hikari 최대 32개, Gradle 시험 fork 1개
- 이력: 0건 / 10,000건 / 100,000건, 미차감 70% / 부분 차감 20% / 전액 차감 10%, UTC 기준 31일 전 전환과 다음 날 환불 요청
- 동률: 동일 전환 시각, 고정 UUID 순서, 변경 대상 600건의 앞과 중간, 끝에 각 200건
- 유휴군 `idle`: 상태 변경 없는 이력 + 600건, 환불 지연 N/A
- 일괄군 `burst`: 환불 600건, 1건당 수량 2개 중 1개 환불, 보정 합계 −6,000,000,000,000 micro-won
- 연속군 `steady-one`: 50ms마다 1항목 환불 1건, 180초 동안 3,600건
- 연속군 `steady-two`: 100ms마다 2항목 환불 1건, 180초 동안 1,800건과 무변경 전환 1,800건
- 원천 지연: 고정 도착 시각과 실제 실행 사이의 제출 지연, `OrderRefundRepository.updatePaymentStatus` 트랜잭션의 처리 시간 구분

### 실행 단계와 관찰 범위

| `ATLAS_1339_PHASE` | 가설 검증 범위 |
|---|---|
| `before` | 일괄 입력 종료 또는 연속군의 첫 응답 직후 스케줄러 시작 |
| `after` | 첫 보정 페이지를 읽은 직후 유입 시작, 회차를 놓친 입력의 30초 대기 포함 |
| `adjustment` | 유휴·일괄군에서 보정만 한 번 실행한 뒤 별도 전체 재검사 |
| `observer-off` | 보정 단독 실행 중 관측 중단, 종료 뒤 한 번만 읽어 수집 비용 비교 |
| `busy` | 같은 작업자의 만료 처리와 2초 선행 작업 점유를 더한 합성 대조군 |
| `cold` | 웜업 없이 새 앱과 DB에서 실행한 별도 대조군, OS 페이지 캐시 초기화 보장 제외 |

정상군은 `before`와 `after`다. 이미 가동 중인 작업자의 회차를 비교하므로 최초 기동 지연 15초는 더하지 않는다. 수동으로 실제 스케줄러를 호출하고 완료 뒤 30초를 기다린다. 회차 간 대기는 반영하지만 운영 스케줄러의 다른 작업이 만드는 대기 분포를 재현하지는 않는다.

`xmin`으로 환불 상태 변경과 마지막 필수 보정 행의 커밋 시각을 읽는다.

별도 연결에서 100ms마다 아직 관측하지 못한 출처를 묶어 조회한다. 한 환불에 두 항목이 있으면 둘 다 보여야 완료다. 환불 커밋부터 보정 커밋까지와 최초 관측까지의 분포를 구분한다. 관측 쿼리 자체가 100ms를 넘을 수도 있어 그 간격을 오차 상한으로 단정하지 않는다.

마지막 입력 응답 후 300초까지 관측한다. 전부 보이면 일찍 끝내고, 기한에 실행 중인 회차는 끝까지 기다리되 관측 마감 후 반영분을 성공 표본으로 되돌리지 않는다.

커밋 시각이 비면 단조 시계의 마지막 미관측·관측 구간만 보조 자료로 남긴다. 응답 실패나 미완료를 뺀 분포와 +∞로 포함한 분포를 함께 기록한다. p95는 오름차순 `ceil(0.95 × N)`번째다.

### 판정과 중단 기준

1. 각 정상 반복에서 최초 관측 p95 60초 이하, 미완료, 원천 오류 및 시각 누락 0건 목표(추정)
2. 양방향 차집합과 순액 오차 0건, 중복·원본 변경과 재검사 추가분 0건 필수
3. B의 원천 처리 p95가 A보다 10% 초과 악화되면 보류(추정)
4. A가 목표를 지키고 B의 효과가 작으면 기본값 200 유지, 선행 작업 점유가 원인이면 [#1334](https://github.com/Neo1228/ATLAS/issues/1334)와 분리
5. A/B 한계와 주문 소유 시각 열 합의 전 C 보류, 진행 위치와 재시도 표, 증분 모드 및 마이그레이션 미도입

## 측정·검증 결과

아래 Gradle 결과의 기준은 `4372c53d885af3cc48826a8f567956a68293dc43`의 Java 코드다. 후속 검토에서 재검사 도중 발생한 예외가 실패 집계에서 빠지는 문제를 찾아 집계 시점을 재검사 뒤로 옮겼다.

재검사 호출 수를 별도 기록하고 관측 작업이 1시간을 넘으면 불완전한 실험으로 중단한다. 후속 변경까지 포함한 `9500cb485c5edb116d4448641b630704bb565b9a`의 Java 코드를 세 번째 Gradle 명령으로 재검증했다.

| 실행 | 종료 코드 | 관찰 결과 |
|---|---:|---|
| 아래 첫 Gradle 명령 | 0 | 시험 코드 컴파일, `bootJar`, 시험 Checkstyle 성공, 28초 |
| 아래 두 번째 Gradle 명령 | 0 | 광고 5건 / 주문 90건 / 결제 106건 / 애플리케이션 33건. 총 234건, 실패나 오류와 건너뜀 각 0건. 53초 |
| 아래 세 번째 Gradle 명령 | 0 | 후속 시험 코드 재컴파일과 Checkstyle 성공. 스케줄러 1건, 모듈 소유권 4건 통과. 17초 |
| Python 판정기 단위 시험 | 0 | 누락과 중복, 시각 역전, 분위수, 비교군 누락, 원천 지연 및 실행 순서 7건 통과 |
| 초기 로컬 `measure-lock.sh guard` 2회 | 6 | 다른 실험의 PostgreSQL 18.6이 종료될 때까지 측정 보류 |
| 독립 PostgreSQL 복구 시험 | 0 | JUnit 1건 통과, 실패나 건너뜀 0건, Gradle 27초 |
| H=10 소량 A/B 직접 보정 시험 | 0 | JUnit 1건과 내부 A/B 한 쌍, 독립 판정기 종료 0, Gradle 24초 |
| 전체 정상군과 원인 분해군 | 미실행 | p95 목표, 운영 한계와 최적화 효과 미확인 |

### 독립 DB 복구와 소량 대조

2026-12-16 UTC, 코드 `40c1b07fcc4a4fc35f996d711a084258149f66e5`에서 복구와 소량 진단을 실행했다. 최초 실제 Docker 가드 확인 뒤 복구를 실행했다. 복구 직후 가드는 일시적으로 남은 테스트 JVM의 Ryuk을 감지해 종료 코드 6을 반환했다. 잠금을 해제한 뒤 Ryuk의 자연 종료와 실제 가드 0을 확인하고 새 잠금으로 파일럿을 시작했다.

| 실행 | 명령 실행 구간(UTC) | 결과 |
|---|---|---|
| PostgreSQL 복구 | 13:23:46 ~ 13:24:15 | 부분 실패, 경합, 재기동과 역순 커밋 시험 1건 통과 |
| H=10, 변경 12건 파일럿 | 13:24:42 ~ 13:25:07 | A=200, B=600. 각 보정 12행, 합계 −120,000,000,000 micro-won |
| 파일럿 독립 판정 | 동일 A/B 자료 | 양방향 차집합과 중복, 순액 차이, 원본 변경 및 재검사 추가분 모두 0건 |

두 비교군 모두 전체 후보 22개가 첫 페이지에 들어갔다. 이 결과는 샘플 입출력과 정합성의 확인이며 페이지 확대의 효과가 아니다. 예약 잠금 중 주문 수명주기 통합 시험과 전체 A/B 용량 행렬은 아직 실행하지 않았다.

### 실제 SQL 실행 계획

동일 파일럿 A의 PostgreSQL 18.6에서 `AdBidRepository.findConvertedCandidates(null, null, 200)`가 사용하는 SELECT를 읽기 전용 트랜잭션 안에서 `EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)`으로 실행했다. 진단 구간은 **2026-12-16 13:25:01.311346 ~ 13:25:01.332284 UTC**다. 같은 진단 트랜잭션의 첫 페이지 계획을 별도로 추출했다.

- 도구: pev2 1.25.0 Plan 탭, 실제 SQL 실행 트리 10개 노드, 1600 × 720
- 보는 법: `ad_event`와 `ad_bid_reservation`의 Hash Join, 시각과 예약 ID의 Sort, 최상위 Limit 순서 확인
- 실행 원자료: 최상위 반환 22행과 공유 버퍼 적중 6블록, 실행 시간의 운영 성능으로의 외삽 금지
- PNG SHA-256: `8133d67650038a20469bb1e2020256b9914b1702d9a064788553a8763b366309`
- 원본 계획 SHA-256: `8b49a4ccd68362a9de0f838108972da0db6cc60e89868c3e5d10b379e3e049b2`
- 검증: 실제 Plan 화면 직접 확인 및 오프라인 이미지 검사 종료 0, JSON 및 로컬 HTML 비게시

SQL 실행 트리는 시계열이 아니며 슬라이딩 시간 범위가 없다. 위 구간은 계획을 얻은 데이터베이스 실행 시각이다. 캡처에는 합성 표본의 구조만 드러나며 주문 ID나 자격 증명은 포함하지 않는다.

### 실행한 명령

```bash
export JAVA_HOME="$HOME/.local/share/mise/installs/java/temurin-25.0.5+8.0.LTS" ATLAS_TEST_FORKS=1
export PATH="$JAVA_HOME/bin:$PATH"
unset ATLAS_TEST_SHARD ATLAS_1339_MATRIX
gradle=(./gradlew --offline --no-daemon --max-workers=1 --console=plain
  '-Dorg.gradle.jvmargs=-Xmx1g -XX:ActiveProcessorCount=2 -Dfile.encoding=UTF-8')
"${gradle[@]}" :Atlas-application:testClasses :Atlas-application:bootJar :Atlas-application:checkstyleTest --continue
"${gradle[@]}" --no-build-cache :Atlas-ad:check :Atlas-order:check :Atlas-payment:check \
  :Atlas-application:checkstyleMain :Atlas-application:test \
  --tests 'com.atlas.application.service.AdConversionSchedulerTest' --tests 'com.atlas.ModuleBoundaryTest' \
  --tests 'com.atlas.ModularDataOwnershipTest' --tests 'com.atlas.PackageLayoutRulesTest' --continue
"${gradle[@]}" --no-build-cache :Atlas-application:testClasses :Atlas-application:checkstyleTest \
  :Atlas-application:test --tests 'com.atlas.application.service.AdConversionSchedulerTest' \
  --tests 'com.atlas.ModularDataOwnershipTest'
python3 -B -m unittest discover -v -s Atlas-application/src/test/experiments -p 'test_ad_adjustment_report.py'
```

### 복구와 파일럿의 실행 명령

아래 명령에서 `gradle`은 위 명령의 배열이다. 전용 잠금 아래 실제 Docker 가드가 0인 때만 실행한다. `ATLAS_1339_MEASURE_TAG`에는 현재 잠금 태그를, `ATLAS_OUT`에는 실행 리비전을 저장한 분리 경로를 넣는다.

```bash
export JAVA_TOOL_OPTIONS='-XX:ActiveProcessorCount=2'
"${gradle[@]}" --no-build-cache :Atlas-application:test \
  --tests 'com.atlas.ad.AdAdjustmentRecoveryIntegrationTest'
# 격리 컨테이너 종료를 확인한 뒤 실제 Docker 가드를 다시 확인
ATLAS_1339_MATRIX=pilot ATLAS_1339_LOAD=burst ATLAS_1339_PHASE=adjustment \
  "${gradle[@]}" --no-build-cache :Atlas-application:test \
  --tests 'com.atlas.ad.AdAdjustmentScaleIntegrationTest'
python3 -B Atlas-application/src/test/experiments/ad_adjustment_report.py "$ATLAS_OUT"
arm="$ATLAS_OUT/pilot-burst-adjustment-h10-p1-A"
jq -e '.position_0_after_0' "$arm/plans.json" > "$ATLAS_OUT/first-page-a.raw.json"
EXPLAIN_WIDTH=1600 EXPLAIN_HEIGHT=720 bash load-tests/evidence/explain-visual.sh \
  "$ATLAS_OUT/first-page-a.raw.json" "$ATLAS_OUT/exp-224-ad-adjustment-first-page.png" -
```

### 독점 실행 환경 확보 후 재현 명령

다른 작업자의 컨테이너는 건드리지 않는다. 로컬 실험 잠금과 자원 여유를 먼저 확인한다. 전용 환경에서만 아래 명령을 실행하고, 환경 설정은 [README](../../README.md)의 Colima 원칙을 따른다. 결제는 로컬 대역만 사용한다.

```bash
set -euo pipefail
if [[ $(docker context show) == colima* ]]; then
  export DOCKER_HOST="$(docker context inspect --format '{{.Endpoints.docker.Host}}')"
  export TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock
fi
docker info --format '{{.ServerVersion}}'
export ATLAS_OUT="$PWD/.local/out/issue-1339/$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$ATLAS_OUT"
git rev-parse HEAD > "$ATLAS_OUT/revision.txt"
"${gradle[@]}" --no-build-cache :Atlas-application:test \
  --tests 'com.atlas.ad.AdAdjustmentRecoveryIntegrationTest' \
  --tests 'com.atlas.ad.AdServingIntegrationTest' \
  --tests 'com.atlas.order.OrderRefundLifecycleIntegrationTest' \
  --tests 'com.atlas.application.service.AdConversionSchedulerTest' \
  | tee "$ATLAS_OUT/recovery.log"
trial() {
  ATLAS_1339_MATRIX="$1" ATLAS_1339_LOAD="$2" ATLAS_1339_PHASE="$3" \
    "${gradle[@]}" :Atlas-application:test --tests 'com.atlas.ad.AdAdjustmentScaleIntegrationTest' \
    | tee "$ATLAS_OUT/$1-$2-$3.log"
}
report=Atlas-application/src/test/experiments/ad_adjustment_report.py
trial pilot burst before
python3 -B "$report" "$ATLAS_OUT" > "$ATLAS_OUT/pilot.json"
```

파일럿은 H=10, 추가 전환 12건, A/B 한 쌍의 계측 점검이다. 정상군과 원인 분해군은 오래 걸리므로 별도 실행한다. 한 구간만 재현할 때는 `ATLAS_1339_HISTORY=0`과 `ATLAS_1339_PAIR=1`처럼 제한한다. 기존 디렉터리를 덮어쓰지 않는다.

```bash
unset ATLAS_1339_HISTORY ATLAS_1339_PAIR
trial ab idle before
for load in burst steady-one steady-two; do
  for phase in before after; do trial ab "$load" "$phase"; done
done
for load in idle burst; do
  for phase in adjustment observer-off busy cold; do trial ab "$load" "$phase"; done
done
python3 -B "$report" "$ATLAS_OUT" --require-grid > "$ATLAS_OUT/summary.json"
```

### 원자료와 한계

이번 변경의 인벤토리 추가 범위는 EXP-224 한 건이다. 기준 브랜치에서 빠져 있던 EXP-193~217의 감사 행 25건은 이번 실험 범위가 아니므로 변경하지 않았다.

- `config.json`: 실행 조건, 입력 해시, DB와 JVM 전후 상태 및 재검사 시간
- `input.csv`·`commits.csv`: 합성 번호별 도착 시각부터 최초 관측까지의 기록, 미완료와 오류
- `cycles.csv`·`waits.csv`: 단계별 시작과 종료, JDBC 호출, 예약 잠금 및 대기 표본
- `statements.json`·`plans.json`: 관측 SQL을 포함한 행 수, 블록과 임시 파일, 첫 페이지와 중간 및 끝 페이지의 별도 진단 계획
- `diff.csv`: 회차 종료와 전체 재검사 뒤의 누락, 초과, 중복과 순액 차이 및 원본 변경 여부
- 판정기 종료 코드: 0은 요청한 범위의 검사 통과, 1은 판정 기준 미달, 2는 근거 부족 또는 비교 조건 불일치

### 광고 마감 통합 뒤 계측 범위

[#1340](https://github.com/Neo1228/ATLAS/issues/1340)을 합치면 실제 스케줄러는 전환과 보정을 `reconcileForClose`로 함께 호출한다. 새 `cycles.csv`의 이 행은 두 대조를 합친 구간이다. 결과에는 정상과 보류 또는 오류를 구별하는 `ok`, `error`만 기록한다. 보고서의 원문과 캠페인 ID는 넣지 않는다.

보정만 직접 부르는 시험은 기존 `reconcileConversionAdjustments` 이름과 삽입 건수를 유지한다. 두 경로 모두 실제 예약 잠금 수를 점검한다. 합친 구간은 `first_scheduled_reconcile_s`에 따로 기록하고 첫 보정 단독 시간으로 사용하지 않는다. 이전 CSV와 기존 실험 수치는 그대로 보존한다.

성능 입력에는 기존 귀속 모드와 마감 `paused`를 명시한다. 이 시험은 전환이 이미 기록된 목록을 읽으므로 자동 전환 신규 쓰기는 대상이 아니다. 복구 정확성 시험에만 격리 DB의 결제 UTC 날짜를 시작일로 정하고 마감 `guarded`를 켠다. 이 설정은 운영 기본값을 바꾸지 않는다.

한 Gradle 명령으로 여러 조건을 실행할 때 같은 테스트 JVM을 공유한다. JIT와 호스트 캐시 효과가 남아 실행 순서를 바꿔 비교한다. 신규 입찰·결제 처리량이나 실제 주문량을 재현한 실험은 아니다.

원천 처리 시간은 상태 변경 트랜잭션 기준이며 결제망을 포함한 고객 응답 p95와 다르다. 광고 원장 잠금 중 환불 시험은 독립성만 검증한다.

[#1338](https://github.com/Neo1228/ATLAS/issues/1338) 통합 후 같은 조건을 다시 확인하며 [#1340](https://github.com/Neo1228/ATLAS/issues/1340)의 마감 허가를 보정 삽입 0건으로 대신하지 않는다.
