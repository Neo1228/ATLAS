# ADR-0150: Service 분해 경계

- 상태: 채택, #1128 강제 분리 revert
- 날짜: 2026-12-08
- 관련:
  - [#1128](https://github.com/Neo1228/ATLAS/issues/1128)
  - [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md)

## 맥락

600줄 기준으로 service를 줄이면서 top-level 보조 class를 추가했다. 결과적으로 계층 경계가 아니라 파일 크기가 class 경계가 됐고, Service가 업무 흐름과 transaction을 조립하는 책임이 흐려졌다.

이 저장소는 Controller, Service, Repository의 단순 계층형 구조를 쓴다. Service는 업무 흐름과 transaction을 담당하고, Repository는 영속 접근을 담당한다. class 분리는 독립 책임, 상태, transaction 경계가 있을 때만 한다. 줄 수는 분리 기준이 아니다.

## 결정

- Service 구현: 하나의 업무 책임 단위
- 내부 단계: private method 또는 owner nested class
- top-level 보조 class: 독립 상태, 별도 transaction·lock, module 계약 중 하나일 때만
- class 이름: 실제 계층 기준
  - Controller: `*Controller`
  - Service 구현: `*ServiceImpl`
  - Repository: `*Repository`
- 계층 이름이 아닌 top-level 보조 class 신규 생성 0건
- interface와 `*Impl`: module 계약만
- transaction, owner/lease fence, provider HTTP: 분리 이유 0건

## 결과

- #1136 Payment, #1137 Admission, #1138 Order, #1139 Checkout의 강제 분리를 revert
- `PaymentServiceImpl` 919줄, `AdmissionServiceImpl` 602줄, `OrderServiceImpl` 627줄, `CheckoutPaymentServiceImpl` 841줄
- 새 top-level 보조 class 0건
- repository 구현: `Jdbc*Store` -> `Jdbc*Repository`, `DatabaseReservationStatusReader` -> `DatabaseReservationStatusRepository`
- `InventoryAdvisoryLock` -> `InventoryAdvisoryLock` model로 이동
- `ShoppingTools` -> `ShoppingTools`
- ArchUnit: repository name, controller name, artificial helper suffix 검사
- `#1128`의 줄 수 기준 분리 중단
- migration 이름: `JdbcPayoutDispatchRepository` -> `JdbcPayoutDispatchRepository`, `JdbcPayoutOperatorActionRepository` -> `JdbcPayoutOperatorActionRepository`, `JdbcSellerPayoutProfileRepository` -> `JdbcSellerPayoutProfileRepository`, `JdbcPayPalBalanceReportRepository` -> `JdbcPayPalBalanceReportRepository`, `ShoppingTools` -> `ShoppingTools`, `InventoryAdvisoryLock` -> `InventoryAdvisoryLock`
- 공개 API, transaction, provider 호출, lock 경계 변경 0건

- 이전 이름 표기: `JdbcPayoutDispatchStore`, `JdbcPayoutDispatchStore.java:57-72`, `JdbcPayoutDispatchStore.java:63`, `JdbcPayoutOperatorActionStore`, `JdbcSellerPayoutProfileStore`, `JdbcPayPalBalanceReportStore`, `ShoppingToolExecutor`, `ShoppingToolExecutor[execute]`, `InventoryAdvisoryLockKey`, `InventoryAdvisoryLockKey.encode`, `InventoryAdvisoryLockKeyTest`, `JdbcPayoutDispatchStore.claim`, `JdbcPayPalBalanceReportStore.countPendingExceptions`, `JdbcPayoutDispatchStore.metricsSnapshot`

## 대안

| 대안 | 판정 |
|---|---|
| 줄 수 기준 top-level 보조 class | 계층 경계와 명칭 일관성 훼손 |
| 모든 로직을 무조건 한 class에 유지 | 독립 상태·transaction 책임을 놓침 |
| intra-module interface 추가 | module 계약 원칙과 충돌 |
| 보조 기능을 Repository로 이동 | 영속 접근 책임 위반 |

## 검증

- `atlas-admission:test`: 36 tests
- `atlas-order:test`: 92 tests
- `atlas-payment:test`: 100 tests
- `:atlas-application:compileJava`, `compileTestJava`, `checkstyleMain`
- 성능 측정 아님, 구조 판단

## 기준

- 이 저장소의 [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md): 계층 패키지와 이름 규칙
- [AGENTS.md](../../../AGENTS.md): Controller, Service, Repository 책임과 class 분리 원칙

## Refund nested 적용

- `OrderRefundServiceImpl`의 claim 보상, provider adjustment, 확정 원장 반영은 private static nested class 유지
- top-level `*Service`/`*Applier` helper 생성 0건
- `OrderRefundStructureTest`가 nested 4개의 private static과 top-level 부재 검증
- 공개 API, transaction, idempotency, ledger 순서 변경 0건
