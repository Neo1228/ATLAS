# EXP-241: Flyway rollback 뒤 같은 jar 재적용

## 질문

- `scripts/db/rollback/*.sql`이 `flyway_schema_history`에서 버전 행을 지운 뒤, 더 높은 버전이 적용된 DB에서 같은 jar가 기동만으로 그 migration을 다시 적용하는지

## 변경

- 운영 `application.yml`의 `spring.flyway.out-of-order`를 `true`로 설정
- `FlywayRollbackReapplyIntegrationTest`는 빈 PostgreSQL container에 전체 migration을 적용하고 V41 rollback 스크립트를 실행한 뒤 같은 설정의 `Flyway.migrate()`를 다시 호출
  - rollback 뒤 version 41 행 0건, `settlement_entry_event` 표 부재 확인
  - 재호출 뒤 version 41 성공 행 1건, 표 존재 확인
- 변경 전 `false` 설정에서는 같은 재호출이 `Detected resolved migration not applied to database: 41`로 실패([EXP-240](EXP-240-default-event-path-and-last-faults.md))

## 결과

- `./gradlew :Atlas-application:test --tests '*FlywayRollbackReapplyIntegrationTest'` 통과(18초)
- `spring.flyway.out-of-order=true`에서 V42 이후 적용 DB에 V41 재적용 확인
- 이전 release jar 기동은 미실행

## 한계

- 빈 DB 전체 migration과 V41 한 건만 확인, V7, V10, V11, V39, V40 rollback 재적용 시험 0건. [EXP-188 H6d](EXP-188-online-migration-lock-safety.md)가 `outOfOrder=true`로 5개 재적용 관찰
- `out-of-order=true`는 낮은 버전 migration의 늦은 추가를 막지 못함, CI migration 순번 검사와 배포 순서로 보완
