# EXP-228: 원장 점검 결과의 부분 게시와 거래 확정 지연

- 날짜: 2026-12-16
- 대상: [#1343](https://github.com/Neo1228/ATLAS/issues/1343), [실험 계획](../plans/issue-1343-ledger-audit-contention.md), [트래픽 인벤토리](traffic-scenario-inventory.md)
- 근거: [FR-003·FR-017·FR-019](../01-requirements/requirements-index.md), [ADR-0100](../02-decisions/adr/ADR-0100-settlement-ledger-guards.md), [ADR-0104](../02-decisions/adr/ADR-0104-seller-balance-checkpoint-and-bounded-statement-reads.md), [EXP-111](EXP-111-ledger-integrity-durability.md), [EXP-179](EXP-179-refund-money-invariants.md)
- 상태: 게시 실패 재현과 실제 PostgreSQL 소형 검증 완료, 지연 판정 보류
- 정답 형식: 기존 시험 리소스 관례에 맞춘 JSON. 기존 360개 행의 순서, 건수, 사유 유지
- 기준선: 계획 커밋 `49571f23`의 애플리케이션, JDK 25.0.5.1, Gradle 9.8.2, 로컬 Mac

## 문제와 판정

여러 서버가 동시에 장부를 대조할 때 주문과 환불 확정이 늦어지는지, 점검에 실패해도 일부 값만 새 결과처럼 보이는지 구분했다. 재현한 문제는 두 번째다. 소형 시험은 주문 확정과 게시 상태의 정합성만 다루며, 거래 간섭은 판정하지 않는다.

| 구분 | 관찰·판정 | 한계 |
|---|---|---|
| 사실 | 여섯 번째 게이지 등록 시 예외 1회 주입. 수정 전 다섯 번째 값 1, 마지막 성공 시각 0, 실패 1 | 실제 게이지 등록 경로와 합성 검사 결과 사용. DB 장애 발생률과 무관 |
| 수정 후 | 같은 예외 직후 다섯 번째 값 `NaN`, 세대 0, 성공 시각 0, 실패 1. 재실행 후 18개 정답과 일치 | 단일 JVM의 게시 단위 보장. 별도 수집기가 순차로 읽는 게이지 전체의 원자성은 보장 범위 밖 |
| 회귀 | 검사 누락, 중복, 음수, 이름 변경 시 이전 성공 결과와 세대 유지. 같은 초 두 번 성공 시 세대 증가. 시계 역행 시 실제 확인 시각 유지 | 이전 성공 시각이 최근이라는 이유만으로 새 회차 성공 판정 금지 |
| 가정 | 동시 전체 조회가 거래 지연과 대기를 늘릴 가능성. 같은 입력의 무점검, 동시 점검 쌍으로 반증 | 초기 기록에서는 9개 셀과 T1~T4, T6~T10, T12의 DB 검증 미실행. T11의 시계 경계만 단위 검증 |
| 분석기 | 100→110의 정확한 10% 차이를 초과로 분류한 회귀 1건 재현. 차분 후 나눗셈으로 수정, 9, 10, 11% 재검증 | 합성 표본의 계산 검증. 실제 지연 측정값과 구분 |

## 게시 방식의 선택과 복구

- 대안 1: 게이지마다 이전 값을 저장해 예외 뒤 복원. 수집 중 새 값과 이전 값의 혼합, 복원 실패 가능성 때문에 제외
- 대안 2: DB에 결과를 저장하고 한 서버가 모든 점검을 담당. 중복 읽기 비용과 인수 지연의 실측 근거 부족으로 보류
- 선택: 기존 `PayoutRiskMetrics`의 불변 결과 참조 방식. `LedgerAuditMetrics.publish`에서 18개 이름·건수 확인 및 최초 게이지 등록 후 회차 전체 교체

**세대:** `settlement_ledger_audit_generation`은 프로세스별 성공 순번이며 수집 전후 값이 다르거나 0이면 표본을 버린다. 재기동 전후의 세대를 숫자 크기로 비교하지 않는다.

**정답 기준:** [수기 정답](../../Atlas-application/src/test/resources/ledger-audit-contention/expected-vectors.json)의 20개 사례와 사례별 검사 18개를 같은 연결에서 독립 JDBC 및 서비스 결과와 대조한다. 트리거 우회는 롤백하는 시험에서만 허용한다.

- 복구: 조회·게시 실패 시 이전 완전한 결과 유지, 실패 계수기와 나이 확인, 다음 회차에서 18개 대조. 첫 성공 전에는 이상 0건으로 판정 금지

**롤백:** 직전 검증 버전의 앱과 활성값, 초기 지연, 주기를 복원한다. 옛 버전에 세대 지표가 없으면 새 수집 결과의 판정을 멈추고 원장이나 커서, 환불 상태는 바꾸지 않는다.

## 트래픽 가정과 검증 범위

아래 수치는 모두 **추정**이며 실측 결과가 아니다. 원천별 최종 분개, 금액, 재고 상태를 대조한 뒤에만 지연을 비교한다.

| 항목 | 조건 |
|---|---|
| 입력 | 22,000, 222,000, 1,000,000분개 × 1, 2, 4 JVM, 판매자 100명, 단독 매입, 복수 판매자 매입, 부분 환불, 지급 80:10:9:1 |
| 거래 | 저장된 매입·환불 결과의 내부 확정 1:1. 초기 40건/초, 안정적인 단일 노드 도착률 최솟값의 60%를 짝수로 내림 |
| 자원 | DB 4 CPU, 6 GiB, 앱당 40개 실행 스레드, 대기 40개, 주 풀 10개, 획득 제한 500ms, 문장 제한 30초 |
| 시간 | 예열 30초, 점검 전 5초, 이후 60초, 추적 30초. 점검 중, 직후 15초, 고정 15초, 전체 구간 분리 |
| 판정 | 독립 교차 6~24쌍 × 4회, 거래 종류, 구간별 1,000건 이상. 쌍을 10,000회 복원추출한 p99 악화율의 95% 구간 상한 ≤ 10%, 최장 점검 p95 ≤ 15초, 누락, 실패, 오탐 0건 |
| 기각 | 입력, 정답, 시계 보정, 실제 중첩, 표본 중 하나라도 불충분하면 채택 보류. 실거래 실패를 이상치로 제거하지 않는 원칙 |

**다중 JVM 격리:** `stageLedgerAuditNode`에서 전용 클래스와 수기 정답 JSON만 복사한 뒤 앱의 주 실행 클래스 경로와 AssertJ만 추가한다. 자식 프로세스는 부모 환경을 상속하지 않으며 결제 제공자는 비활성화한다.

- 검증 순서: 단위 회귀 → 트랜잭션 롤백·실제 문장 취소 → 소형 확정 2건 → A/A 계측 차이 → A/B 교차 → 간섭 확인 셀의 C. 단일 실행자 D는 C 미달 근거 확인 전 도입 보류
- 한계: T6의 응답 분실은 결과를 사용하지 않고 같은 키로 재호출하는 방식. T9의 ±1ms는 예약 초기값 변화로, 실제 배포 중단 시점의 ±1ms 정확도와 구분
- 미결: 동일 시각, 순차 재배포의 전 구간 비교, 한 시간 기본 주기 회복, 서버별 실제 최대 메모리와 물리 디스크 읽기, 운영 트래픽 대표성. 설정값만으로 회복, 자원 확보 판정 금지
- 연관 작업: #1336 연결 상한 변경 시 두 군 모두 재측정. #1337, #1342의 결제 요청, 재배포 시험과 별도 실행

## 로컬 검증 기록

```sh
g() { ./gradlew --offline --no-daemon --max-workers=2 -Dorg.gradle.java.installations.auto-download=false "$@"; }
g :Atlas-application:compileTestJava :Atlas-application:bootJar :Atlas-application:checkstyleTest \
  :Atlas-settlement:test --tests com.atlas.settlement.service.impl.SettlementPolicyTest \
  --tests com.atlas.settlement.service.impl.SettlementServiceImplTest
g :Atlas-application:stageLedgerAuditNode :Atlas-application:bootJar :Atlas-application:test \
  --tests com.atlas.settlement.LedgerAuditDatasetTest \
  --tests com.atlas.application.service.ledger.LedgerAuditPublicationTest \
  --tests com.atlas.ModularDataOwnershipTest --tests com.atlas.ModuleBoundaryTest \
  :Atlas-application:checkstyleMain :Atlas-application:checkstyleTest
python3 -B Atlas-application/src/test/resources/ledger-audit-contention/test_analysis.py -v
ruby -ryaml -e 'ARGV.each { |f| YAML.load_file(f) }' observability/alerts.yml observability/alerts.test.yml
: "${PROMTOOL:?promtool 3.5.0의 로컬 경로 지정}"
"$PROMTOOL" check rules observability/alerts.yml
"$PROMTOOL" test rules observability/alerts.test.yml
```

| 명령·관찰 | 종료 코드 | 결과 |
|---|---:|---|
| 첫 번째 Gradle 명령 | 0 | 정산 20건 통과, 애플리케이션 빌드 |
| 게시 수정 전 단위·경계 시험 | 0 | 관찰용 시험에서 `LEDGER-PARTIAL check5=1.0` 확인 |
| 두 번째 Gradle 명령 | 0 | 새 시험 6건과 모듈, 소유권 15건 통과, 자식 전용 클래스 12개, 수기 정답 1개, 주 코드와 시험 Checkstyle 통과 |
| 로컬 반복 태스크 `ledgerRepeat2`, `ledgerRepeat3` | 0 | 새 시험 6건씩 두 차례 추가 통과, 고유 시험 수와 분리 |
| `javac -proc:none -Xlint:all,-processing -Werror` | 0 | Flyway 적용 후 확장 뷰 생성 순서와 컨테이너 소유 라벨 보완 뒤 `LedgerAuditDatabase.java` 별도 재컴파일 |
| Python | 1 → 0 | 경계값 수정 후 6건씩 세 차례 통과 |
| 정답 형식 변경 후 Java 및 Python 검사 | 0 | JDK 25에서 변경 클래스 3개 직접 컴파일 및 이전 정답 360개와 조회 순서·건수 비교, Python 7건 통과 |
| Ruby YAML | 0 | 경보 파일 2개의 구문 확인. PromQL과 경보 발생 여부는 판정 범위 밖 |
| `docker --context colima info` · `ps` | 0 | 4 CPU, 메모리 6,198,632,448바이트. DB 단독 배정 목표 6 GiB 미달 |
| 초기 `measure-lock.sh guard issue1343` | 6 | 다른 작업의 PostgreSQL Testcontainers 감지. 기존 컨테이너 유지, 신규 스택 기동 중단 |
| `command -v promtool` | 1 | 기본 경로에 설치된 실행 파일 부재. 아래 별도 바이너리로 검증 |
| 별도 `promtool` 3.5.0, darwin/arm64 | 0 / 0 | 공식 해시를 확인한 바이너리 사용. 규칙 38개 구문 검사와 경보 단위 시험 전체 통과. Docker·Prometheus 기동 없이 실행 |

## 실제 DB와 GUI 증거

이번 검증은 실제 애플리케이션과 일회용 PostgreSQL 18.6에서 실행했다. 성능 비교와 구분하기 위해 앱 1대와 분개 1,000건만 사용했다. DB에는 2 CPU와 1.5 GiB 한도를 지정했으며, GUI 시험 JVM은 활성 프로세서 2개를 보고하도록 설정했다. 첫 소형 시험과 GUI 증거의 SHA는 `8c460b07ad0e3d48c9752833bb2a45e5a66d0adb`이다. 결제 제공자는 비활성 상태였으며, 이미 저장된 결제 결과로만 확정했다.

| 구간 | 성공 세대 | 마지막 성공 epoch 초 | 실패 계수기 | 매입 총액 검사 |
|---|---:|---:|---:|---:|
| 첫 게시 | 1 | 1797427962 | 첫 실패 전 미생성 | 0 |
| 게시 거절 후 | 1 | 1797427962 | 1 | 0 |
| 재실행 게시 | 2 | 1797427969 | 1 | 1 |

별도 JDBC 연결에서 결함이 검출되는지 확인했다. 실제 점검 SQL 18개가 끝난 뒤 시험 JVM에서 마지막 결과 하나만 누락시켰다. 게시가 실패한 구간에서 이전 18개 결과와 성공 세대가 바뀌지 않았으며, 주입을 끄고 다시 실행하자 다섯 번째 검사만 1건으로 바뀌었다. 분개는 1,000개에서 1,002개로 늘었고 매입과 환불 각각 커밋 1회 및 재고 대조에 성공했다.

Grafana는 실제 앱의 Micrometer Prometheus 레지스트리에서 읽은 표본을 표시한다. 첫 표본은 13:32:44.180, 마지막 표본은 13:32:53.382 UTC다. 성공 세대와 마지막 성공 시각, 매입 총액 검사 결과는 각 9개 표본이다. 실패 계수기는 생성 후 6개 표본만 저장했으며 그 전 구간의 0을 덧붙이지 않았다.

공식 `promtool`로 원래 epoch와 값 그대로 33개 표본을 TSDB 블록에 가져온 뒤 Prometheus 3.5.0과 Grafana 12.1.1에서 다시 표현했다. 후속 렌더는 쿼리의 1초 경계에 맞춰 13:32:45부터 13:32:53 UTC까지로 한정했다. 선이 멈춘 구간은 실패 중에도 세대와 위반 게시가 유지됐다는 뜻이다. 실제 관측 표본을 다시 그린 화면이며 실시간 운영 대시보드나 지연 개선의 근거는 아니다.

처음 캡처에는 초 단위 정렬 때문에 왼쪽에 9% 빈 구간이 생겨 제외했다. 범위를 좁힌 두 패널은 1,200 × 500 픽셀이며 실제 데이터와 범례를 확인한 뒤 `evidence-check.py --files`를 통과했다. 공개 패널에는 테스트 지표와 시각만 있으며 주소나 결제 식별자는 없다.

- 성공 세대와 실패 횟수: SHA-256 `0e82875a403b6aa3d814a6402573793710d997e3d89964456ff87b2502a4fb05`
- 매입 총액 위반 건수: SHA-256 `9c75be5b34261028ee0518be95a95e57a3444b4207d7acdd9abfa99b09794d23`

### 짧은 복구 검증

첫 복구 실행은 케이스 여섯 개의 관찰까지 마쳤지만 JUnit의 기본 120초 감독 기한에서 실패했다. 이때 측정한 2초 예약 주기의 세 복구시간은 각각 2.043초, 2.214초, 2.036초였다. 기한 목표를 바꾸지 않고 시험 전체를 감싸는 기한만 8분으로 늘렸다.

`88e2e568ca84d9a28e826c856d350fd34a721eee`에서 결제와 환불 스모크를 먼저 통과한 뒤 같은 SHA에서 복구를 다시 실행했다. JUnit과 후행 자료 분석은 통과했지만 2초 목표는 두 실행 모두 미달이다. 고정 지연은 직전 실행의 종료 후 시작하므로, 다음 실행에 필요한 조회 시간과 게시 시간 때문에 완료가 주기를 넘었다. 단축 사례의 결과를 한 시간 기본 주기의 지연으로 환산하지 않는다.

| 사례 | 두 번째 관찰 | 판정 |
|---|---:|---|
| 노드 2대의 같은 요청 재실행과 실패 해소 | 1.137초 | 중복 분개 0건, 새 정상 결과 |
| 9번과 18번 직후 자식 종료 | 7.725초, 8.358초 | 종료 뒤 잔류 연결 0건, 새 노드에서 18개 대조 |
| 예약 경계 -1ms | 2.046초 | 2초 기한 미달 |
| 예약 경계 0ms | 2.050초 | 2초 기한 미달 |
| 예약 경계 +1ms | 2.042초 | 2초 기한 미달 |
| 실제 SQL 문장 제한 | 30초 | 9번째에서 SQLSTATE `57014`, 이전 결과 유지 및 제거 후 복구 |

기한을 맞추려고 점검을 줄이거나 앞당긴 결과는 측정하지 않았다. 기본 1시간 조건과 회복 요구를 별도로 확인한 뒤 재시도나 단일 실행자 채택 여부를 판단한다.

### 제한 검증 명령

아래 명령은 기존 `g` 함수와 같은 셸에서 실행한다. 해당 ref가 깨끗한지, 호스트 잠금을 보유하고 있는지 먼저 확인한다. `RUN_OUTPUT`은 저장소 로컬 산출물 루트 아래의 새 절대 경로다.

```sh
: "${RUN_OUTPUT:?새 시험 결과 디렉터리 지정}"
g :Atlas-application:stageLedgerAuditNode :Atlas-application:compileTestJava \
  :Atlas-application:bootJar :Atlas-application:checkstyleTest
g :Atlas-application:test \
  --tests com.atlas.settlement.SettlementLedgerAuditIntegrationTest \
  --tests com.atlas.settlement.SettlementLedgerGuardIntegrationTest \
  --tests com.atlas.settlement.SettlementConcurrentLedgerInvariantIntegrationTest \
  --tests com.atlas.application.service.ledger.LedgerAuditMetricsIntegrationTest \
  --tests com.atlas.application.service.ledger.LedgerAuditFailureIntegrationTest
ATLAS_AUDIT_1343_OUT="$RUN_OUTPUT/smoke" ATLAS_AUDIT_1343_MODE=smoke \
  g :Atlas-application:test --tests com.atlas.settlement.LedgerAuditContentionIntegrationTest
ATLAS_AUDIT_1343_OUT="$RUN_OUTPUT/recovery" ATLAS_AUDIT_1343_MODE=recovery \
  g :Atlas-application:test --tests com.atlas.settlement.LedgerAuditContentionIntegrationTest \
  --tests com.atlas.application.service.ledger.LedgerAuditFailureIntegrationTest
python3 -B Atlas-application/src/test/resources/ledger-audit-contention/analysis.py --root "$RUN_OUTPUT" --seed 13430001
ATLAS_AUDIT_1343_OUT="$RUN_OUTPUT/evidence" ATLAS_AUDIT_1343_MODE=evidence ATLAS_AUDIT_1343_EVIDENCE=1 \
  g :Atlas-application:test --tests com.atlas.settlement.LedgerAuditPublicationEvidenceIntegrationTest
python3 -B Atlas-application/src/test/resources/ledger-audit-contention/publication_evidence.py "$RUN_OUTPUT/evidence"
"$PROMTOOL" tsdb create-blocks-from openmetrics "$RUN_OUTPUT/evidence/validated.openmetrics" "$RUN_OUTPUT/blocks"
docker compose --profile observability config --quiet
```

| 구분 | 종료 코드 | 결과 |
|---|---:|---|
| 측정 잠금 및 guard | 0 | 다른 실험 컨테이너 0개 |
| Java 빌드와 스테이징 | 0 | 정답 JSON 포함, 이전 CSV와 시험용 앱 설정 제외 |
| 실제 PostgreSQL 회귀 | 0 | 17건 통과, 30초 제한 사례는 기본 모드에서만 제외 |
| 실제 주문 확정 | 1 → 0 | 첫 기동에서 JavaMail 빈 부재. 메일 송신 작업을 끈 채 루프백 설정으로 해결 |
| 복구 및 30초 취소 | 1 → 0 | 감독 기한만 수정한 뒤 PostgreSQL 실패 시험 6건과 다중 JVM 시험 1건 재실행 |
| 소형 자료 분석 | 0 | 스모크와 복구 완료 자료 대조, 2초 목표는 미달 |
| 게시 상태 수집 | 0 | 실제 18개 원본 조회 후 결과 누락을 주입한 1건 통과 |
| OpenMetrics 검사 및 재적재 | 0 | 실제 수집 시점 9개, 시계열 4개에 표본 33개. 원래 시각과 값 대조 |
| Compose 설정 검사 | 0 | observability 프로필 설정 확인 |
| 원본 값 변조 대조 | 1(기대) | 합성 음성 대조에서 첫 세대 값을 1에서 2로 바꾸자 변환기 거절 |
| 공식 Grafana 렌더 | 0 | 실제 표본이 있는 두 패널의 빈 구간 및 해시 검사 통과 |

### 일회용 Compose 스모크

동일 브랜치의 `bootJar`와 핀으로 지정한 Temurin 25 JRE로 앱 이미지를 로컬에 빌드했다. JAR에 포함된 점검 클래스와 V67 마이그레이션을 작업트리의 빌드 출력 및 원본과 비교했다.

격리 프로젝트에서 PostgreSQL, Mailpit, 앱만 시작했다. DB 포트는 호스트에 공개하지 않았고 앱 관리 포트는 루프백에만 연결했다. 결제 제공자와 메일 전송 worker는 끈 채, 실제 스케줄러의 첫 점검에서 성공 세대 1과 정상 결과 18개를 확인했다. 애플리케이션 상태는 `UP`이며 Flyway의 마지막 성공 버전은 67이었다. 실험에 사용한 컨테이너와 볼륨, 네트워크와 임시 이미지에만 정리를 적용했다.

- JAR SHA-256: `76e0693ff132faf73fa7984ffd1fbcd23ae637a6abe3994ac178fc39f1ac1dbc`
- V67 SQL SHA-256: `7f728eb9e49e970d3e3b60f96c0f9c11ab4bf1387362f8de83683dd661ad3434`

`IMAGE_CONTEXT`에는 저장소의 Dockerfile과 `bootJar` 출력만 둔다. `AUDIT_COMPOSE_OVERRIDE`에는 로컬 이미지 태그, 새 프로젝트의 자원 제한과 루프백 관리 포트, 예약 점검 초기 지연 1초, 외부 호출 비활성 설정을 지정한다.

```sh
docker build --pull=false --network=none --label atlasexp=issue1343 -t "$AUDIT_IMAGE" "$IMAGE_CONTEXT"
docker run --rm --network none --entrypoint /bin/sh "$AUDIT_IMAGE" -c 'test -s /app/atlas.jar && java -version'
docker compose --env-file /dev/null -p "$AUDIT_PROJECT" -f compose.yaml -f "$AUDIT_COMPOSE_OVERRIDE" \
  --profile observability up -d --no-build --pull never postgres mailpit application
curl -fsS "$AUDIT_MANAGEMENT_URL/actuator/health"
curl -fsS "$AUDIT_MANAGEMENT_URL/actuator/prometheus?includedNames=settlement_ledger_audit_generation,settlement_ledger_audit_violations"
docker compose --env-file /dev/null -p "$AUDIT_PROJECT" -f compose.yaml -f "$AUDIT_COMPOSE_OVERRIDE" \
  --profile observability exec -T postgres psql -U atlas -d atlas -Atqc \
  'SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1'
```

| 명령 | 종료 코드 | 결과 |
|---|---:|---|
| 이미지 빌드와 산출물 검사 | 0 | 핀으로 지정한 JRE 및 JAR 대조 |
| Compose와 앱 헬스 검사 | 0 | 격리 서비스 3개 기동, 앱 `UP` |
| 예정 점검과 Flyway 대조 | 0 | 세대 1과 검사 18개 정상, V67 |
| 소유 리소스 정리와 잠금 해제 | 0 | 이 시험의 컨테이너와 볼륨만 회수 |

## 재개 조건

- [실행 순서](../plans/issue-1343-ledger-audit-contention.md#실행-순서와-증거)의 명령을 사용하기 전에 Docker 연결, 호스트 잠금과 `guard issue1343` 종료 코드 0 확인. 다른 작업의 컨테이너 종료·볼륨 일괄 삭제 금지
- 초기 차단 항목: Flyway, 실제 주문 확정, 롤백 주입, 프로세스 중단, 재기동, 부하 실험, Docker 이미지와 Compose
- 최종 미실행: 사전 등록한 9셀 부하 비교, 한 시간 기본 주기, 전체 관측성 스택의 동시 기동. 시차 분산과 단일 실행자 채택 보류
- 적용 확인: 정답 JSON의 해시가 바뀌므로 이전 실험 manifest 재사용 금지. `stageLedgerAuditNode`의 새 리소스만 포함 확인
- 소형: 동일 커밋의 깨끗한 워크트리에서 새 출력 디렉터리의 `smoke` → `recovery` 순서. 30초 실제 취소 시험에도 `ATLAS_AUDIT_1343_MODE=recovery` 지정

**장시간 시험:** 전용 자원을 확인한 뒤 `ATLAS_AUDIT_1343_DEDICATED=1`을 지정하며, 실제 기본 주기도 시험할 때는 `ATLAS_AUDIT_1343_LONG=1`을 더한다. `analysis.py`가 만든 간섭 목록이 있을 때만 `alternatives`를 실행한다.

- 결과: `manifest.json`, `inputs.sha256`, `audit.jsonl`, `transactions.jsonl`, `vectors.csv`, `db-before-after.json`, `queries.csv`, `timeline.svg`, `decision.md` 대조. 다음 실행 전 Gradle의 JUnit XML 별도 보관
