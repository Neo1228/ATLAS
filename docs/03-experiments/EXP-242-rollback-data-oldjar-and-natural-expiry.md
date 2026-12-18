# EXP-242: rollback 데이터 보존과 이전 jar와 자연 만료

## 질문

- 데이터가 있는 DB에서 rollback 스크립트와 재적용을 거쳐도 원장과 주문 행이 보존되는가
- 이전 release jar(`b2525611`)가 V41 rollback 뒤 같은 DB에서 주문과 환불을 실제로 수렴시키는가
- campaign 주문 만료가 시각 이동 없이 PT10M checkout-window 뒤 sweep으로 수렴하는가

## 변경

- `FlywayRollbackReapplyIntegrationTest`에 시드 추가: `seller`, `buyer_checkout`, `purchase_order`, `settlement_journal`, `settlement_entry`, `settlement_seller_allocation` 행을 만든 뒤 V7, V10, V11, V39, V40, V41 rollback과 재적용 실행
- 하네스 `load-flow.mjs`에 `REDEPLOY_UNDO_SQL`(이전 jar 기동 전 SQL 실행)과 `ORDERPAY_EXPIRE_NATURAL=1`(시각 이동 없이 만료 대기)을 추가, 관찰 값에 `elapsedMs`와 `expiresAt` 추가
- `run-local.sh` 주석에 두 환경 변수 설명 추가

## 결과

- 통합 시험 통과(10초): rollback 뒤에도 `settlement_journal` 1행 유지, 재적용 뒤 `settlement_seller_allocation.recorded_at`이 `settlement_journal.recorded_at`과 일치
- `redeploy` run(실제 PayPal Sandbox, 검증 9/9):
  - 현재 jar가 만든 `flyway_schema_history` 최대 version/적용 건수 87/81
  - V41 undo 실행 뒤 이전 jar `b2525611`이 7,268 ms에 healthy, Flyway `outOfOrder mode is active`로 V41 재적용
  - 이전 jar에서 현재 jar가 만든 주문 환불 수렴, 새 주문 PAID 수렴, Sandbox와 DB 중복 0, PENDING/FAILED process 0
- `orderpay` 자연 만료 run(실제 PayPal Sandbox, 검증 11/11):
  - `ORDERPAY_EXPIRE_NATURAL=1`, 만료 시각 SQL 변경 0건
  - 만료 주문이 `EXPIRED`, ticket `EXPIRED`, 예약 `RELEASED`, `payment_attempt` `NOT_STARTED`로 수렴
  - 취소 주문 `CANCELLED`, capture와 환불과 Sandbox 주문 생성 0, capture 분개 0
  - run 시작 13:34:07, 종료 13:44:44, 자연 만료 관찰은 약 10분 구간

## 한계

- 시드 데이터는 통합 시험용 소량 행, [EXP-243](EXP-243-rollback-volume-and-path-repeat.md)에서 10만 원장 항목 시험 추가
- 자연 만료 run은 호스트 부하가 높아 `LOAD_WAIT_SECONDS=1`로 시작, 시작 시 load1은 7.98. 시간 값은 맥락용
- 이전 jar 주문과 환불 run은 1회 실행
- 하네스가 `elapsedMs`와 `expiresAt`을 관찰 값에 넣도록 고친 시점은 run 뒤, run 결과 파일에 두 필드 기록 0건
