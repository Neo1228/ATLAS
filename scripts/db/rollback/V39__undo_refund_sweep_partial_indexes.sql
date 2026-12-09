-- V39(환불 sweep 부분 인덱스 두 개)의 되돌리기. Flyway 커뮤니티판에는 자동 undo가 없다.
-- 소유 계정으로 실행한다. 행·열은 건드리지 않고 V39가 만든 인덱스만 지운다. 이전 코드는 이 인덱스를 쓰지 않으므로
-- 앱을 먼저 되돌릴 필요가 없다(질의는 인덱스 없이도 같은 결과를 돌려주고 읽는 양만 늘어난다).
--
--   psql -v ON_ERROR_STOP=1 -1 -f scripts/db/rollback/V39__undo_refund_sweep_partial_indexes.sql
--
-- DROP INDEX는 그 표에 잠깐 ACCESS EXCLUSIVE 잠금을 건다. 쓰기가 많은 시간에는 이 파일 대신
-- DROP INDEX CONCURRENTLY IF EXISTS 두 문장을 트랜잭션 밖에서 실행한다.
-- 마지막 줄은 이력에서 V39 행을 지워 같은 이미지가 다시 V39를 적용하게 한다(V10 롤백과 같은 규칙).
-- 앱을 V39 이전 이미지로만 되돌릴 때는 이 줄이 필요 없다(Flyway는 이미 적용된 더 높은 버전을 무시한다).

DROP INDEX IF EXISTS payment_refund_operation_pending_idx;
DROP INDEX IF EXISTS order_refund_request_claim_rejected_idx;

DELETE FROM flyway_schema_history WHERE version = '39';
