# ADR-0105: 감사·이벤트 테이블 추가 전용 가드

- 상태: Accepted(사용자 승인 전 에이전트 제안; 승인 여부는 확인하지 못함)
- 날짜: 2026-11-28
- 관련 결정: [ADR-0100](ADR-0100-settlement-ledger-guards.md)(원장 V7 가드, 런타임 역할 분리), [ADR-0102](ADR-0102-account-notification-outbox-and-audit-stream.md)(통합 감사 로그, 원본 가드 후속)
- 관련 결정: [ADR-0014](ADR-0014-seller-inventory-capacity-adjustment.md), INV-006(재고 조정 감사), [ADR-0067](ADR-0067-event-log-kafka-relay.md)(예약 이벤트 로그)
- 관련 결정: [ADR-0032](ADR-0032-paypal-webhook-retry-queue.md)(웹훅 시도 이력), D-184
- 근거: [EXP-116](../../03-experiments/EXP-116-audit-table-append-only-guards.md), 이슈 [#720](https://github.com/Neo1228/ATLAS/issues/720)

## 문제

- 대상: 요구사항과 ADR이 추가 전용이라고 적은 감사, 이벤트 테이블 16개
- 무가드 6개: DB의 UPDATE, DELETE, TRUNCATE 차단 0건(EXP-116 조사 표)
- 부분 가드 2개: 행 가드만 있고 TRUNCATE 차단 0건
- 흔적: 결함이나 수동 SQL의 감사 행 수정, 삭제 뒤 남는 기록 0건
- 문서 불일치: "append-only"로 적은 `paypal_webhook_retry_attempt_history`에 운영 코드의 종결 UPDATE 4건

## 결정

1. **사용처 0건 테이블은 V7과 같은 트리거로 차단**(마이그레이션 V11, 기본 켜짐)
   - 범위: 운영 코드의 UPDATE, DELETE, TRUNCATE, upsert 사용처 0건인 테이블
   - 트리거: 행 단위 `BEFORE UPDATE OR DELETE`, 문장 단위 `BEFORE TRUNCATE`
   - 거절: SQLSTATE `P0001`
   - 새 가드: `inventory_capacity_adjustment`, `account_suspension_action`, `payment_recovery_operator_action`
   - 새 가드: `seller_payout_profile_action`, `settlement_payout_operator_action`, `order_inventory_event`
   - 함수: `reject_append_only_mutation()` 하나를 함께 사용, 메시지 `<테이블>_is_append-only`
   - TRUNCATE만 추가: `inventory_transfer`, `paypal_webhook_retry_operator_audit`(V1 행 가드 함수 재사용, 메시지 그대로)
2. **사용처가 있는 테이블은 가드 대신 문서 수정**
   - `paypal_webhook_retry_attempt_history`: "한 번 종결되는 이력"(`CLAIMED` → 종결 전이만 허용)
   - V1 트리거가 그 전이만 허용
   - 기록: ADR-0032에 명시, D-116 소급 수정 0건
3. **런타임 역할 회수 목록을 추가 전용 테이블 전부로 확대**
   - `scripts/db/runtime-role.sql`의 `REVOKE UPDATE, DELETE` 대상: 원장 3개 + 감사, 이벤트 12개
   - 12개: 위 8개 + 빠져 있던 `domain_audit_event`, `paypal_balance_report_run`
   - 12개: `_row`, `_disposition`
   - 역할 분리: ADR-0100대로 옵트인
4. **테이블 비우기 경로는 하나로 통일**
   - `LedgerTestReset` → `AppendOnlyTestReset` 이름 변경
   - 정리 DELETE 6건을 그리로 이전
   - 방식: 한 연결의 `session_replication_role = replica`, 운영 코드 사용 0건

- 기본값 규칙: 가드는 운영 코드가 쓰지 않는 문장만 거절, 기본 켜짐이 서비스 흐름 변경 0건
- 비용: INSERT 경로, 아래 근거와 같은 수치

## 근거 (EXP-116, 단일 호스트, PostgreSQL 18.6)

| 측정 | 값 |
|---|---|
| 운영 변경 사용처(H1) | 가드 대상 8개 테이블 4종 문장 0건 |
| 거절(H2) | 슈퍼유저 연결 24문장 모두 `P0001` |
| INSERT 비용(H4, H5) | 깨끗한 쌍 5~6개, 네 칸 모두 V7 임계 안 |
| 첫 측정 시도 | 48 run 모두 오염, 판정 제외 |
| 변이(H6) | 4개 모두 시험 검출 |
| 기존 시험 | 정리 DELETE 6건 이전, 전체 결과 EXP-116 H3 |

- H1: `paypal_webhook_retry_attempt_history`만 UPDATE 4건, 모두 종결
- H1: JPA 엔터티 0개, 대상 테이블로 향하는 CASCADE 외래 키 0개
- H2: 8개 × UPDATE, DELETE, TRUNCATE 전부 거절, 행 수 그대로
- H2: V11 없이 돌린 같은 시험은 2개 중 2개 실패
- H4: `order_inventory_event` p50 c = 1 -0.6%(-0.001 ms), c = 8 +1.1%(+0.004 ms)
- H4: 재고 조정 CTE c = 1 -1.0%(-0.002 ms), c = 8 -7.8%(-0.038 ms)
- 임계: 네 칸 모두 V7 임계(≤ 25%, ≤ 0.3 ms) 안, 행과 TRUNCATE 트리거는 INSERT 미발동
- 첫 측정: 48 run 모두 `load1` 12.56~25.31 오염, 다른 에이전트 부하와 겹침
- 변이 H6: 행 트리거 삭제, TRUNCATE 트리거 삭제, 역할 회수 목록 삭제, 롤백 `DROP` 삭제 → 4개 모두 시험 검출
- 기존 시험: 정리 DELETE 6건을 `AppendOnlyTestReset`으로 이전, 전체 검사 결과 EXP-116 H3

## 대안과 기각 사유

- 아무것도 하지 않음: 기각, 문서와 DB가 어긋난 채 감사 행 변경 흔적 0건
- 런타임 역할 권한 회수만: 단독 기각
  - 이유: 옵트인이라 역할 분리 미적용 배포는 보호 0건, 소유 계정과 수동 SQL 차단 0건
  - 채택 형태: 트리거와 병행(ADR-0100과 같은 짝)
- 문서의 "append-only"만 삭제: 사용처 1개에만 채택
  - 이유: 사용처 0건 테이블은 INSERT 비용 차이가 V7 임계 안(H4, H5)이라 미차단 근거 0건
- 테이블마다 전용 함수(V1, V7, V9식): 기각
  - 이유: 메시지만 다른 같은 함수 증가
  - 채택 형태: `TG_TABLE_NAME`으로 메시지를 만드는 함수 하나로 통일, 기존 함수는 적용된 마이그레이션이라 미수정
- 감사 원본을 통합 로그(`domain_audit_event`)로 대체: 범위 밖
  - 이유: 원본은 사유 원문과 멱등 키 보유, 로그는 일부러 제외, 원본 보호 근거 유지

## 롤백

- V11: `scripts/db/rollback/V11__undo_audit_append_only_guards.sql`을 소유 계정으로 한 트랜잭션 실행
  - 삭제 범위: V11 트리거 14개와 함수 1개
  - 보존: V1 행 가드와 데이터
  - 마지막 줄: `flyway_schema_history`의 V11 행 삭제
  - 확인 시험: `documentedRollbackScriptRemovesOnlyTheV11Guards`
- 역할 회수: 되돌릴 필요 0건(앱의 UPDATE, DELETE 0건)
  - 되돌리기: 소유 계정으로 해당 테이블에 `GRANT UPDATE, DELETE ... TO atlas_runtime`
- 감사 행 정정: 소유 계정의 break-glass(한 트랜잭션에서 `DISABLE TRIGGER`, 수정, `ENABLE TRIGGER` 순서)
  - 절차 문서: 운영 가이드의 "감사, 이벤트 테이블 추가 전용 가드" 절

## 재검토 조건

| 대상 | 조건 |
|---|---|
| 새 사용처 | 가드 테이블에 UPDATE, DELETE 사용처 발생 시 |
| 이벤트 로그 보관 | `order_inventory_event` 보관 정리를 DELETE로 해야 할 때 |
| 비용 | INSERT p50이 25% 또는 0.3 ms 초과 증가 시 |
| 역할 분리 | ADR-0100 재검토 조건과 동일 |

- 새 사용처: 감사 행 정정 API 같은 사용처가 생기면 V1 시도 이력처럼 허용 전이만 여는 트리거로 바꾸는 결정을 새로 수립
- 이벤트 로그 보관: ADR-0067 재검토 조건 2
  - break-glass 대신 보관 경로를 함께 결정: 파티션 분리, 삭제, 보관 기간 밖 행만 허용하는 트리거
  - 파티션 분리와 삭제는 행과 TRUNCATE 트리거 미발동
- 비용: 운영에서 `order_inventory_event` 또는 재고 조정 INSERT p50이 가드 없는 때보다 25% 또는 0.3 ms 넘게 늘면 해당 테이블 트리거 제거 + 역할 회수만 유지
- 역할 분리: ADR-0100의 역할 분리 재검토 조건과 동일
