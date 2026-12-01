# ADR-0002: 기술 선택과 공통 처리 재검토

- 상태: ✓ 사용자 승인 stack 유지. migration, 운영 승인은 아님 ([D-040](../../00-governance/decision-log.md))
- 날짜: 2026-11-02
- 담당: 프로젝트 책임자
- 관련 기준: [FR-001/002/003, NFR-001/002](../../01-requirements/requirements-index.md), [Q-005/Q-007/Q-008/Q-009](../../01-requirements/requirements-index.md#assumptions-and-open-questions)
- 추적: [Issue #68 stack 승인](https://github.com/Neo1228/ATLAS/issues/68#issuecomment-6566855773), [기술 선택 근거](https://github.com/Neo1228/ATLAS/issues/68#issuecomment-6566950387), [Issue #78 재검토](https://github.com/Neo1228/ATLAS/issues/78)

## 배경

- D-040에는 버전과 현재 stack만 기록
- 비교 대상은 Java/Kotlin, Spring MVC/reactive, PostgreSQL/MySQL, Gradle/Maven
- 근거는 Issue #68과 참고자료
- 이 ADR은 이미 선택한 stack을 바꾸지 않은 이유와 근거의 한계를 정리합니다. 지원 버전은 호환성 근거이지 성능 우위의 증거가 아닙니다

## 판단 기준

- 검토 범위: JDK, runtime framework, database
- 추가 범위: Gradle/build, persistence interface
- 현재 선택 버전은 [D-040](../../00-governance/decision-log.md), [Q-009](../../01-requirements/requirements-index.md)에 기록
- 호환성과 지원 기간은 기술 선택의 근거이지 성능 우위의 증거가 아님. 직접 측정하지 않은 처리량, build 시간은 주장하지 않음
- 기존 library, API도 비교
- 요구 기능, 호환성, 보안, 라이선스에 맞는 성숙한 library는 직접 구현보다 우선

## 근거와 대안

| 선택 | 검토한 대안과 판단 | 근거, 한계 |
|---|---|---|
| Java 25 LTS | Java 25 유지, Kotlin은 제한 pilot으로 재검토 | REF-059/076/074/075 |
| Spring Boot 4.1.2 + MVC | MVC 유지, WebFlux/Quarkus는 조건부 비교 | REF-060/082/083/079 |
| PostgreSQL 18.6 | PostgreSQL 유지, MySQL/Redis 대안 기각 | REF-061/070 |
| Gradle Wrapper 9.8.2 | Gradle 유지, Maven 대안 비교 | REF-060/062/086/078 |
| JPA CRUD + PostgreSQL 전용 SQL | 일반 CRUD는 JPA, lock/atomic SQL은 native | ADR-0004, REF-056/057/072/073/097 |
| PostgreSQL 통합 test | Testcontainers로 실제 PostgreSQL 검증 | REF-056/057/065 |

### 표 보충

- Java는 사용자 선택이며 전체 source/test가 Java
- Java 25 전용 문법 요구 부재
- Kotlin은 nullability와 간결한 문법이 장점
- Kotlin은 stdlib/reflection, Spring `all-open`, Jackson module, 혼합 언어 규칙을 추가
- Oracle 지원 기간은 vendor별 차이 (REF-059)
- Spring Boot의 Kotlin 지원은 추가 plugin/dependency 필요 (REF-076)
- Android 전환, 도입 안내 자료는 backend 생산성, 결함률 비교가 아님 (REF-074/075)
- Boot 3.5.16도 Java 25 대상
- Quarkus는 cold-start, idle-memory 목표가 생기면 같은 workload로 비교
- WebFlux는 non-blocking 부하가 확인되면 같은 workload로 비교
- Quarkus 단일 embedded-ML service 비교는 재현 가능한 ATLAS benchmark가 아님 (REF-079)
- Startup, memory, p99 실측 미확인
- PostgreSQL 17.11, MySQL도 가능한 RDBMS
- 현재 코드는 advisory/row lock과 PostgreSQL 전용 migration/index 의미를 사용
- Redis만으로 예약 상태를 관리하면 주문, 원장과 원자 경계가 갈라짐
- Shopify Redis→MySQL 사례는 자체 workload이며 PostgreSQL 비교나 ATLAS 목표가 아님 (REF-070)
- ATLAS DB 성능 비교 미실행
- Gradle은 사용자 선택, Wrapper와 SHA pin으로 버전 고정
- Maven은 lifecycle, convention 예측성이 장점
- Gradle은 DSL, cache, 병렬화 유연성과 build-logic 복잡도를 함께 고려
- 기존 build는 작고 속도 비교 부재
- 두 도구 모두 Boot 4.1.2 지원 (REF-060/062/086)
- 비교 글은 통제 실험이 아님 (REF-078)
- 취향만으로 전환 배제
- 초기에는 모든 persistence를 SQL로 구현
- 일반 CRUD에 JPA를 적용하기로 후속 결정 ([ADR-0004](ADR-0004-jpa-and-sql-boundary.md))
- PostgreSQL lock, atomic SQL은 JDBC/native query로 유지
- Flyway가 DDL 관리
- Spring JDBC, JPA lock 자료 (REF-056/057/072/073/097)
- 성능 우위 실측 미확인
- H2/embedded DB는 `pg_advisory_xact_lock` 등 PostgreSQL 고유 동작 대체 불가
- 운영 환경 검증은 아님

## 공통 처리 기준

- **HTTP 오류:** Spring `ProblemDetail` / RFC 9457 사용
  - 표준 `type/title/status/detail`과 기계 판독용 `code` 반환
  - `atlas-application`의 `GlobalExceptionHandler`가 not-found/conflict, validation/framework 오류, 예상 밖 500 담당
  - 내부 500 상세는 client에 미노출
- **오류 소유권:** 각 도메인은 reason code를 가진 typed exception 하나 제공, `atlas-application`이 HTTP 응답으로 변환
- `IllegalArgumentException`은 client 계약으로 미사용
- Controller별 `ResponseStatusException` mapping 금지
- **검증:** HTTP request 형식은 Jakarta Bean Validation
  - Module service도 다른 caller를 위해 도메인 불변조건 검증
  - Controller는 transport 경계, service는 domain 경계 담당
- **조회, 변경:** `AdmissionService.find()`는 저장된 상태만 조회
- GET/`OrderResponse` 조립 중 만료, 승격, DB 쓰기 금지
- 만료는 scheduler 또는 명시적 상태 변경에서 처리, sweep 전 응답은 마지막 commit 상태 (REF-080/081)
- **Transaction:** 불변조건에 필요한 짧은 transaction 사용
- `@Transactional`은 일반 module operation, `TransactionTemplate`은 Order/Inventory/Payment의 명시적 block에 사용
- 같은 datasource/manager와 기본 `REQUIRED` 전파에서 모듈 JDBC 호출이 caller transaction에 참여
- PSP 호출은 transaction 밖, 원격 service 분리 뒤에도 같은 원자성 가정 금지
- **시간, 스케줄:** root configuration에서 `Clock` 주입, test는 조정 가능한 clock 사용
- Scheduler는 각 모듈 `.service`에서 만료 담당
- **공유 package:** root에는 공통 예외 처리와 Clock 설정만 둠. 공통 domain utility나 여러 구현체가 없어 `common` module 생성은 보류
- **보안, 운영:** Authentication/Tenant 격리와 metrics/tracing/alerts는 미승인, 미정
- 운영 backup/deployment/PSP 복구는 미승인, 미정
- “보통 필요”하다는 이유만으로 runtime dependency 추가 금지
- 승인된 기능과 운영 경계 요건

## 결정

- D-040의 Java 25 + Spring Boot 4.1.2/MVC + PostgreSQL 18.6 + Gradle 9.8.2 유지
- Runtime language/framework/database 전환 배제
- CRUD persistence 범위는 ADR-0004에서 JPA로 결정
- 이 재검토는 비교 근거 보완에 그치며 운영 처리 용량이나 framework 성능 주장은 배제
- Kotlin은 명시된 사용자, 역량 목표와 제한된 pilot 결과가 있을 때 검토
- Quarkus/reactive는 승인 workload에서 startup, memory, tail latency 요구가 생기면 같은 조건으로 시험
- Database/build 변경은 승인된 benchmark 또는 호환성 필요가 있을 때 검토
- Stack 또는 지원 기간이 바뀌면 새 ADR 작성. D-040/ADR-0001의 과거 기록은 소급 수정하지 않음

## 참고 자료

[REF-059~086](../../00-governance/reference-register.md)에서 버전 지원 정보, 실무자 migration/benchmark 사례, 출처 편향, ATLAS 적용 범위를 구분합니다.
