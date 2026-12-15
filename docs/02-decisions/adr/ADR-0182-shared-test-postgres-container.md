# ADR-0182: 테스트 PostgreSQL 컨테이너 공유와 템플릿 DB

- 상태: 채택
- 날짜: 2026-12-15
- 관련: [#1297](https://github.com/Neo1228/ATLAS/issues/1297), [ADR-0176](ADR-0176-spring-resource-and-code-structure-cleanup.md), [ADR-0070](ADR-0070-parallel-backend-ci.md), [EXP-199](../../03-experiments/EXP-199-spring-resource-optimization.md), [EXP-203](../../03-experiments/EXP-203-shared-test-postgres-container.md)
- 관련 결정: [D-275](../00-governance/decision-log.md)
- 관련 자료: [reference-register](../../00-governance/reference-register.md) REF-151, REF-152, REF-153

## 문제

- `Atlas-application` 통합 테스트 119개 클래스가 PostgreSQL Testcontainers를 클래스마다 새로 띄움
- Spring 컨텍스트 캐시 키에 각 클래스의 `@DynamicPropertySource`와 JDBC URL이 들어가 URL이 달라 클래스 간 컨텍스트 재사용 0건
- `ContainerBoundContextCloser`가 클래스 종료마다 컨텍스트를 닫아도 다음 클래스는 새 컨테이너와 새 database, Flyway 59개 migration을 다시 준비
- 전체 `clean check`가 9분 35초, CI shard 4개가 각각 2 fork로 같은 준비 비용을 반복

## 결정

1. **JVM 단위 PostgreSQL 컨테이너 공유**
   - `SharedPostgresContainer`가 테스트 JVM에서 Docker PostgreSQL 컨테이너 하나를 처음 한 번만 시작
   - 테스트 클래스마다 고유 database를 `CREATE DATABASE ... TEMPLATE atlas_test_template`로 만들어 schema와 데이터 격리 유지
   - 기본 사용자 `test`, `.withUsername("atlas")` 테스트용 `atlas` superuser 역할을 공유 컨테이너 시작 때 준비
   - 클래스 종료 시 공유 컨테이너는 중지하지 않고 JVM 종료 훅에서 정리
2. **migration 템플릿 DB**
   - 공유 컨테이너 시작 때 `atlas_test_template` database에 `classpath:db/migration` Flyway migration을 한 번 실행
   - 각 테스트 database는 이 템플릿을 복제하므로 Spring Boot Flyway는 schema 최신 여부만 검증하고 59개 migration 재실행 0건
   - Flyway를 직접 실행해 빈 DB가 필요한 `FlywayConcurrentMigrationIntegrationTest`는 `createEmpty()`로 빈 database 사용
3. **특수 테스트 4개는 전용 컨테이너 유지**
   - `ProductSearchRelevanceIntegrationTest`: URL path `/atlas` 교체와 `template0` database clone으로 collation 비교
   - `HotTableReadPathIntegrationTest`: `shared_preload_libraries=pg_stat_statements` 컨테이너 명령 적용 대상
   - `SettlementLedgerRoleSeparationIntegrationTest`: role SQL 파일 복사와 Flyway owner 별도 연결
   - `SettlementToxiproxyCommitBoundaryIntegrationTest`: Toxiproxy network alias와 별도 DB/계정
4. **시각 경계 시험 고정**
   - `SettlementEntryEventServiceImpl`에 `Clock` 생성자 overload를 추가하고 기본 생성자는 `Clock.systemUTC()` 유지
   - `SettlementEntryEventIntegrationTest`의 coverage audit 시험이 같은 millisecond의 UUIDv7 경계 때문에 0으로 보이던 flaky 조건을 고정 `Clock`으로 제거

## 외부 근거

- REF-151 PostgreSQL `CREATE DATABASE`: `TEMPLATE name`으로 다른 database를 복제 가능, 복제 중 template database에 다른 세션이 연결되어 있으면 실패하며 새 연결을 잠근다고 명시
- REF-152 Spring TestContext Context Caching: 컨텍스트 캐시 키에 `@DynamicPropertySource` 같은 context customizer가 포함되고, forked process는 static cache를 비운다고 명시
- REF-153 Testcontainers Manual container lifecycle control: 여러 테스트 클래스가 공유하는 singleton container는 extension이 지원하지 않고 static 초기화 패턴으로 직접 구현한다고 명시
- 위 문서는 공식 동작 근거이며 ATLAS 8개 테스트 표본과 전체 check 시간의 측정 대체 0건

## 대안과 trade-off

- **database 하나를 모든 클래스가 공유하고 테이블을 정리**: 일부 시험은 `public` schema를 drop한 뒤 다시 만들고 runtime role·extension 상태를 바꿔 격리 누수 위험이 커서 기각
- **컨테이너 URL을 같게 하고 Spring 컨텍스트 캐시를 공유**: 컨텍스트별 DataSource와 스케줄러가 같은 DB를 동시에 쓰고 시험 종료 뒤 데이터·schema를 원상복구하는 비용이 커서 기각
- **Testcontainers reuse 기능을 켜기**: 실행 간 컨테이너 상태가 남아 CI 재현성과 격리 위험으로 기각
- **클래스마다 컨테이너만 유지**: 컨테이너 시작 비용은 줄지만 Flyway 59개 migration이 SpringBootTest마다 반복되어 기각; 템플릿 DB로 함께 감소
- **공식 singleton base class 상속**: 119개 테스트의 상속 구조를 바꿔야 해서 필드 타입 교체만으로 적용되는 subclass 방식을 결정; 공유 컨테이너 수명과 database 생성은 테스트 지원 클래스가 소유

## 결과

- 115개 테스트 클래스가 `SharedPostgresContainer`로 전환, 4개 특수 클래스만 전용 PostgreSQL 컨테이너 유지
- 전체 테스트 실행에서 PostgreSQL 컨테이너 수: 이전 클래스마다 1개, 이후 CI 4 shard×2 fork 기준 최대 8개와 전용 4개
- 8개 통합 테스트 표본(같은 조건 main 비교): 실제 시간 31.81초 → 26.89초(-15.5%), PostgreSQL 컨테이너 시작 8건 → 2건(2 forks), Grafana 실제 캡처 2장
- 전체 `./gradlew clean check`: BUILD SUCCESSFUL in 8m 20s, EXP-203와 PR 기록
- DB schema, HTTP API, 운영 의존성, Gradle 의존성 변경 0건

## 검증

- 8개 대표 클래스 표본 실행과 전체 `./gradlew clean check` 통과
- `FlywayConcurrentMigrationIntegrationTest`는 빈 DB에서 전체 migration을 실행하고 통과
- `SettlementEntryEventIntegrationTest`를 고정 `Clock`으로 반복 실행 통과
- PR 본문과 EXP-203에 실제 Grafana 캡처와 sha256 기록

## 한계

- 공유 PostgreSQL 컨테이너가 같은 JVM 안 테스트 클래스의 공통 장애점; Docker daemon 장애 시 같은 JVM의 남은 시험도 실패
- 테스트 database는 클래스 종료 때 DROP하지 않고 JVM 종료 때 컨테이너와 함께 정리되어 한 fork 안에서 database 이름과 빈 disk 할당이 누적
- 템플릿 migration은 테스트 classpath의 현재 migration 스크립트를 사용하므로 migration 자체를 검증하는 특수 클래스는 빈 DB를 써야 함
- future JUnit 동시 실행을 켜면 `ROLES`·database 이름 생성은 thread-safe하지만 Spring 컨텍스트와 스케줄러 격리는 별도 검증 대상
