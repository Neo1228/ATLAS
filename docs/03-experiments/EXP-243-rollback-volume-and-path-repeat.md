# EXP-243: 10만 원장 항목 rollback과 기본 경로 반복

## 질문

- 10만 원장 항목이 있는 DB에서도 rollback 6종과 재적용이 행을 보존하는가
- 환불 Kafka 경로 기본값 전환 뒤 같은 기본 경로 run을 반복해도 같은 검증이 통과하는가

## 변경

- `FlywayRollbackReapplyIntegrationTest`에 `rollbackReapplyKeepsManyLedgerRows` 추가: `seller` 1행과 `settlement_journal` 50,000행, `settlement_entry` 100,000행을 시드한 뒤 rollback 6종과 재적용 실행
- 시드는 `session_replication_role`이 아니라 소유 계정 `ALTER TABLE ... DISABLE TRIGGER USER`로 넣고 시드 뒤 다시 켬. 시험은 원장 행 수 유지, `settlement_entry_event` 표 존재, 이력 성공 6건을 확인

## 결과

- 통합 시험 통과(`./gradlew :Atlas-application:checkstyleTest :Atlas-application:test --tests '*FlywayRollbackReapplyIntegrationTest'`, 7초, 빌드 단계 포함):
  - `rollbackReapplyKeepsManyLedgerRows` 1.102초, `everyRollbackScriptIsReappliedOnSameApplicationSettings` 1.517초
  - 시드 뒤 `settlement_entry` 100,000행과 기존 행이 유지, rollback 6종과 재적용 뒤에도 행 수 동일, 이력 성공 6건
- 기본 경로 반복 run 결과: 아래 표 참조

| run | 시작 load1 | 검증 | 비고 |
|---|---|---|---|
| `default-path-repeat` 2026-12-19 00:49 | 8.53 | 9/9 통과 | 주문 4건, 환불 2건, outbox 2행 `DONE`, PENDING과 FAILED 행 0, Sandbox와 DB 중복 0, run 85.60초 |

## 한계

- 시드는 10만 항목 1규모, 100만 항목 시험은 [EXP-244](EXP-244-kafka-kill-and-million-rows.md)에서 환경 변수 실행, 인덱스 팽창은 실행 0건
- 시험 기간은 Testcontainers PostgreSQL 1대와 통합 시험 비용만 포함, 운영 DB와 다른 스토리지
- 기본 경로 반복 run은 1회 추가, 표본 수 통계 주장 0건
