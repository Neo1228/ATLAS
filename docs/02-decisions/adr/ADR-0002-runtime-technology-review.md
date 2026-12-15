# ADR-0002: 기술 선택과 공통 처리 재검토

- 상태: ✓ 사용자 승인 stack 유지. migration, 운영 승인은 별도 ([D-040](../../00-governance/decision-log.md))
- 날짜: 2026-11-02
- 담당: 프로젝트 책임자
- 관련 기준: [FR-001/002/003, NFR-001/002](../../01-requirements/requirements-index.md), [Q-005/Q-007/Q-008/Q-009](../../01-requirements/requirements-index.md#assumptions-and-open-questions)
- 추적: [Issue #68 stack 승인](https://github.com/Neo1228/ATLAS/issues/68#issuecomment-6566855773), [기술 선택 근거](https://github.com/Neo1228/ATLAS/issues/68#issuecomment-6566950387), [Issue #78 재검토](https://github.com/Neo1228/ATLAS/issues/78)

## 배경

- D-040에는 버전과 현재 stack만 기록
- 비교 대상: Java/Kotlin, Spring MVC/reactive, PostgreSQL/MySQL, Gradle/Maven
- 비교 근거 위치: Issue #68과 참고자료
- 이 ADR은 이미 선택한 stack 유지 이유와 근거 한계 정리
- 지원 버전은 호환성 근거, 성능 우위 증거 미해당

## 판단 기준

- 검토 범위: JDK, runtime framework, database와 Gradle/build, persistence interface
- 현재 선택 버전은 [D-040](../../00-governance/decision-log.md), [Q-009](../../01-requirements/requirements-index.md)에 기록
- 호환성과 지원 기간은 기술 선택 근거, 성능 우위 증거 미해당
- 직접 측정하지 않은 처리량, build 시간 주장 배제
- 기존 library, API도 비교 대상
- 요구 기능, 호환성, 보안, 라이선스 충족 성숙 library는 직접 구현보다 우선

## 근거와 대안

| 선택 | 판단 | 근거, 한계 |
|---|---|---|
| Java 25 LTS | Java 유지, Kotlin은 pilot 재검토 | Boot Kotlin 지원은 plugin 필요 |
| Spring Boot 4.1.2 + MVC | MVC 유지, 대안은 조건부 비교 | 지원 정보 확인, 실측 0건 |
| PostgreSQL 18.6 | PostgreSQL 유지 | 버전 지원 정책 확인, 비교 `설계상 제외` |
| Gradle Wrapper 9.8.2 | Gradle 유지 | 두 도구 모두 Boot 4.1.2 지원 |
| JPA CRUD + 전용 SQL | CRUD는 JPA, lock·atomic SQL은 JDBC | 성능 우위 실측 0건 |
| PostgreSQL 통합 test | Testcontainers 사용 | 운영 환경 검증 미해당 |

- **Java:** 사용자 선택, 전체 source/test Java. Java 25 전용 문법 요구 0건
- **Kotlin:** nullability와 간결한 문법 장점. stdlib/reflection, Spring `all-open`, Jackson module, 혼합 언어 규칙 추가
- **Kotlin 재검토:** 새 기능 요구 시 제한된 pilot
- **Java 근거:** Oracle 지원 기간은 vendor별 차이 (REF-059)
- **Spring Boot Kotlin 지원:** 추가 plugin/dependency 필요 (REF-076)
- **Java 비교 한계:** Android 전환, 도입 안내 자료는 backend 생산성, 결함률 비교 미해당 (REF-074/075)
- **Spring Boot:** Boot 3.5.16도 Java 25 지원. 현재 JDBC/JPA blocking I/O에는 MVC 사용
- **Quarkus:** cold-start, idle-memory 목표 발생 시 같은 workload 비교
- **WebFlux:** non-blocking 부하 확인 시 같은 workload 비교
- **Spring 근거:** 지원 정보 (REF-060/082/083)
- **Quarkus 한계:** 단일 embedded-ML service 비교는 재현 가능한 ATLAS benchmark 미해당 (REF-079)
- **Spring 실측 한계:** startup, memory, p99 실측 0건
- **PostgreSQL:** PostgreSQL 17.11, MySQL도 가능한 RDBMS
- **PostgreSQL 전제:** 현재 코드는 advisory/row lock, PostgreSQL 전용 migration/index 의미 사용
- **Redis 배제:** Redis만으로 예약 상태 관리 시 주문·원장과 원자 경계 분리
- **PostgreSQL 근거:** 버전 지원 정책 (REF-061)
- **PostgreSQL 비교 한계:** Shopify Redis→MySQL 사례는 자체 workload
- PostgreSQL 비교나 ATLAS 목표 미해당 (REF-070)
- ATLAS DB 성능 비교 `설계상 제외`
- **Gradle:** 사용자 선택, Wrapper와 SHA pin으로 버전 고정
- **Maven:** lifecycle, convention 예측성 장점
- **Gradle 장단점:** DSL, cache, 병렬화 유연성과 build-logic 복잡도 동시 고려. 기존 build 규모 작음, 속도 비교 0건
- **Gradle 근거:** 두 도구 모두 Boot 4.1.2 지원 (REF-060/062/086)
- **Gradle 비교 한계:** 비교 글은 통제 실험 미해당 (REF-078). 취향만으로 전환 배제
- **JPA:** 초기에는 모든 persistence를 SQL로 처리. 일반 CRUD JPA 적용은 후속 결정 ([ADR-0004](ADR-0004-jpa-and-sql-boundary.md))
- **SQL 유지:** PostgreSQL lock, atomic SQL은 JDBC/native query 유지. Flyway가 DDL 관리
- **JPA 근거:** Spring JDBC, JPA lock 자료 (REF-056/057/072/073/097). 성능 우위 실측 0건
- **통합 test:** Testcontainers로 실제 PostgreSQL 동작 확인
- **H2 배제:** H2/embedded DB는 `pg_advisory_xact_lock` 등 PostgreSQL 고유 동작 대체 불가
- **test 근거:** Testcontainers 및 PostgreSQL 문서 (REF-056/057/065). 운영 환경 검증 미해당

## 공통 처리 기준

- **HTTP 오류:** Spring `ProblemDetail` / RFC 9457 사용
- 표준 `type/title/status/detail`과 기계 판독용 `code` 반환
- `atlas-application`의 `GlobalExceptionHandler`가 module not-found/conflict, request validation/framework 오류, 예상하지 못한 500 담당
- 내부 500 상세는 client 미노출
- **오류 소유권:** 각 도메인은 reason code 보유 typed exception 하나 제공, `atlas-application`이 code를 HTTP 응답으로 변환
- `IllegalArgumentException`은 client 계약 미사용
- Controller별 `ResponseStatusException` mapping 금지
- **검증:** HTTP request 형식은 Jakarta Bean Validation
- Module service도 다른 caller를 위해 도메인 불변조건 검증
- Controller는 transport 경계, service는 domain 경계 담당
- **조회, 변경:** `AdmissionService.find()`는 저장된 상태만 조회
- GET/`OrderResponse` 조립 중 만료, 승격, DB 쓰기 금지
- 만료는 scheduler 또는 명시적 상태 변경에서 처리, sweep 전 응답은 마지막 commit 상태 가능성 (REF-080/081)
- **Transaction:** 불변조건에 필요한 짧은 transaction 사용
- `@Transactional`은 일반 module operation, `TransactionTemplate`은 Order/Inventory/Payment 흐름의 명시적 transaction block 사용
- 같은 datasource/manager와 기본 `REQUIRED` 전파에서는 모듈 JDBC 호출의 caller transaction 참여 가능성
- PSP 호출은 transaction 밖
- 원격 service 분리 후에도 같은 원자성 유지 가정 금지
- **시간, 스케줄:** root configuration에서 `Clock` 주입, test는 조정 가능한 clock 사용
- Scheduler는 각 모듈 `.service`에서 만료 담당
- **공유 package:** root에는 공통 예외 처리와 Clock 설정만 배치
- 공통 domain utility나 복수 구현체 부재로 `common` module 생성 보류
- **보안:** Authentication/Tenant 격리, metrics/tracing/alerts
- **운영:** backup/deployment/PSP 복구 미승인, 결정 전
- “보통 필요” 이유만으로 runtime dependency 추가 금지
- 승인된 기능과 운영 경계 확인

## 결정

- D-040의 Java 25 + Spring Boot 4.1.2/MVC + PostgreSQL 18.6 + Gradle 9.8.2 유지
- Runtime language/framework/database 전환 배제
- CRUD persistence 범위는 ADR-0004에서 JPA 결정
- 이 재검토는 비교 근거 보완, 운영 처리 용량이나 framework 성능 주장 배제
- Kotlin은 명시된 사용자, 역량 목표와 제한된 pilot 결과 발생 시 검토
- Quarkus/reactive는 승인 workload에서 startup, memory, tail latency 요구 발생 시 같은 조건 시험
- Database/build 변경은 승인된 benchmark 또는 호환성 요구 발생 시 검토
- Stack 또는 지원 기간 변경 시 새 ADR 작성
- D-040/ADR-0001의 과거 기록 소급 수정 배제

## 검증 상태

- 버전 지원 / 호환성: `가정`(REF-059~086 지원 정보, 실행 측정 없음)
- startup, memory, p99 실측: `설계상 제외`(대안 framework 비교 없음)
- PostgreSQL 성능 비교: `설계상 제외`(자체 workload benchmark 없음)
- JPA/SQL 성능 우위: `설계상 제외`(실측 0건)
- 운영 처리 용량: `설계상 제외`(이 재검토 주장 범위 밖)

## 참고 자료

[REF-059~086](../../00-governance/reference-register.md)에서 버전 지원 정보, 실무자 migration/benchmark 사례, 출처 편향, ATLAS 적용 범위 구분
