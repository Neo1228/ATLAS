-- ADR-0168/ADR-0177: 상품 변경 outbox relay를 DB transaction 밖에서 전송하고 lease token으로 fencing한다.
-- lease가 끝난 행만 다시 claim하며, 이전 worker의 늦은 완료 표시는 token 조건에서 실패한다.
ALTER TABLE product_change_event
    ADD COLUMN lease_token uuid,
    ADD COLUMN lease_until timestamptz;

-- migration-lint: allow create-index -- lease 추가와 함께 미발행 outbox 부분 인덱스를 보강한다. 운영 배포에서는 CONCURRENTLY 선생성 가능.
CREATE INDEX product_change_event_unpublished_lease_idx
    ON product_change_event (event_id)
    WHERE published_at IS NULL;
