-- V40(환불 합계 상한 지연 제약 트리거와 합계 함수)의 되돌리기. Flyway 커뮤니티판에는 자동 undo가 없다.
-- 소유 계정으로 한 트랜잭션에서 실행한다. 데이터는 건드리지 않고 트리거와 함수만 지운다.
--
--   psql -v ON_ERROR_STOP=1 -1 -f scripts/db/rollback/V40__undo_payment_refund_cap_guard.sql
--
-- 앱 코드와 ledger-audit.sql 은 이 함수에 의존하지 않으므로(같은 정의를 따로 갖는다) 앱 이미지와 무관하게 실행할 수 있다.
-- 마지막 줄은 이력에서 V40 행을 지워 같은 이미지가 다시 V40를 적용하게 한다. 앱을 V40 이전 이미지로 되돌릴 때는 이 줄이
-- 필요 없다(Flyway 는 이미 적용된 더 높은 버전을 무시한다).

DROP TRIGGER IF EXISTS payment_provider_adjustment_status_within_capture ON payment_provider_adjustment;
DROP TRIGGER IF EXISTS payment_provider_adjustment_insert_within_capture ON payment_provider_adjustment;
DROP TRIGGER IF EXISTS payment_refund_operation_within_capture ON payment_refund_operation;
DROP FUNCTION IF EXISTS assert_payment_refund_within_capture();
DROP FUNCTION IF EXISTS payment_attempt_refunded(uuid);

DELETE FROM flyway_schema_history WHERE version = '40';
