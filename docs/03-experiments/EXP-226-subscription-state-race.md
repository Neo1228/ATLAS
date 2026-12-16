# EXP-226 구독 해지와 청구 결과의 경합 검증

- 상태: △ Proposed, 격리 계약 검증 완료, 성능 판정 보류
- 날짜: 2026-12-16
- 관련: [#1341](https://github.com/Neo1228/ATLAS/issues/1341), [ADR-0205](../02-decisions/adr/ADR-0205-subscription-state-race.md), [입력과 순차 기준 모델](../plans/issue-1341-subscription-state-race.md)
- 트래픽 분류: [시나리오 인벤토리](traffic-scenario-inventory.md) `S0/none`, 서비스 경계 시험, 용량 주장 미해당

## 문제 정의와 개선 전

두 회차에서 각각 두 번, 한 번 실패하면 어느 청구서도 끝나지 않았는데 구독은 연체로 바뀐다. 또 해지 직후 이전 회차의 세 번째 실패가 도착하면 구독이 연체로 바뀐다. 실패 코드가 같아도 이미 등록한 시도의 재전송과 실제 다음 시도의 실패는 다르다.

- 원본: `5d9d63ac27686c341274003c651ff2b2214ff9a0`
- 순차 반례만 추가한 지점: `f1bc2de5`, [SubscriptionLegacyIntegrationTest](../../Atlas-application/src/test/java/com/atlas/order/subscription/SubscriptionLegacyIntegrationTest.java)
- 가정: 처리 순서를 고정해도 구독 누계만 쓰면 해지 의사와 회차별 실패 횟수 유실
- 반증: 해지 후 세 번째 실패가 해지를 보존하고 두 회차의 2회, 1회 실패가 연체로 이어지지 않으면 누계 반례 기각

## 변경과 판정 기준

| 입력 | 보존할 결과 | 검증 위치 |
|---|---|---|
| T0 기한 전후 1µs와 동시 발행 | 당일 정각부터 78,000원 한 건, 회차 한 번 전진 | `SubscriptionRaceIntegrationTest` |
| T1, T2 해지와 여러 회차 | 해지 유지, A 두 번과 B 한 번은 표시 2, A 세 번째 실패 뒤 B 성공도 연체 유지 | `SubscriptionDunningTest`, `SubscriptionRaceIntegrationTest` |
| T3~T5 양방향 선행 순서 | 정지 선행 시 정지 보존, 반대는 409, 발행과 건너뛰기 중 한쪽만 전진, 종결 한 건만 채택 | `SubscriptionRaceHarness`의 연결별 PID, 차단 관계, 대기 질의 확인 |
| T6 응답 유실과 역순 재전달 | 종결 뒤에도 첫 결과 재생, 다른 동작이나 코드는 409 | 서비스 시험, `IdempotencyConformanceIntegrationTest`의 운영자 경로 두 개 |
| T7 잠금 초과와 부분 실패 | 55P03과 503, Retry-After, 키와 상태 롤백 후 같은 키로 한 번 반영 | 서비스 시험과 `SubscriptionInvoiceHttpContractIntegrationTest` |
| T8 재기동 | 첫 컨텍스트 종료 후 같은 DB에서 재생, 다음 키만 횟수 증가 | `SubscriptionRestartIntegrationTest` 전체 클래스 |
| T9 권한과 입력 | 운영자 미인증 401, 다른 구매자 403, 경로 소유자와 구독 불일치 404, 입력 오류 400 | 실제 보안 필터와 MockMvc |
| T10 정체와 규모 | 선두 잠금 중 다른 구독 정지 성공, 뒤 회차 오류 시 앞 회차 발행도 롤백 | 서비스 시험, [측정 코드](../../Atlas-application/src/test/java/com/atlas/order/subscription/SubscriptionRaceMeasurement.java) |

신규 계약은 승인 전까지 기본 비활성이다. 검증 경로는 청구서 변경을 반영한 뒤 회차별 실패 횟수의 최댓값을 한 번 조회하고, 같은 트랜잭션에서 결과 기록과 구독 상태를 확정한다. 새 테이블은 `V75` 한 개뿐이며 기존 `V36`과 스케줄러는 바꾸지 않았다. 소유권은 기존 `app order subscription_*`에 포함된다.

## 환경과 격리 시험 재현

- 조건: JDK 25와 Testcontainers PostgreSQL 18.6 / 클래스별 독립 DB와 Gradle fork 1개
- 서비스 경합: 구매자와 운영자의 실제 서비스 호출, 독립 트랜잭션 2개와 관찰용 연결 별도
- 시간 설정: 업무용 Clock은 UTC 고정, 경과 시간은 `System.nanoTime()`
- 대기 제한: 풀 10개, 획득 500ms, 잠금 5초, 문장 30초
  - T7은 잠금만 200ms로 단축, HTTP는 격리 컨텍스트에서 적용
- 대조군 A: 동일 빌드에서 제안 기능을 끈 기존 처리 경로
- 제안안 B: 동일 빌드에서 제안 기능을 켠 경로
- 고정값: 시드 1341, 구독 발행 스케줄러 중지, 외부 결제 비활성

아래 명령으로 새 PostgreSQL에서 계약을 검증했다. 재실행은 호스트 시험 잠금을 획득한 뒤 실제 Docker에서 `measure-lock.sh guard <tag>`가 0을 반환할 때만 가능하다. 기존 스택이나 DB를 빌려 돌리지 않는다.

```sh
unset ATLAS_TEST_SHARD
export ATLAS_TEST_FORKS=1
ATLAS_RACE_1341_BASELINE=true ./gradlew --max-workers=2 \
  :Atlas-order:test --tests 'com.atlas.order.persistence.entity.SubscriptionDunningTest' \
  :Atlas-application:test --rerun --tests 'com.atlas.order.subscription.*' \
  --tests 'com.atlas.application.IdempotencyConformanceIntegrationTest' \
  --tests 'com.atlas.payment.PaymentRecoveryIntegrationTest.subscriptionInvoiceOperatorRouteRequiresDedicatedAuthentication' \
  --tests 'com.atlas.ModularDataOwnershipTest' --tests 'com.atlas.ModuleBoundaryTest' \
  --tests 'com.atlas.schema.BaselineSchemaIntegrationTest' --tests 'com.atlas.schema.EnumCheckConstraintContractTest' \
  :Atlas-application:bootJar
```

부하 비교는 위 시험과 별도다. 같은 잠금 안에서도 host와 Colima의 부하 기준을 확인한 뒤에만 실행한다.

```sh
python3 -B load-tests/subscription-state-race.py --profile smoke
python3 -B load-tests/subscription-state-race.py --profile full
```

## 부하와 관찰

- 입력 가정: 단일 구독 이력 1 / 100 / 1,000건, 동시 도래 100개에 배치 1 / 50 / 100건
- 경합 조건: 작업자 2개와 8개, 구독 1개 집중과 100개 분산, 일시정지와 재개 요청
- 짧은 확인: A/B 한 쌍, 순서별 준비 1회와 측정 2회, 조건별 준비 1초와 측정 2초
- 본 측정: A/B와 B/A 교대 5쌍, 순서별 준비 20회와 측정 100회, 조건별 준비 10초와 측정 60초
- 원자료: [실행기](../../load-tests/subscription-state-race.py)가 `ATLAS_LOCAL`의 실행별 출력 디렉터리에 보존
  - `runs.jsonl`: 명령과 종료 코드
  - `manifest.json`: SHA와 변경 파일 해시, JDK와 PostgreSQL 버전, 제한 시간과 반복 수
  - `samples.csv`: 커밋 또는 거절까지의 경과 시간과 부모 조회 시간
  - `events.jsonl`: 선행 순서별 판정, 대기 구간, 처리한 회차와 키 보존 비용
  - `plans.txt`: 같은 입력의 요약 질의 실행 계획과 버퍼 사용량
  - `summary.json`: 조건별 p50, p95, p99와 표본 수, 쌍별 차이의 중앙값과 최악값

### 기각 조건

- 상태 불변식 위반 한 건이라도 발생 시 중단
- 오류, 교착, 잠금 초과는 409 거절과 별도 집계
- 추정 예산: 단일 요청 p95 증가 10ms 이하, 8개 작업자의 부모 조회 p95 100ms 이하, 커밋 비율 하락 1%p 이하
- 판정 보류: 반복별 방향 불일치, 예산 초과, 외부 부하 또는 표본 누락

## 개선 후 검증 기록

| 검증 | 종료 코드 | 결과 |
|---|---:|---|
| JDK 25 구문 분석, 저장소 FQCN 규칙 대조 | 0 | 변경 Java 파일 26개, 구문 오류와 패턴 위반 0건 |
| `python3 -B load-tests/subscription-state-race.py --dry-run`과 `--profile full --dry-run` | 0 | AB와 AB/BA/AB/BA/AB 순서 확인, 실제 부하 미포함 |
| `markdownlint-cli2`, 상대 링크 검사와 한국어 문체 검사 | 0 | 변경 문서 5개 Markdown 위반 0건, 신규 ADR와 EXP 문체 및 구조 경고 0건 |
| Ruby YAML 파싱과 측정 집계 함수 점검 | 0 | 애플리케이션과 Compose의 설정 연결, 결측값과 예산 경계 확인 |
| 대상 빌드, 단위 시험과 아키텍처 검사 | 0 | 컴파일과 bootJar, Checkstyle 4개 대상, 단위와 구조 시험 17건 |
| 설정 및 스케줄러 단위 시험 | 0 | 설정 4건, 스케줄러 1건, 아키텍처와 소유권 재검증 15건 |
| Flyway 정적 검사 | 0 | lint 자체 시험 40건, V75 구문 분리와 번호 대조, 신규 테이블 한 개, 지적 0건 |
| Compose 설정 해석 | 0 | `observability` 프로필에서 선택값 false와 true 도달, 결제 provider 비활성 |
| 첫 PostgreSQL 기동 사전 검사 | 6 | 당시 다른 Testcontainers PostgreSQL이 실행 중이라 중단, 재검증은 아래 기록 참조 |
| 트래픽 인벤토리 재생성과 전역 대조 | 0 / 1 | 신규 S0/none 행 반영, 전역 실패는 기준선과 동일한 EXP-193~217 누락 25건 |

### 실제 실행 명령

코드 검증 지점은 `f3ddbb2e0c990555f39c01cf059eb32aaa95cb9d`다. 동일한 Mac에서 JDK 25.0.5, Gradle 9.8.2, 작업자 최대 2개와 fork 1개로 실행했다.

- 실행 시간: 첫 Gradle 53초, 설정 재검증 21초
- 첫 실행의 단위·구조 시험: 구독 2건, 아키텍처 11건, 소유권 4건
- 원본 명령과 종료 코드: 로컬 실행 증적에 보존

```sh
./gradlew --max-workers=2 --console=plain --no-daemon \
  :Atlas-order:test --tests 'com.atlas.order.persistence.entity.SubscriptionDunningTest' \
  :Atlas-application:test --rerun --tests 'com.atlas.ModularDataOwnershipTest' --tests 'com.atlas.ModuleBoundaryTest' \
  :Atlas-order:checkstyleMain :Atlas-order:checkstyleTest :Atlas-application:checkstyleMain :Atlas-application:checkstyleTest \
  :Atlas-application:bootJar
./gradlew --max-workers=2 --console=plain --no-daemon \
  :Atlas-application:test --rerun --tests 'com.atlas.application.config.ConfigEnvVarReachabilityTest' \
  --tests 'com.atlas.application.config.SchedulingConfigurationTest' \
  --tests 'com.atlas.ModularDataOwnershipTest' --tests 'com.atlas.ModuleBoundaryTest'
python3 -B scripts/db/migration_lint_test.py
python3 -B scripts/db/migration-lint.py --base c8889198
ATLAS_SUBSCRIPTION_STRICT_TRANSITIONS=false ATLAS_PAYMENT_PROVIDER=disabled \
  docker --context colima compose --env-file /dev/null -p atlasexp-1341-subscription-config \
  -f compose.yaml --profile observability config --quiet
python3 -B load-tests/generate-traffic-inventory.py
python3 -B load-tests/traffic-inventory_check.py
```

- 추가 파싱: V75의 `lint_sql`과 `lint_versions` 직접 호출 결과 0건, 원본 V36 수정 0건
- 프로필 확인: `config --format json`에서 true와 false를 별도 확인, 프로필 없는 최초 출력 검사 실패 뒤 올바른 프로필로 재실행
- 산출물 확인: `Atlas-application.jar`에 `Atlas-order.jar`와 V75 포함
- 병합 시 테이블 수 확인
  - 단독 브랜치: 기준 107개에 V75 한 개를 더한 108개
  - #1340 통합 시: V73의 광고 마감 테이블 세 개를 더한 111개

## 격리 재검증

- 검증 코드: `c735d8df` / JDK 25.0.5 / PostgreSQL 18.6
- 호스트: Colima 4 vCPU, 메모리 약 6.2GB / Gradle 작업자 최대 2개, fork 1개
- 실행 순서: PostgreSQL 통합 시험, 별도 Compose 계약 스모크, Prometheus 화면 확인
- 작업 경계: V75만 추가, 기존 마이그레이션 SQL 65개와 바이트 일치
- 기동 직전 guard: 0, 신규 컨테이너에는 실행 소유 라벨 지정

| 검증 | 종료 코드 | 결과 |
|---|---:|---|
| 위 Gradle 시험과 bootJar | 0 | 1분 30초, 52건 중 51건 통과, 장시간 부하 1건 제외 |
| V67 이력 보존과 V75 | 0 | V75 한 건 적용, 기존 구독·청구서 내용 일치, 재적용 0건 |
| 경합, 재기동과 HTTP 계약 | 0 | 경합과 장애 13건, 같은 DB 재기동 2건, HTTP 계약 4건 |
| 로컬 이미지와 Compose 기동 | 0 | 유일 태그의 이미지 빌드, 별도 DB에서 V75와 readiness 확인 |
| Compose API와 DB 스모크 | 0 | 최초 반영 4건, 동일 응답 재생 3건, 입력 오류와 권한 및 내용 충돌 거절 |
| Prometheus 화면 증거 검사 | 0 | 적용·재생 시계열 각 4개 원표본, PNG 1600×1040 |

V67 상태의 별도 시험 DB에 해지 구독과 FAILED·OPEN 청구서를 만들었다. V75 적용 후 구독과 청구서의 스냅샷은 그대로였고 재생 기록은 0건이었다. 신규 키 삽입은 1건, 같은 키의 재삽입은 거절됐다. 기존 데이터베이스를 사용하지 않았다.

Compose는 앱과 관리 포트만 loopback으로 열고 PostgreSQL을 호스트에 노출하지 않았다. 결제 provider를 비활성화한 채 합성 청구서 두 건을 검증했다.

같은 내용을 보낸 재생 응답은 최초 응답과 일치했다. 다른 실패 내용과 종결 뒤 신규 키는 409, 인증이나 키가 없는 경우는 각각 401과 400이었다.

- DB 판정: 구독 CANCELLED와 실패 횟수 3, 첫 청구서 FAILED 3회, 둘째 청구서 OPEN 1회
- 재생 기록: 첫 청구서 3건, 둘째 청구서 1건
- 데이터 이력 보존: [이전 시험](../../Atlas-application/src/test/java/com/atlas/order/subscription/SubscriptionInvoiceMigrationIntegrationTest.java)

### 시각 증거

- 파일: `subscription-transition-counts.png`, Prometheus 3.5 실제 Query 화면
- 조건: 위 Compose 스모크의 실제 표본, 성능 비교와 무관한 진단 화면
- UTC 범위: 2026-12-16 12:16:42.160–12:16:45.165
  - epoch ms: `1797423402160`–`1797423405165`
- 보는 법: 초록색 적용 횟수가 3에서 4로 증가할 때 청록색 재생 횟수는 3에서 유지
- 표본과 확인: 원표본 각 4개, 화면에서 두 시계열과 시간 축 확인, 오프라인 증거 검사 통과
- SHA-256: `ff24eac8daaa49ae32ea3b3ac59b7ae02074e1be44b1ead6ebd0511d5a2554ff`

```promql
sum by (outcome) (
  atlas_subscription_transition_total{
    job="subscription-verification",
    operation="FAILED",
    outcome=~"applied|replay"
  }
)
```

### 실행 제한

- 별개 운영 환경에서의 마이그레이션, 실제 수금, 배포는 범위 밖
- 미실행: 부하 smoke/full과 성능 비교
  - 고부하 예비 표본: 호스트 load1 9.42, 기준 8 초과
  - 재개 조건: 새 독점 슬롯, 호스트 load1 8 및 Colima load1 3 이하의 연속 표본
- Grafana 렌더링: 공식 이미지 확보와 렌더 요청은 성공, 화면에 `No data`가 표시돼 증거에서 제외

## V75 적용 수 검증의 정정

- 재현: [#1347](https://github.com/Neo1228/ATLAS/pull/1347) CI의 `expected 1 but was 3`
- 변경 원인: 이전 격리 환경의 V67 이후에 앱 V68과 V69가 합류
- 검사 범위: 격리한 PostgreSQL의 `classpath:db/migration`, 정산 투영 Flyway 제외

기존 시험은 V67 이후 실행한 마이그레이션을 모두 V75의 적용 수로 셌다. 잔여 버전 중 V75 미만의 마지막 버전까지 먼저 진행한 뒤, V75의 대기와 적용을 한 건으로 나눠 확인한다. V67에서 만든 부모와 청구서 스냅샷의 보존, 키 유일성 및 재실행 0건 기준은 그대로다.

- 재검증 지점: `e8a4ab33`, JDK 25.0.5와 PostgreSQL 18.6
- 실행 결과: 30초, 종료 코드 0, 마이그레이션 1건과 기준 스키마 5건 통과
- Flyway 기록: V67에서 V68과 V69의 2건 적용, V69에서 V75의 1건 적용, V75 재실행 0건
- 보존 확인: 부모와 청구서 스냅샷 동일, 시도 이력 0건, 동일 결과 키의 두 번째 삽입 거절

```sh
export ATLAS_SETTLEMENT_PROJECTION_ENABLED=false ATLAS_PAYMENT_PROVIDER=disabled ATLAS_TEST_FORKS=1
ATLAS_TEST_POSTGRES_OWNER="$tag" ./gradlew --max-workers=2 --console=plain --no-daemon \
  :Atlas-application:test --rerun \
  --tests 'com.atlas.order.subscription.SubscriptionInvoiceMigrationIntegrationTest' \
  --tests 'com.atlas.schema.BaselineSchemaIntegrationTest'
```

## 한계와 복구

A는 원본 바이너리가 아니다. 발행 정렬의 구독 ID 보조 키와 V75는 A와 B에 공통이다. 기존 호출 형태를 유지해 상태 판정과 키 보장 여부를 비교하며 원본 대비 성능 개선으로 해석하지 않는다.

5ms 간격으로 수집한 `pg_locks.waitstart` 표본은 실제 대기 시간의 하한이다. 관찰 사이에 끝난 대기와 A의 부모 잠금 시간은 0ms로 채우지 않는다.

같은 호스트의 짧은 확인으로 처리량을 주장하지 않는다. 서비스 호출에는 HTTP 비용이 없고, 인증과 503 응답은 별도 시험이다. 현재 상태만 보고 과거의 해지 의사를 추정하지 않는다. 변경 전후 대조와 복귀 절차는 [운영 가이드](../operations-guide.md)의 구독 청구 항목을 따른다.
