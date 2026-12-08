# ADR-0150: Service 분해 경계

- 상태: 채택, #1128 강제 분리 되돌림
- 날짜: 2026-12-08
- 관련:
  - [#1128](https://github.com/Neo1228/ATLAS/issues/1128)
  - [ADR-0069](ADR-0069-layered-naming-and-runtime-configuration.md)

## 맥락

600줄 이상 service를 줄이기 위해 `Applier`, `Sweeper`, `Executor` 같은 top-level class를 추가했다. 결과적으로 layer 경계가 아니라 파일 크기를 기준으로 class가 생겼고, service 구현이 use-case를 조립하는 경계가 흐려졌다.

Service Layer는 application boundary와 use-case orchestration의 경계다. class 분리는 독립 변경 이유, 상태, transaction 경계가 있을 때만 한다. 줄 수는 분리 이유가 아니다.

## 결정

- service 구현: 하나의 use-case 응집 단위
- 내부 단계: private method 또는 owner nested class 우선
- top-level collaborator: 독립 상태/lifecycle, 별도 transaction·lock, module 계약 중 하나가 있을 때만
- 이름은 실제 layer 기준
  - controller: `*Controller`
  - service 구현: `*ServiceImpl`
  - repository: `*Repository`
- `Workflow`, `Processor`, `Recorder`, `Worker`, `Applier`, `Executor`, `Sweeper`, `Helper`, `Util`, `Manager`, `Support` top-level 신규 0건
- interface와 `*Impl`은 module 계약에만
- transaction, owner/lease fence, provider HTTP: 분리 이유 0건

## 결과

- #1136 Payment phase, #1137 Admission expiry, #1138 Order expiry, #1139 Checkout result 분리 전부 되돌림
- `PaymentServiceImpl` 919줄, `AdmissionServiceImpl` 602줄, `OrderServiceImpl` 627줄, `CheckoutPaymentServiceImpl` 841줄
- 새 helper class 0건, artificial top-level collaborator 0건
- `#1128`의 줄 수 기준 분리 중단
- 공개 API, transaction, provider 호출, lock 경계 변경 0건

## 대안

| 대안 | 판정 |
|---|---|
| 줄 수 기준 top-level helper | layer 경계와 명칭 일관성 훼손 |
| 모든 로직을 무조건 한 class에 유지 | 독립 상태·transaction 책임을 놓침 |
| intra-module interface 추가 | AGENTS의 module 계약 원칙과 충돌 |
| helper 기능을 repository로 이동 | layer 책임 위반 |

## 검증

- `atlas-admission:test`: 36 tests
- `atlas-order:test`: 92 tests
- `atlas-payment:test`: 100 tests
- checkstyle, module boundary
- 성능 측정 아님, 구조 판단

## 외부 기준

- Martin Fowler, [Service Layer](https://martinfowler.com/eaaCatalog/serviceLayer.html): application boundary와 use-case orchestration
- Martin Fowler, [Extract Class](https://refactoring.com/catalog/extractClass.html): 책임 분리 refactoring
- Martin Fowler, [Anemic Domain Model](https://martinfowler.com/bliki/AnemicDomainModel.html): layer와 domain logic 분리
