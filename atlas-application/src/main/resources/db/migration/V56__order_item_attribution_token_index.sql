-- ADR-0175: 광고 전환 reconciliation이 order_item attribution token으로 PAID 주문 항목을 찾는다.
-- 부분 인덱스라 해당 token이 있는 항목만 포함한다. 큰 운영 DB에서는 배포 전 같은 이름·정의로
-- CREATE INDEX CONCURRENTLY를 먼저 실행해 두면 아래 IF NOT EXISTS 문장이 건너뛴다.
-- migration-lint: allow create-index -- order_item attribution token 부분 인덱스, 운영에서는 CONCURRENTLY 선생성 가능.
CREATE INDEX IF NOT EXISTS order_item_attribution_token_idx ON order_item (attribution_token)
    WHERE attribution_token IS NOT NULL;
