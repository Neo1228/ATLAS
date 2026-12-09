-- EXP-178: 환불 표의 두 읽기 경로가 표 크기에 비례해 읽던 것을 부분 인덱스로 끊는다.
-- 인덱스만 추가한다. 열·제약·행의 의미와 질의 결과는 그대로이고, 이전 코드는 이 인덱스를 몰라도 동작한다.
-- 롤백: scripts/db/rollback/V39__undo_refund_sweep_partial_indexes.sql(DROP INDEX IF EXISTS 두 문장).
-- 일반 CREATE INDEX는 만드는 동안 그 표의 쓰기를 막는다. 두 인덱스는 부분 인덱스라 표 전체를 한 번 읽는 시간만 든다
-- (EXP-178: 환불 약 198,000건 표에서 CREATE INDEX CONCURRENTLY 인덱스당 0.2초). 큰 운영 DB에서는 배포 전에 같은 이름·같은
-- 정의로 CREATE INDEX CONCURRENTLY를 먼저 실행해 두면 아래 문장이 건너뛴다(IF NOT EXISTS). 실패해 INVALID로 남은
-- 인덱스는 DROP INDEX CONCURRENTLY 후 다시 만든다(확인: SELECT indexrelid::regclass FROM pg_index WHERE NOT indisvalid).

-- PaymentRefundRepository.listPendingForProviderReconciliation: refund_state가 PENDING·UNKNOWN인 행만 읽는 문장이
-- 이 상태를 위한 인덱스가 없어 refund_operation_id 순서로 표 전체를 훑었다. 대기·불명 행은 소수라 인덱스가 매우 작다.
CREATE INDEX IF NOT EXISTS payment_refund_operation_pending_idx
    ON payment_refund_operation (refund_operation_id)
    WHERE refund_state IN ('PENDING', 'UNKNOWN');

-- OrderRefundRepository.countClaimRejectedByPaymentStatus·oldestClaimRejectedPendingAt: metrics 게이지가 scrape마다
-- claim-rejected 환불만 세는데 key 접두사 조건을 받는 인덱스가 없어 상태 인덱스를 따라간 뒤 표에서 걸렀다.
-- 문장의 LIKE 'claim-rejected:%' 상수가 조건과 같아야 planner가 이 인덱스를 고른다.
CREATE INDEX IF NOT EXISTS order_refund_request_claim_rejected_idx
    ON order_refund_request (payment_refund_status, created_at)
    WHERE idempotency_key LIKE 'claim-rejected:%';
