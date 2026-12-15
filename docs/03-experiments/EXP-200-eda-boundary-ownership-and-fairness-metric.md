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
- 조건: 실제 app, PostgreSQL, Prometheus, Grafana image renderer, `ATLAS_ADMISSION_FAIRNESS_METRICS_ENABLED=true`, `ATLAS_ADMISSION_FAIRNESS_METRICS_POLL_INTERVAL=PT5S`, seed `admission_ticket` 5행
- 파일과 sha256은 PR 본문과 게시 후 이 절에 기록

## 실행 명령

- targeted: `./gradlew :Atlas-admission:test --tests 'com.atlas.admission.service.impl.AdmissionServiceTest' :Atlas-application:test --tests 'com.atlas.ModuleBoundaryTest' --tests 'com.atlas.ModularDataOwnershipTest' --tests 'com.atlas.application.service.ReservationWebhookSchedulerTest' --tests 'com.atlas.application.service.PayPalReconciliationSchedulerTest' --tests 'com.atlas.application.service.AdmissionFairnessMetricsSchedulerTest' --tests 'com.atlas.application.provider.event.EventBrokerPublishersReservationTest' --tests 'com.atlas.application.service.SettlementEntryEventConsumerTest' --console=plain`
- integration: `./gradlew :Atlas-application:test --tests 'com.atlas.admission.AdmissionFairnessMetricsIntegrationTest' --tests 'com.atlas.order.LocationReservationServiceIntegrationTest' --tests 'com.atlas.application.repository.PayPalReconciliationCheckpointRepositoryIntegrationTest' --console=plain`
- migration lint: `python3 scripts/db/migration_lint_test.py`

## 한계

- 정적 결합 수치는 소스와 SQL literal 기반, 런타임 호출 빈도 미반영
- 공정성 지표 GUI 캡처는 실제 지표 경로 검증용, 부하·지연 성능 근거 아님
- 외부 EDA 사례 수치는 회사별 조건 값, ATLAS 재측정 0건
