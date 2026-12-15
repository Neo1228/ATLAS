# EXP-200 EDA 경계 소유권 이동과 공정성 지표 검증

- 상태: 검증 완료
- 날짜: 2026-12-15
- 관련: [#1299](https://github.com/Neo1228/ATLAS/issues/1299), [ADR-0179](../02-decisions/adr/ADR-0179-eda-transition-preconditions-and-evidence.md), [ADR-0141](../02-decisions/adr/ADR-0141-module-table-ownership.md), [D-272](../00-governance/decision-log.md)

## 목적

- `Atlas-application`의 다른 도메인 소유 테이블 직접 SQL write 예외 축소와 세 저장소 데이터 접근의 소유 모듈 이동
- 이벤트·스케줄러 입력 검증과 poison, timeout, lease 경계 회귀 시험 보강
- EDA 전환 전 결합 수치 측정과 실제 애플리케이션 공정성 지표 GUI 캡처로 소유권 이동 후 동작 확인

## 조건

- 기준 커밋: `b1d9745c`와 이슈 #1299 작업 트리
- 정적 결합 계측: `python3 scripts/coupling-audit.py imports`, `tx-static`, `sql`
- 실행 환경: JDK 25, PostgreSQL Testcontainers 통합 시험, Grafana 12.1.1 공식 renderer
- GUI 캡처: `atlas-incident-local` 대시보드 panel 12 `Admission fairness gauges`, 실제 `ATLAS_ADMISSION_FAIRNESS_METRICS_ENABLED=true` 애플리케이션과 seed `admission_ticket` 사용

## 결과

### 소유권 이동

| 대상 | 이전 위치 | 이후 위치 | 검증 |
|---|---|---|---|
| admission 공정성 조회 | `Atlas-application/repository/AdmissionFairnessMetricsRepository` | `Atlas-admission/repository/AdmissionFairnessMetricsRepository` | `AdmissionService.fairnessSnapshot()` 계약, `AdmissionFairnessMetricsIntegrationTest` |
| 예약 webhook outbox | `Atlas-application/repository/ReservationWebhookOutboxRepository` | `Atlas-order/repository/ReservationWebhookOutboxRepository` | `ReservationWebhookOutboxService` 계약, `ReservationWebhookSchedulerTest`, `LocationReservationServiceIntegrationTest` |
| PayPal 대조 checkpoint | `Atlas-application/repository/PayPalReconciliationCheckpointRepository` | `Atlas-payment/repository/PayPalReconciliationCheckpointRepository` | `PayPalReconciliationCheckpointService` 계약, `PayPalReconciliationSchedulerTest`, `PayPalReconciliationCheckpointRepositoryIntegrationTest` |

### 정적 결합 계측

| 지표 | 이동 전 | 이동 후 | 명령 |
|---|---:|---:|---|
| application 교차 소유 table read 지점 | 14 | 11 | `python3 scripts/coupling-audit.py sql` |
| application 교차 소유 table write 지점 | 3 | 1 | `python3 scripts/coupling-audit.py sql` |
| application write 예외 맵 | 3 | 1 | `ModularDataOwnershipTest` |
| application transaction 영역 | 24 | 20 | `python3 scripts/coupling-audit.py tx-static` |
| application transaction 영역 중 타 모듈 호출 | 12 | 12 | `python3 scripts/coupling-audit.py tx-static` |
| 도메인 모듈 쌍별 import | 18 | 18 | `python3 scripts/coupling-audit.py imports` |
| 도메인 모듈 양방향 import 쌍 | 0 | 0 | `python3 scripts/coupling-audit.py imports` |

- 남은 application cross-owner write 1건 `admission_ticket` tombstone purge, read 11건 workflow status read pool과 payment, order, settlement reconciliation 조회
- 모듈 경계 test와 소유권 test가 감소 고정

### 예외·경계 보강

- `ReservationWebhookScheduler`: connectTimeout과 readTimeout 0 이하 거부 test 추가
- `EventBrokerPublishers.BatchSender`: sendTimeout 0 이하 거부 test 추가
- `NotificationEventConsumer`: inbox lease 0 이하 거부 guard 추가
- `EventInboxRepository.claim`: consumer, eventId, claimedBy, lease 필수 검증 guard 추가
- `SettlementEntryEventConsumerTest`: 소수 숫자 거부 test 추가
- `scripts/db/migration_lint_test.py`: module 경로 대소문자 rename 허용과 migration filename rename 차단 test 추가

### GUI 캡처

- 대시보드: `atlas-incident-local`, panel 12 `Admission fairness gauges`
- 조건: 실제 app image `atlas-application:ev-db0cd98d4a44`, PostgreSQL, Prometheus, Grafana 12.1.1 image renderer, `ATLAS_ADMISSION_FAIRNESS_METRICS_ENABLED=true`, `ATLAS_ADMISSION_FAIRNESS_METRICS_INITIAL_DELAY=PT5S`, `ATLAS_ADMISSION_FAIRNESS_METRICS_POLL_INTERVAL=PT5S`
- seed: `admission_ticket` 5행, buyer-a 2행, buyer-b 1행, buyer-c 1행, buyer-d 만료 1행, seller `11111111-1111-1111-1111-111111111111`, sku `eda1299-fairness-sku`
- 측정 값: jain `0.8888888888888888`, repeat_share `0.3333333333333333`, waiter_expired_ratio `0.2`
- 캡처 시각: from `1797336148`(2026-12-15 21:02:28 KST) to `1797336197`(21:03:17 KST), seed 21:02:33 KST
- 명령: `RENDER_WIDTH=1600 RENDER_HEIGHT=520 RENDER_THEME=light load-tests/evidence/render-panel.sh atlas-incident-local 12 1797336148 1797336197 /Users/mz01-juwannam/Documents/ATLAS/.local/out/eda1299/admission-fairness-panel.png`
- 파일: `evidence/pr-1300/admission-fairness-panel.png`, sha256 `175318b1850c9d3ed2b43d8269fc3ecbb354d5398be5d99337aea5f3c994db36`
- 이미지: `https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-1300/admission-fairness-panel.png`

## 실행 명령

- targeted: `./gradlew :Atlas-admission:test --tests 'com.atlas.admission.service.impl.AdmissionServiceTest' :Atlas-application:test --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.ModularDataOwnershipTest' --tests 'com.atlas.application.service.ReservationWebhookSchedulerTest' --tests 'com.atlas.application.service.PayPalReconciliationSchedulerTest' --tests 'com.atlas.application.service.AdmissionFairnessMetricsSchedulerTest' --tests 'com.atlas.application.provider.event.EventBrokerPublishersReservationTest' --tests 'com.atlas.application.service.SettlementEntryEventConsumerTest' --console=plain`
- integration: `./gradlew :Atlas-application:test --tests 'com.atlas.admission.AdmissionFairnessMetricsIntegrationTest' --tests 'com.atlas.order.LocationReservationServiceIntegrationTest' --tests 'com.atlas.application.repository.PayPalReconciliationCheckpointRepositoryIntegrationTest' --console=plain`
- migration lint: `python3 scripts/db/migration_lint_test.py` → 40 tests OK
- full: `JAVA_HOME=/opt/homebrew/opt/openjdk@25 ./gradlew clean check --console=plain` → BUILD SUCCESSFUL in 13m 34s (86 tasks)

## 한계

- 정적 결합 수치는 소스와 SQL literal 기반, 런타임 호출 빈도 미반영
- 공정성 지표 GUI 캡처는 실제 지표 경로 검증용, 부하·지연 성능 근거 아님
- 외부 EDA 사례 수치는 회사별 조건 값, ATLAS 재측정 0건
