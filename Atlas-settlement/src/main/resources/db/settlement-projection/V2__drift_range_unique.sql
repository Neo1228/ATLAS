-- 중복 전달된 대사(CHECKSUM) 이벤트가 같은 구간의 drift 행을 반복적으로 만들지 않게 구간을 유일하게 한다.
DELETE FROM settlement_projection_drift a
USING settlement_projection_drift b
WHERE a.drift_id > b.drift_id
  AND a.seller_id = b.seller_id
  AND a.from_tx_id = b.from_tx_id
  AND a.from_event_seq = b.from_event_seq
  AND a.to_tx_id = b.to_tx_id
  AND a.to_event_seq = b.to_event_seq;

ALTER TABLE settlement_projection_drift
    ADD CONSTRAINT settlement_projection_drift_range_unique
    UNIQUE (seller_id, from_tx_id, from_event_seq, to_tx_id, to_event_seq);
