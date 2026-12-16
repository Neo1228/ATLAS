# EXP-227: 두 프로세스 승인 복귀와 만료 인수 비교

- 상태: 후보 B 기능과 장애 검증, A/B 지연·처리량 실측 0건
- 트래픽 인벤토리: [S0/P0](traffic-scenario-inventory.md) 기능·장애 검증, 요청률, VU, 실행 시간 미기록, 용량 주장 미해당
- 추적: [#1342와 계획 T0–T11](../plans/issue-1342-payment-auth-reentry.md), [ADR-0120](../02-decisions/adr/ADR-0120-provider-phase-claims-across-instances.md)
- 이전 근거: [EXP-132](EXP-132-two-jvm-payment-capture-remeasurement.md) 대표 회차의 매입 호출 100건·승인 대상 100개당 승인 요청 199건. 현재 기준선과 조건이 달라 참고만 적용

## 질문과 조건

동시에 돌아온 두 요청을 처리할 때 승인 호출은 줄고 결제 완료는 늦어지지 않는가? 실행자가 사라진 조건에서는 승인·매입 효과를 따로 세고 원장과 재고를 대조한다.

| 항목 | 사전 등록 |
|---|---|
| A | `0902d3f0dfc515927e4bbdf72394757dbe0a41de` + 시험 전용 import 보정 |
| B | `b2e32af7d0f5067f3fb8fa2164b38a3ddbec162e`의 후보 구현 + 재개 작업 DB 시계 보정 `4d312fa9` |
| 격리 | JDK 25, 전용 PostgreSQL 18.6 DB, 조건별 동일 SHA의 두 PID |
| 자원 | JVM당 논리 프로세서 설정 2, 최대 힙 768 MiB, DB 풀 10 |
| 입력 | 초기값 1342, SKU 재고 120, 주문당 17,200원, 쿠폰 미사용 |
| 환율 대조 | 1,332.4원/USD, 저장액 1,291센트, 원장 17,200원 |
| 대역 | 결제·환율 로컬 MockWebServer, 승인 50ms와 매입 80ms 지연 |
| 정상 | 조건마다 웜업 10건 후 동시 복귀 100쌍, AB/BA/BA/AB 순서 |
| 제어군 | 단독 복귀 1건, 같은 JVM 또는 다른 JVM에 2, 8, 20개 반환 |
| 장애 | 세 경계의 자식 종료, 응답 단절, 지연된 조회를 각각 10회 |
| 실시간 확인 | 실제 41초 호출 점유와 60초 작업 lease를 적용한 장애 1회 |
| 관측치 | 첫/두 응답·최종 정착 p50/p95/p99, 키별 호출 및 효과 |
| 교차 확인 | 원장, 재고, 주문, checkout, 작업의 일치 여부와 스레드 수, GC, 풀 대기 |
| 입장 제어 | 양쪽 시험 JVM의 dry-run 설정 동일, 20건 모두 업무 컨트롤러 진입 |

기준선 운영 코드는 `5d9d63ac`과 같다. A에는 시험 import 보정 `65d69e6e9950cd693a54ff4acf6cc3ea15eedb8d`와 시험 장치 보정 `42367be6`만 적용하고, 운영 시계 보정은 B에만 둔다.

A/B 양쪽에서 모든 100개 입력을 기록한다. 같은 순번에 있는 두 컨트롤러가 최초 승인 응답보다 먼저 진입한 경우만 유효한 중첩으로 고른다. 같은 조건에서 최대 100쌍 보충이 가능하다. 입력 누락이나 상태 불일치가 나면 해당 실행을 불충분으로 판정한다. 독립 PID 미확인과 예상 밖 대역 호출도 실행 실패 조건이다.

- **정상 기준:** 결제 하나당 승인 요청과 매입 요청, 승인·매입 효과와 분개 각 1개, 상태 불일치 0건
- **장애 기준(추정):** 장애 해소 뒤 120초 이내 복구, 재가동 뒤 효과 중복 0건
- **채택 보류:** 두 응답 또는 최종 정착 p95/p99가 A의 110% 초과, 또는 A에서 중복 미재현

안전 가드는 성능과 따로 평가한다. 회차당 유효 중첩 100개와 장애 조건 51개는 수집 전에 잡은 목표 표본이다.

## 검증 장치와 실행 계획

`ApprovalReentryProcessIntegrationTest`가 전용 DB와 대역, 검증된 자식 핸들을 소유한다. 시험 전용 source와 로컬 URI 외 입력을 차단한다. 자동 스케줄을 두 노드 모두 끈다. 장애 조건의 복구 노드만 worker bean을 만들어 명시적으로 `poll`한다. 운영 설정, 실제 계정, 토큰, 서명, 헤더, 콜백 URL 원문은 결과에 남기지 않는다.

다음은 **후속 실행 방법**이다. 기존·메인 작업트리는 건드리지 말고 각 참조를 가리키는 임시 격리 작업트리에서 각각 실행한다. T6 장시간 실행은 Docker와 JDK 25를 준비하고 적절한 격리 환경을 확보한 뒤에만 실행한다. 실제 사업자 연결을 대체 값으로 허용하지 않는다.

```sh
# 실행할 조건과 반복별로 값 지정: A/1, B/1, B/2, A/2, B/3, A/3, A/4, B/4
# A checkout 예: variant=A; run=1; mode=normal. B 장애 예: variant=B; run=fault; mode=fault.
# 중첩 부족 보충 예: variant=A; run=1-extra; mode=supplement (같은 쌍의 B도 같은 모드).
unset ATLAS_TEST_SHARD REAL_SANDBOX_OPT_IN PAYPAL_BASE_URL PAYPAL_CLIENT_ID PAYPAL_CLIENT_SECRET PAYPAL_WEBHOOK_ID
: "${ATLAS_LOCAL:?Set the ignored output directory inside this worktree}"
out="$ATLAS_LOCAL/out/issue-1342/$variant/$run"
mkdir -p "$out"
ATLAS_TEST_FORKS=1 ATLAS_AUTH_1342_OUT="$out" ATLAS_AUTH_1342_VARIANT="$variant" ATLAS_AUTH_1342_MODE="$mode" \
  ./gradlew :Atlas-application:test --rerun-tasks --tests \
  'com.atlas.payment.ApprovalReentryProcessIntegrationTest'
cp Atlas-application/build/test-results/test/TEST-com.atlas.payment.ApprovalReentryProcessIntegrationTest.xml "$out/"
# 두 checkout에서 생성한 A와 B의 결과 디렉터리를 명시한다.
python3 docs/03-experiments/evidence/exp-227/compare.py "$baseline_output" "$candidate_output"
```

결과는 저장소에서 제외한 `$ATLAS_LOCAL/out`에 둔다. 비교기가 읽는 `manifest.json`, `requests.ndjson`, `effects.csv`, `states.csv`, `recovery.csv`, `resources.csv`와 Gradle 테스트 XML을 조건마다 보관한다. 결과 파일이 없거나 표본 수, 중첩과 복구 조건이 부족하면 성공으로 간주하지 않는다.

## 로컬 검증 기록

- **환경:** 2026-12-16 로컬 Mac, JDK 25.0.5.1, Gradle 9.8.2, offline 구성, 최대 worker 2·테스트 fork 1
- **첫 실행:** exit 1, `:Atlas-application:compileTestJava`의 `ApprovalNodeProcess`에서 `Map` import 누락
- **보정:** `65d69e6e`에 시험 소스의 import만 추가, 운영 코드와 스키마 변경 0건
- **재실행:** exit 0, 37초, `bootJar` 및 양쪽 모듈의 컴파일, Checkstyle과 선택 시험 성공
- **JUnit XML:** 결제 모듈 8 suite 54건, 애플리케이션 7 suite 40건, 실패, 오류, 건너뜀 각각 0건
- **격리 검사:** `measure-lock.sh guard issue-1342-verify` exit 6, 다른 소유자의 Testcontainers 감지, Database·프로세스 계약 시험 제외
- **명령 기록:** [로컬 검증 명령](../plans/issue-1342-payment-auth-reentry.md#로컬-검증-명령과-결과)

37초는 Gradle 명령의 실행 시간이다. 결제 요청의 지연이나 처리량 측정값은 아니다. 결제 모듈 시험은 첫 실행에서 끝났으며 재실행 시 Gradle 증분 결과를 XML로 확인했다.

### 후보 B PostgreSQL과 두 JVM 검증

| 실행 | 결과 | 범위 |
|---|---|---|
| PostgreSQL 회귀 첫 실행 | exit 1, 46초, 52건 중 2건 실패 | 승인 재개 선택과 실제 점유에 서로 다른 시계 사용 |
| PostgreSQL 회귀 재실행 | exit 0, 43초, 53건 통과 | PostgreSQL 18.6, Flyway 마이그레이션 65개 적용·V67, 결제 CheckstyleMain과 애플리케이션 CheckstyleTest 포함 |
| 후보 B 두 JVM | exit 0, 37초, 22건 정착 | 웜업 3건, 양쪽 JVM 중첩 12건, 단독 1건, 같은 JVM 또는 다른 JVM의 제어군 6건 |
| 후보 B 장애 | exit 0, 1분 33초, 5건 정착 | 독립 자식 중단 3건, 응답 단절 1건, 조회 불일치 1건, bootJar·CheckstyleTest 포함 |
| 관측과 캡처 | 두 명령 exit 0, 오프라인 PNG 검사 exit 0 | Prometheus 3.5.0의 실제 로컬 지표 수집 |

첫 회차에서 `AUTHORIZATION_PENDING`이 남았다. 애플리케이션 시각이 DB보다 앞선 경우, 재개한 작업의 가용 시각이 DB 기준으로 아직 미래였다. 구매자 기한 비교는 유지하고, 재개한 작업의 가용 시각과 재시도 창만 PostgreSQL의 `CURRENT_TIMESTAMP`로 맞췄다. 앱 시각을 DB보다 30초 앞당긴 회귀를 포함해 다시 확인했다.

첫 세 차례 기동은 시험용 메일 설정 부족으로 실패했다. 메일 연결 검사를 끈 뒤에도 기본 입장 제한 때문에 같은 JVM의 20건 중 12건이 503을 받은 회차는 채택하지 않았다. 다음 회차에서는 운영 기본값을 바꾸지 않고 양쪽 시험 JVM만 dry-run으로 시작했다. 정착 표본 22건의 선언된 콜백 91건이 모두 컨트롤러에 들어갔다. 각 시도에서 대역의 조회, 승인 요청, 승인 효과, 매입 요청, 매입 효과와 원장 분개는 각 1건, 승인 취소와 대역 위반은 0건이었다. 결제 `CAPTURED`, checkout과 주문 `PAID`, 재고 `CLAIMED`, 작업 `COMPLETED`도 22건에서 일치했다. 완료 후 별도로 재전송한 1건의 응답은 HTTP 200이었다.

장애 시험 5건은 합성 작업 행의 시각만 이동해 인수 조건을 만들었다. 세 경계에서 부모가 직접 만든 자식을 종료하고 새 JVM에서 재전달했다. 승인 결과가 한 차례 조회에 나타나지 않은 경우는 승인 요청 2회와 효과 1건을 기록했다. 이외에는 승인 요청도 건당 1회였다. 5건 모두 매입 효과·원장 분개 각 1건, 재전달 결과의 상태 불일치와 대역 위반 0건이었다.

- **시험 격리:** 같은 빌드의 서로 다른 PID, 루프백 임의 포트, 전용 PostgreSQL과 결제·환율 대역
- **실행 범위:** B 조건의 업무 결과 확인, 운영 입장 제한의 부하 특성이나 A/B 지연 차이 미측정
- **화면:** 탐색·기능 근거, `sum by (node) (atlas_payment_approval_claim_total{job="approval-contract",result="ACQUIRED"})`
- **구간:** 2026-12-16 12:26:51.626–12:27:00.826 UTC, 첫 표본 12:26:51.726, 마지막 표본 12:27:00.726, 실제 수집 시각 19개
- **보는 법:** 승인 실행권 누적 `left` 14건, `right` 8건, 합계 22건; 결제 효과는 대역 장부와 DB에서 대조
- **PNG SHA-256:** `5ef0668c7616ccc5b68b3692a663389df10092bf395b37a09168af098619bdfb`
- **수집 응답 SHA-256:** `80a6cbe18a4d393ad066c7ea3ece4de11f351bee058e5681f93f7e2a2541a1e3`
- **두 JVM 시험 빌드 SHA-256:** `212d6d0a549cff01565c84f0d0173a55d2557fd9fd93171fb753af460f21aa4f`, 기능·장애 같은 빌드

기능·장애 회차의 manifest는 로컬 커밋 전 실행한 작업본의 파일 해시를 각각 남겼다. `42367be6`과 `4d312fa9`의 해당 소스 10개를 대조한 결과, 자식 실행 관리 클래스의 진단 설명 주석 외 추가 변경은 없었다.

루프백에만 열린 두 JVM을 관찰하려고 Docker 네트워크에 포트를 추가로 공개하지 않았다. 실제 수집을 맡은 네이티브 Prometheus 화면에서 축·범례와 표본을 확인했다. 스택이 다른 기준선과 비교하거나, 빌드 시간과 그래프 구간을 결제 지연으로 해석하지 않는다.

## 결과와 한계

A/B 전후 비교, 실제 41초·60초 경과 시험, 전체 51건 장애 반복 및 통계 비교기의 실측 자료 검증은 **실행하지 않음**. p95/p99와 A/B 호출 차이는 미확인이다.

- **로컬 한계:** 동일 호스트와 PostgreSQL 조건, 운영 트래픽, 멀티 AZ, 실제 자금 효과의 대표성 미확인
- **표본 한계:** 100건 p99의 최댓값 인접 특성, 회차별·합산 분포 병기
- **장애 범위:** 시작 커밋 뒤 첫 GET 응답 전, 승인 효과 뒤 응답 전, 매입 커밋 뒤 주문 적용 전
- **실제 기한:** 자식은 직접 만든 핸들만 종료, 합성 작업에 DB lease 60초 등록 후 자연 경과
- **미확인:** 24시간 예산 전체, 혼합 버전, 쿠폰 사용 표본, 장기 미확정 상태의 실사업자 동작

성능 채택을 보류하더라도 최신 조회 증거 없는 미승인 종결과 낡은 응답의 상태 변경은 별개로 검토한다. 원격 재고 점유 이후 매입 규칙과 저장 FX 스냅샷은 유지한다.

## #1346 기준선 통합

이 문서의 기존 수치는 V67에서 얻은 결과다. #1349 통합 후보는 #1346에서 적용한 DB 시계와 짧은 점유 및 결과 반영 트랜잭션을 유지한다. 사업자 호출은 행 락과 owner 락을 해제한 다음 시작하며, 환불 V68과 V69 및 환불 호출 경계는 손대지 않는다.

기존 테스트가 호출하던 2인자 재개 계약을 1인자로 맞췄다. 새 기한 경계는 DB 시각 기준 30초가 남은 시도의 재개와 사업자 호출을 막고, 만료 시에는 즉시 작업을 선택하도록 검증한다. 이전 B의 실행이나 화면을 통합 후보의 검증 결과로 대체하지 않는다.

PR #1351의 FX 변경과 합칠 때 신규 승인은 환율을 먼저 고정하고 그다음 호출 점유를 저장한다. 같은 결제의 복귀와 복구는 저장 금액을 사용한다. 두 변경을 합친 검증은 별도 기록 대상이다.

## CI 재현과 대역의 종결 근거

[실패 실행](https://github.com/Neo1228/ATLAS/actions/runs/49820600725)의 실패 10건은 매입 재시도 1건과 로컬 및 원격 Saga 9건이었다. 매입 재시도 대역은 이미 승인 ID를 저장한 주문을 다시 조회할 때 기본 응답에서 그 ID를 내보내지 않았다. 같은 사례를 PostgreSQL에서 단독 실행하자 동일한 테스트에서 exit 1과 UNKNOWN을 확인했다.

매입 재시도는 하위 승인 정보가 없는 응답과 실제 승인 ID가 있는 응답으로 나눠 확인한다. 전자에서는 매입 0회, 후자에서는 매입 1회를 요구하며 승인 요청은 모두 합해 1회다.

[EXP-186](EXP-186-saga-crash-point-enumeration.md)의 당시 열거는 앱의 기한을 되감은 뒤 worker만으로 수렴하는지 확인했다. 중단된 점유를 인수한 뒤에는 같은 주문의 구매자 대기 응답만으로 이전 승인 요청의 효과 부재를 증명하지 못한다. 이 경우에는 [ADR-0047](../02-decisions/adr/ADR-0047-abandoned-approval-deadline.md)의 검토 경로를 따른다.

종결 수렴 시험에서는 별개의 사업자가 확정 증거를 돌려주는 조건을 추가했다. 대역에 구매자 승인 기록과 승인·매입 효과가 모두 없는 주문만 만료 확정으로 전환한다. 이미 효과가 기록됐다면 실제 대역의 리소스를 응답에 싣는다. 기존 열거 대상과 불변식, 15라운드 상한은 유지한다. 앱의 구매자 기한만으로 실제 사업자의 만료를 보장한다는 뜻은 아니다.

종결 근거가 끝까지 없는 경로는 별도 PostgreSQL 시험으로 구분했다. 이전 점유 인수 뒤 구매자 대기 응답만 8회 받아도 승인이나 매입을 다시 보내거나 재고를 해제하지 않고 NEEDS_REVIEW로 넘기는 것이 판정 기준이다. 해당 통합본의 실행 결과는 별도로 확인한다.
