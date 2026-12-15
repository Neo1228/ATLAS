-- PayPal 에 생성 요청을 보내기 직전 시각(ADR-0118 결정 7, 이슈 #787).
-- worker 는 createBatch 를 부르기 전에 이 값을 커밋한다. 그래서 값이 비어 있으면 PayPal 은 이 sender_batch_id 를
-- 본 적이 없고 30일 중복 창도 시작되지 않았다. 지급 상태(APPROVED)만으로는 이것을 알 수 없다. 나이 한도 검토 직전의
-- 취소 fence(beginDispatch)가 송금 없이 지급을 DISPATCHING 으로 옮기고, 그 뒤 NEEDS_REVIEW 가 되면 송금했던 행과
-- 구별되지 않는다. worker 는 이 값으로 넘기기 전 한도(max-hold-age, 승인 때 고정한 환율 스냅샷의 나이)와 넘겼을 수
-- 있는 행의 한도(max-unknown-age, sender_batch_id 창)를 고르고, 운영자 requeue 는 어느 한도로 거절하는지 고른다.
ALTER TABLE settlement_payout_dispatch_outbox ADD COLUMN provider_handoff_at timestamp with time zone;

-- 기존 행: 넘긴 적이 없다고 증명되는 행만 비워 두고 나머지는 넘겼을 수 있는 것으로 본다.
--   - 지급이 아직 APPROVED: beginDispatch 가 성공한 적이 없다(V21 이전 worker 의 넘기기 전 판단과 같다).
--   - 배치가 없고 MAX_HOLD_AGE 로 검토 중: 그 사유는 지급이 APPROVED 일 때만 남는다(ADR-0118 결정 3).
-- 그 밖의 행(DISPATCHING, UNKNOWN, requeue 된 NEEDS_REVIEW, 종결 행)은 updated_at 으로 채운다. 시각 자체는 쓰지 않고
-- 비었는지만 본다.
UPDATE settlement_payout_dispatch_outbox outbox
SET provider_handoff_at = outbox.updated_at
WHERE NOT EXISTS (
        SELECT 1 FROM settlement_payout payout
        WHERE payout.payout_id = outbox.payout_id AND payout.state = 'APPROVED')
  AND NOT (outbox.provider_batch_id IS NULL
        AND outbox.status = 'NEEDS_REVIEW'
        AND outbox.last_error_code = 'MAX_HOLD_AGE');
