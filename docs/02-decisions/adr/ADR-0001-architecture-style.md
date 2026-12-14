# ADR-0001: 초기 아키텍처 방향

- 상태: ✓ 구조, 기술 방향 승인. 구현, 배포는 별도 승인 대상
- 날짜: 2026-11-02
- 담당: 프로젝트 책임자
- 관련 요구사항: [FR-001~003](../../01-requirements/requirements-index.md), [NFR-001~002](../../01-requirements/requirements-index.md)

## 배경

- 주문, 재고, 결제, 정산의 정합성과 장애 복구 검증용 구조 요구
- 팀 규모, 부하, 배포 제약은 결정 전. 독립 서비스 운영 근거 부재

## 판단 기준

- 모듈별 데이터 소유권과 transaction 경계 검증 가능성
- 낮은 운영 부담, 통합·장애 시험 재현 가능성
- 별도 queue/cache/broker는 병목 측정과 비교 가능한 이점 확인 후 검토
- A/B/C 장기 범위 유지

## 근거와 대안

| 대안 | 설명 | 이점 | 비용, 위험 |
|---|---|---|---|
| A. Modular Monolith First — 선택 | 한 번의 배포 안에서 모듈 경계와 데이터 소유권을 유지 | transaction, test 단순화, 경계 명확화 | 독립 확장, 배포 제한, 경계 약화 위험 |
| B. Microservices | 도메인별 service, 배포, 저장소 분리 | 독립 배포, 확장 | network failure, distributed transaction, 운영 부담 증가 |
| C. 단순 monolith | 단일 application, 명시적 모듈, 데이터 경계 부재 | 시작이 단순 | 결합 증가, 변경, 검증 어려움 |

## 결정

