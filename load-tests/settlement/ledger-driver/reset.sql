-- 셀 사이 정리: 셀이 넣은 환불 분개·항목을 지우고 마감 행을 다시 접는다(원장 크기를 시드 상태로 되돌린다).
-- V7 추가 전용 트리거를 이 트랜잭션에서만 끈다(시드·정리 모두 슈퍼유저 세션).
-- 칸마다 꼬리가 시드 상태(1,200행)에서 시작하게 하려는 것이고, 결과를 바꾸지 않는다.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL session_replication_role = replica;
DELETE FROM settlement_entry
 WHERE journal_id IN (SELECT journal_id FROM settlement_journal WHERE source_refund_id IS NOT NULL);
DELETE FROM settlement_journal WHERE source_refund_id IS NOT NULL;
COMMIT;

SELECT driver_fold_checkpoint(:'target'::uuid);
SELECT 'refund_journals_left' AS check_name,
       (SELECT count(*) FROM settlement_journal WHERE source_refund_id IS NOT NULL) AS rows,
       (SELECT count(*) FROM settlement_entry e JOIN settlement_journal j USING (journal_id)
         WHERE j.source_refund_id IS NOT NULL) AS entries;
