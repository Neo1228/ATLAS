# ADR-0004: JPA CRUD와 PostgreSQL 특화 SQL 경계

- 상태: ✓ 확정
- 관련 결정: [D-048](../../00-governance/decision-log.md)
- 상위 결정: [ADR-0003](ADR-0003-gradle-module-boundaries.md), [ADR-0002](ADR-0002-runtime-technology-review.md)

## 배경

초기 persistence는 모든 CRUD와 동시성 SQL을 `JdbcTemplate`로 구현. 계층 경계는 분명했지만 단순 CRUD에도 SQL과 row mapping을 반복. 사용자는 다섯 도메인의 기본 CRUD에는 JPA를 사용하고, 동시성 이점을 잃는 구간에는 명시 SQL을 유지하기로 결정

## 결정

- 일반 CRUD는 각 모듈의 JPA entity와 Spring Data `JpaRepository` 담당
- Entity는 `.persistence.entity`, repository는 module-private `.repository` 배치
- 별도 mapper, generic base, custom ORM 미추가
- DB schema는 `atlas-application`의 Flyway migration 단독 소유
- Hibernate는 `ddl-auto=validate` 사용, schema 자동 생성·변경 금지
- Entity 간 module relation 대신 ID 저장, 모듈 간 연동은 공개 `.service` contract와 `.dto`로 연결
- PostgreSQL lock, atomic update, sequence allocation 필요 경로만 module-private `.repository` 대상
- 해당 경로는 `JdbcTemplate` 또는 JPA native query 사용
- CRUD SQL 반복 구현 배제
- Service implementation이 transaction과 scheduled workflow 소유
- Payment provider 호출은 transaction 밖 실행

## 결과와 한계

- CRUD SQL과 수동 row mapping 감소, JPA entity/repository를 도메인 소유 package 내 배치
- ORM dependency와 entity mapping 비용 추가
- JPA 적용 자체는 성능 개선 증거 미해당
- PostgreSQL 전용 동시성 SQL은 database-specific
- Transaction/lock 경계를 바꾸는 batch 최적화는 측정 근거와 별도 결정 전 미추가
- PostgreSQL/Testcontainers 통합 테스트에서 `ddl-auto=validate` 및 현재 JPA mapping 검증 통과
- 위 통과는 local schema 검증, production database, isolation, operation/performance 보장 미해당

## 판단 근거

- Spring Data JPA, [Defining Repository Interfaces](https://docs.spring.io/spring-data/jpa/reference/repositories/definition.html): typed repository가 CRUD 기능을 제공하는 공식 계약 (REF-097)
- Spring Framework, [JDBC access styles](https://docs.spring.io/spring-framework/reference/data-access/jdbc/choose-style.html): select JDBC APIs by query complexity
- PostgreSQL [locking](https://www.postgresql.org/docs/18/explicit-locking.html) and [isolation](https://www.postgresql.org/docs/18/transaction-iso.html): source for locking and transaction semantics (REF-056/057/073)
- 少个分号, [Architecture tests](https://shaogefenhao.com/posts/architecture/arch-unit.html): 계층과 business module 경계를 구분하는 개인 경험 (REF-095)
- 위 개인 경험은 모든 package 층 도입 근거로 일반화 배제
