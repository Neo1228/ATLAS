# EXP-241: Flyway rollback 뒤 같은 jar 재적용

## 질문

- `scripts/db/rollback/*.sql`이 `flyway_schema_history`에서 버전 행을 지운 뒤, 더 높은 버전이 적용된 DB에서 같은 jar가 기동만으로 그 migration을 다시 적용하는지

## 변경

- 운영 `application.yml`의 `spring.flyway.out-of-order`를 `true`로 설정
- `FlywayRollbackReapplyIntegrationTest`는 빈 PostgreSQL container에 전체 migration을 적용하고 V7, V10, V11, V39, V40, V41 rollback 스크립트를 모두 실행한 뒤 같은 설정의 `Flyway.migrate()`를 다시 호출
  - rollback 뒤 6개 version 행 0건, `settlement_entry_event` 표 부재 확인
  - 재호출 뒤 6개 version 성공 행이 version 순서대로 존재, 표 존재 확인
- 변경 전 `false` 설정에서는 같은 재호출이 `Detected resolved migration not applied to database: 41`로 실패([EXP-240](EXP-240-default-event-path-and-last-faults.md))

## 결과

- `./gradlew :Atlas-application:test --tests '*FlywayRollbackReapplyIntegrationTest'` 통과(19초)
- `spring.flyway.out-of-order=true`에서 V42 이후 적용 DB에 6개 낮은 version 재적용 확인
- 이전 release jar `b2525611`(V86까지 포함)를 새 PostgreSQL 18.6 DB에서 기동(V86까지 적용, readiness UP), V41 undo 실행(version 41 행 0건), `SPRING_FLYWAY_OUT_OF_ORDER=true`로 같은 jar 재기동
  - 로그 `Migrating schema "public" to version "41 - settlement entry event outbox" [out of order]`, 7.5초 뒤 기동, readiness UP
  - `flyway_schema_history` version 41 행 1건과 success true, `settlement_entry_event` 표 생성 확인

## 한계

- rollback 재적용 시험은 빈 DB 전체 migration과 6개 rollback 스크립트만 확인. 실제 운영 데이터가 든 DB의 재적용 시험 0건
- 앞선 시험은 18초에 V41 1건만 확인했고, [EXP-188 H6d](EXP-188-online-migration-lock-safety.md)가 `outOfOrder=true`에서 5개 재적용을 관찰
- 이전 release jar 시험은 readiness와 Flyway 상태만 확인했고, 실제 주문과 환불 흐름은 [EXP-242](EXP-242-rollback-data-oldjar-and-natural-expiry.md)에서 확인
- `out-of-order=true`는 낮은 버전 migration의 늦은 추가 자동 차단 0건. CI `scripts/db/migration-lint.py`의 `version-order`와 `version-collision`이 새 낮은 번호와 열린 PR 번호 충돌을 거부하고 배포 순서로 보완