- **아키텍처:** Modular Monolith First. 한 번의 배포 안에서 모듈 경계와 데이터 소유권 유지
- **Runtime:** JDK 25 LTS, Spring Boot 4.1.2, PostgreSQL 18.6, Gradle Wrapper 9.8.2
- **Test tooling:** Testcontainers 2.0.5 verifies PostgreSQL behavior
- **ArchUnit:** 1.5.1 checks package dependencies without `package-info` markers
- **Build:** Boot 4 Flyway uses the dedicated starter. Versions and rationale: [D-040](../../00-governance/decision-log.md), [REF-065~067/098](../../00-governance/reference-register.md)
- **CI:** Temurin 25. The deployment JDK distribution and licensing remain undecided
- PostgreSQL은 영속 데이터의 기준 저장소
- 모듈 소유권, 짧은 transaction은 [D-038](../../00-governance/decision-log.md), campaign counter 순번 발급은 [D-039](../../00-governance/decision-log.md) 참조
- 로컬 schema/migration은 [Issue #72](https://github.com/Neo1228/ATLAS/issues/72)에서 구현
- 운영 isolation, lock 복구는 결정 전
- 별도 queue/cache/broker는 기본 구성 미포함
- queue/cache/broker는 부하 시험에서 병목과 비교 가능한 이점 확인 시에만 검토 (D-037, Q-008)
- Gate 2의 Buyer 흐름 기준과 Gate 3 설계 승인. 초기 실행 작업은 [Issue #72](https://github.com/Neo1228/ATLAS/issues/72)에서 추적

## 상위 아키텍처

```mermaid
flowchart LR
    Buyer[구매자 / 판매자] --> App["ATLAS application<br/>Java + Spring Boot<br/>단일 배포"]
    App --> DB[("PostgreSQL<br/>영속 데이터의 기준 저장소")]
    App --> PSP["PayPal Sandbox API"]
    App -. "부하 시험에서 이점 확인 시" .-> Optional["선택적 queue / cache / broker"]
```

## Gate 3 초기 모듈·데이터 설계

모듈 범위는 현재 Buyer 흐름 한정. 이름, 경계는 실제 불변조건과 의존 관계에 따라 검토하며 장기 기능 전체의 모듈 선고정 배제

| 모듈 | 현재 범위의 책임 | 경계 |
|---|---|---|
| Campaign | 현재 Campaign/SKU와 판매 시작 상태 | 자격 정책은 결정 전 |
| Admission | Ticket, key, sequence, retry, 재진입 | 순번 기록은 D-039 참조 |
| Inventory | 재고 pool, 예약, claim/release, 수량 보존 | PostgreSQL 동시성 SQL은 [ADR-0004](ADR-0004-jpa-and-sql-boundary.md) 참조. 성능 비교 미실시 |
| Order/Checkout | Buyer 흐름 조정, test window, 주문 상태 전이 | PSP operation 상태는 Payment 모듈 소유 |
| Payment | PayPal Sandbox의 authorization, capture, refund 호출과 webhook 수신 | provider 경계와 상태는 [ADR-0026](ADR-0026-paypal-sandbox-payments.md), [ADR-0029](ADR-0029-order-payment-recovery-contract.md) 참조 |

> [!NOTE]
> 이 ADR은 초기 modular-monolith와 transaction 경계 결정 기록
> 현재 관련 계약은 [ADR-0019](ADR-0019-seller-product-categories.md), [ADR-0027](ADR-0027-account-jwt-authentication.md), [ADR-0026](ADR-0026-paypal-sandbox-payments.md), [ADR-0020](ADR-0020-seller-settlement-statement.md)에서 구체화

```mermaid
flowchart LR
    Buyer[구매자] --> Admission
    Admission -->|"자격 확인 API"| Campaign
    Campaign -->|"재고 pool 생성 API"| Inventory
    Buyer --> Checkout["Order / Checkout"]
    Checkout -->|"공개 API"| Admission
    Checkout -->|"공개 API"| Inventory
    Checkout -->|"공개 API"| Payment
    Campaign --> DB[("PostgreSQL<br/>단일 database / schema")]
    Admission --> DB
    Inventory --> DB
    Checkout --> DB
    Payment --> DB
    Payment --> PSP["PayPal Sandbox API"]
```

- **데이터 소유권:** PostgreSQL database/schema 하나 사용
- 모듈별 table과 쓰기 소유권 분리, 모듈 간 호출은 공개 API 제한, 다른 모듈 repository 직접 접근 금지
- **Transaction:** 도메인 불변조건을 지키는 데 필요한 짧은 transaction 사용
- 같은 local transaction에 모듈 API 참여 가능하나 PSP network call은 transaction 밖 실행
- isolation, 실제 경계, schema, lock 복구는 결정 전
- **Queue 순번:** Admission은 Campaign counter row를 초기화, 잠근 뒤 같은 transaction에서 ticket 기록 ([D-039](../../00-governance/decision-log.md))
- 첫 적격 join 시 row 생성, commit 순서는 PostgreSQL 보존
- 같은 Campaign의 경합은 승인된 측정 대상이며 아직 실측 전
- PostgreSQL sequence는 gap 발생, commit 순서 미보장 ([REF-057](../../00-governance/reference-register.md))
- **경계 검사:** ArchUnit 1.5.1 test-scope 규칙이 `package-info` annotation 없이 Gradle 모듈 간 허용 package 의존 검사 ([REF-098](../../00-governance/reference-register.md)). 검사 결과는 작성한 규칙만 확인하며 도메인 정확성, 성능 미보장
- 승인된 Q-008 부하 profile 사용. 단위, 계산, 결정 전 입력은 아래 표 기록, 운영 목표 미설정
- 로컬 재고 기준: 조건부 atomic `UPDATE`와 주문별 transaction lock
- 운영 lock 방식·성능: `운영 게이트`(승인된 부하 환경 필요, 수용 기준 = 비교 가능한 처리량, 차단 대상 = 운영 lock 선택), 처리 용량 추정 배제
- 초기 구현 작업은 [Issue #72](https://github.com/Neo1228/ATLAS/issues/72)에서 추적. 현재 PayPal Sandbox operation과 payment recovery는 [ADR-0026](ADR-0026-paypal-sandbox-payments.md), [ADR-0029](ADR-0029-order-payment-recovery-contract.md) 참조

## 처리 용량 계산 틀 — 합성·보고 전용

| 항목 | 입력, 계산 | 해석 |
|---|---|---|
| Session 유입률 | 10,000 sessions/60m ≈ 2.8/s; 2×/4× ≈ 5.6/11.1/s ([D-031~D-033](../../00-governance/decision-log.md)) | 합성 입력. 운영 수요나 처리량 목표 아님 |
| 단계별 요청률 | 단계별 offered/achieved RPS 측정 | sessions/s만으로 계산 불가. session당 request 수와 단계별 분포 필요 |
| 완료 session TPS | 측정 구간의 완료 Buyer session 수 / 초 | 유입률과 별도. PENDING/UNKNOWN은 완료 전, 진행 중 |
| 진행 중 동시성 | 안정 구간에서 `L ≈ λ × W` ([REF-022](../../00-governance/reference-register.md)) | 같은 단계의 유입률 λ와 지연시간 W 필요. W는 `추가 검증`(EXP-013 후속 부하) 항목으로 계산 불가 |
| DB QPS | 선언한 query 범위의 초당 query만 기록 | API RPS와 다른 단위. 현재 실측 0건 |

Q-008 합성 workload:

- 기준: Buyer session 10,000/60분(약 2.8 session/s), 2×, 4× 단계
- 결정 전: burst 구간, think time, 동시성, request mix 및 실행 환경과 자원 설정 ([Q-008](../../01-requirements/requirements-index.md#assumptions-and-open-questions))
- EXP-013은 로컬 20분 측정, queue 경합은 `추가 검증`(EXP-013 후속) ([보고서](../../03-experiments/EXP-013-gate4-20-minute-calibration.md))
- **저장소 경계:** 저장소와 배포 단위는 각각 하나. 배포 주기, 팀, 데이터 및 보안 책임 또는 측정된 확장성 제약의 독립 시에만 분리 검토
- **의존성 선택:** 유지관리 중인 라이브러리와 직접 구현을 기능, 운영, 보안, 라이선스 비용으로 비교
- 대안과 실행, 테스트, 빌드 적용 범위 기록 ([Issue #75](https://github.com/Neo1228/ATLAS/issues/75))

## 재검토 조건

- 독립된 team/deployment 요구 발생
- 모듈 간 변경과 장애 결합 증가
- 부하 시험에서 단일 deployment 또는 PostgreSQL 병목 반복 확인
- 데이터 소유권 변경 또는 실측 결과와 현재 가설 불일치

## 판단 근거

- [REF-023](../../00-governance/reference-register.md): Shopify 재고 사례는 MySQL, Shopify 환경에 한정. PostgreSQL schema나 처리량 목표로 일반화 금지
- [REF-050/052~055/098](../../00-governance/reference-register.md): modular monolith와 경계 검사 사례
  - Shopify: 의미상 package 이름과 runtime 의존 불일치 가능성 지적
  - ArchUnit: ATLAS가 정한 package 규칙만 검사, 도메인 경계 보증 배제
- [REF-056~058](../../00-governance/reference-register.md): PostgreSQL lock/sequence 의미와 vendor 재고 사례
- 운영 PostgreSQL 버전은 결정 전, vendor 성능 주장은 독립 검증 전

## 용량 가정

- 프로필: `P4` / `S2` — 목표 프로필, 운영 검증은 `운영 게이트`(승인 부하 환경); 결정 근거는 modular monolith의 확장 상한 가정
- 문서 조건: 합성 Buyer session 10,000/60분 ≈ 2.8/s, 2×/4× = 5.6/11.1/s([D-031~D-033](../../00-governance/decision-log.md)), 운영 수요 / 처리량 목표 아님; DB QPS 실측 0건, W는 `추가 검증`(EXP-013) 항목으로 Little 계산 불가
- 산정: `Cores = λ ÷ (TPC × U)`, `C = λ × W`; `T1` app 2대+PG4, `T2` app 4–6대+PG8+replica, `T3` app 12+PG16은 목표 표; 연결 `앱 인스턴스 × Hikari ≤ max_connections × 0.8`
- `S2` 50 TPS는 캠페인 예산, 본문 2.8 sessions/s와 미연결; 같은 표 혼합 금지
- 신뢰도: 목표(운영 `운영 게이트`); 누락 가정: TPC / U / W, 운영 DAU, burst / think time / request mix
- 상세: [capacity-claim-register](../capacity-claim-register.md#5-문서별-등록)

## 검증 상태

- 모듈 경계 / 의존성: `측정`(ArchUnit, 작성한 규칙만)
- 처리 용량 / Little: `계산`(합성 입력 10,000 sessions/60분)
- 운영 lock / 성능: `운영 게이트`(승인 부하 환경, 비교 처리량)
- queue 경합 / W와 DB QPS: `추가 검증`(EXP-013 후속)
- 운영 isolation / schema와 lock 복구: `설계상 제외`(초기 구조 결정 범위, schema는 ADR-0004)
