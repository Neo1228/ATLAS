-- V41(원장 항목 이벤트 outbox)의 되돌리기. Flyway 커뮤니티판에는 자동 undo가 없다.
-- 소유 계정으로 한 트랜잭션에서 실행한다. 원장 항목은 건드리지 않고 트리거, 함수 2개, 이벤트 표 2개만 지운다.
--
--   psql -v ON_ERROR_STOP=1 -1 -f scripts/db/rollback/V41__undo_settlement_entry_event_outbox.sql
--
-- relay(atlas.settlement.entry-event-relay.enabled)를 먼저 끈 뒤 실행한다. 투영 DB는 원장에서 다시 만들 수 있는 파생
-- 데이터라 이 스크립트가 건드리지 않는다. 마지막 줄은 같은 이미지가 다시 V41를 적용하게 한다.
-- 운영 application.yml 은 `spring.flyway.out-of-order=true`이므로 V42 이후가 적용된 DB에서도 기동 시
-- V41이 다시 적용된다(EXP-240, EXP-241).

DROP TRIGGER IF EXISTS settlement_entry_event_capture ON settlement_entry;
DROP FUNCTION IF EXISTS record_settlement_entry_event();
DROP TABLE IF EXISTS settlement_entry_event_cursor;
DROP TABLE IF EXISTS settlement_entry_event;
DROP FUNCTION IF EXISTS reject_settlement_entry_event_mutation();

DELETE FROM flyway_schema_history WHERE version = '41';
