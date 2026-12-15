# ADR-0152: Layered provider와 service 이름

- 상태: Accepted
- 날짜: 2026-12-08
- 관련 결정: [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md), [ADR-0144](ADR-0144-redis-sentinel-admission-gate.md)
- 추적: [Issue #1127](https://github.com/Neo1228/ATLAS/issues/1127)

## 문제

| 문제 | 결과 |
|---|---|
| 외부 adapter가 service.impl 안에 배치 | 계층 탐색 비용 증가 |
| interface 이름과 구현 이름 불일치 | layout audit R6 위반 |
| service.impl adapter 이름 | layout audit R7 위반 |
| application adapter가 HTTP DTO 변환만 소유 | 짧은 class 증가 |
| provider 구현이 controller package와 혼합 | 의존 방향 불명확 |

## 결정

| 대상 | 위치 | 이름 |
|---|---|---|
| HTTP location adapter | application.provider.location | RemoteLocationClient |
| location bulkhead | application.provider.location | RemoteLocationClient.CellGuard |
| Kafka event adapter | application.provider.event | EventBrokerPublishers.Reservation |
| Redis admission adapter | application.provider.admission | StockAdmissionGate |
| payout FX service | settlement.service | PayoutFxService |
| payout age service | settlement.service | PayoutDispatchAgePolicyService |
| payout outcome service | settlement.service | PayoutDispatchOutcomeService |
| manual payout service | settlement.service | PayoutManualOperatorService |
| FX implementation | settlement.service.impl | PayoutFxServiceImpl |
| age implementation | settlement.service.impl | PayoutDispatchAgePolicyServiceImpl |
| outcome implementation | settlement.service.impl | PayoutDispatchOutcomeServiceImpl |
| manual implementation | settlement.service.impl | PayoutManualOperatorServiceImpl |

## 계층 규칙

| 규칙 | 기준 |
|---|---|
| Controller | HTTP 바인딩, 검증, 응답 매핑 |
| Application service | use-case 조율과 트랜잭션 경계 |
| Provider | 외부 시스템 adapter |
| Settlement service | payout·settlement 불변식 |
| Repository | SQL, row mapping |
| Application service → provider | 금지 |
| Provider → application service.impl | 금지 |
| Controller → repository | 금지 |
| Settlement → application | 금지 |
| Application → settlement service | 허용 |
| Application → settlement repository | 금지 |

## 이름 규칙

| interface | implementation | 판정 |
|---|---|---|
| PayoutFxService | PayoutFxServiceImpl | 허용 |
| PayoutDispatchAgePolicyService | PayoutDispatchAgePolicyServiceImpl | 허용 |
| PayoutDispatchOutcomeService | PayoutDispatchOutcomeServiceImpl | 허용 |
| PayoutManualOperatorService | PayoutManualOperatorServiceImpl | 허용 |
| RemoteLocationClient | 0건 | provider adapter |
| EventBrokerPublishers.Reservation | 0건 | provider adapter |
| StockAdmissionGate | 0건 | provider adapter |
| RemoteLocationClient.CellGuard | 내부 | provider 내부 협력 class |

## 이동

| 이전 | 이후 |
|---|---|
| application.service.impl.RemoteLocationClient | application.provider.location.RemoteLocationClient |
| application.service.impl.RemoteLocationClient.CellGuard | application.provider.location.RemoteLocationClient.CellGuard |
| application.service.impl.EventBrokerPublishers.Reservation | application.provider.event.EventBrokerPublishers.Reservation |
| application.service.impl.StockAdmissionGate | application.provider.admission.StockAdmissionGate |
| application.service.payout.PayoutManualOperatorService | 제거, controller가 settlement service 호출 |

## Manual payout adapter 제거

| controller | 호출 |
|---|---|
| SettlementPayoutOperatorController | PayoutManualOperatorService |
| PayPalPayoutOperatorController | PayoutManualOperatorService, PayoutDispatchApprovalService |
| HTTP request mapping | controller 내부 |
| settlement command | PayoutManualOperatorService.ProviderResolution |
| application adapter class | 0건 |

## Provider 경계

| provider | 외부 시스템 | domain port |
|---|---|---|
| RemoteLocationClient | inventory location HTTP | LocationClient |
| RemoteLocationClient.CellGuard | 내부 | 내부 bulkhead |
| EventBrokerPublishers.Reservation | Kafka | ReservationEventPublisher |
| StockAdmissionGate | Redis | StockAdmissionControl |

## Test matrix

| test | 확인 |
|---|---|
| ProviderLayerContractTest | provider package |
| ProviderLayerContractTest | domain port 구현 |
| ProviderLayerContractTest | interface + Impl 이름 |
| ProviderLayerContractTest | 단일 interface 구현 |
| ModuleBoundaryTest | service.impl 이름 |
| layout-audit | R6·R7 0건 |
| RemoteLocationClientTest | HTTP adapter |
| StockAdmissionGateTest | Redis adapter |
| EventBrokerPublishersReservationTest | Kafka adapter |
| PayoutManualOperatorServiceImplTest | manual command |
| PayoutFxServiceImplTest | FX 계산 |
| PayoutDispatchOutcomeServiceImplTest | outcome 전이 |

## Migration

| 단계 | 작업 |
|---|---|
| 1 | interface 이름을 *Service로 변경 |
| 2 | implementation 이름을 *ServiceImpl로 유지 |
| 3 | external adapter를 provider package로 이동 |
| 4 | provider test package 이동 |
| 5 | controller의 manual adapter 제거 |
| 6 | ModuleBoundary allowlist 정리 |
| 7 | layout audit R6·R7 0건 확인 |
| 8 | compile, checkstyle, test 실행 |

## Rollback

| 조건 | 조치 |
|---|---|
| provider 이동 실패 | 이전 package 복원 |
| naming rule 충돌 | ADR-0069와 layout audit 재확인 |
| controller wiring 실패 | settlement service bean 확인 |
| flag off | provider bean 조건 확인 |
| test 실패 | 이전 commit 복원 |

## 비목표

- HTTP API 변경
- DB schema 변경
- settlement invariant 변경
- provider network 변경
- controller route 변경
- port·adapter framework 도입
- 짧은 class 추가
- 별도 module 분리
- package depth 확장

## 결과

- 외부 adapter와 domain service 분리
- 이름 규칙과 layout audit 일치
- application manual adapter 제거
- controller → service → repository 의존 유지
- provider → application service.impl 의존 0건
- #1127 후속 계층 정리 완료

## 검증 명령

| 명령 | 목적 |
|---|---|
| `./gradlew :atlas-application:test --tests '*ProviderLayerContractTest'` | provider 경계 |
| `./gradlew :atlas-application:test --tests '*RemoteLocationClientTest'` | HTTP adapter |
| `./gradlew :atlas-application:test --tests '*StockAdmissionGateTest'` | Redis adapter |
| `./gradlew :atlas-application:test --tests '*EventBrokerPublishersReservationTest'` | Kafka adapter |
| `./gradlew :atlas-settlement:test --tests '*PayoutFxServiceImplTest'` | FX 계산 |
| `./gradlew :atlas-settlement:test --tests '*PayoutDispatchOutcomeServiceImplTest'` | outcome 전이 |
| `./gradlew :atlas-settlement:test --tests '*PayoutManualOperatorServiceImplTest'` | manual 명령 |
| `./gradlew :atlas-application:checkstyleMain` | main style |
| `./gradlew :atlas-application:checkstyleTest` | test style |
| `./gradlew :atlas-settlement:check` | settlement check |

## 운영 체크

| 항목 | 기준 |
|---|---|
| provider flag | 기존 조건 유지 |
| Kafka flag | publisher bean 조건 유지 |
| Redis flag | gate bean 조건 유지 |
| HTTP timeout | 기존 설정 유지 |
| circuit threshold | 기존 설정 유지 |
| manual flag | controller 조건 유지 |
| payout flag | approval·worker 조건 유지 |
| rollback | 이전 package 복원 |
| audit | namespace 변경 기록 |
| observability | metric 이름 유지 |

## 위험

| 위험 | 완화 |
|---|---|
| package 이동 import 누락 | full compile |
| provider test package 불일치 | test 실행 |
| controller manual wiring | context test |
| interface rename 참조 누락 | compile |
| layout audit 재발 | contract test |
| 문서 링크 깨짐 | markdown lint |
| flag off bean | context test |
| metric 이름 변경 | 기존 이름 유지 |

## 후속

| 후속 | 기준 |
|---|---|
| layout audit CI | R6·R7 0건 |
| provider package README | 위치 안내 |
| adapter metric | network 실패율 |
| Kafka buffer | backlog age |
| Redis circuit | open 비율 |
| location bulkhead | reject 비율 |
| naming review | interface + Impl |
| package review | provider vs service |
| provider test | classpath |
| service test | classpath |
| controller test | wiring |
| context test | flag |
| compile | import |
| style | naming |
| markdown | link |
| rollback | package |
| review | dependency |
| release | canary |
| monitoring | metric |
| alert | failure rate |
| capacity | connection |
| security | secret |
| audit | operator action |
| retention | log |
| backup | config |
| restore | package |
| cleanup | old package |
| documentation | ADR |
| final | layout audit |
