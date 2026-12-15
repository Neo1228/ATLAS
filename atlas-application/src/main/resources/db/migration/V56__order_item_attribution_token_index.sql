-- ADR-0175: 광고 전환 reconciliation이 order_item attribution token으로 PAID 주문 항목을 찾는다.
-- Flyway는 CONCURRENTLY 문장만 있는 파일을 트랜잭션 밖에서 실행하고, application.yml은 세션 advisory lock을 쓴다.
CREATE INDEX CONCURRENTLY IF NOT EXISTS order_item_attribution_token_idx ON order_item (attribution_token)
    WHERE attribution_token IS NOT NULL;
