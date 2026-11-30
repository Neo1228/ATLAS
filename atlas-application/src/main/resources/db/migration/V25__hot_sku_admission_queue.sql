-- ADR-0124·EXP-138: 재고가 적은 핫 SKU를 기존 admission queue로 보내기 위한 최소 스키마.
-- 새 표·새 큐를 만들지 않고 기존 counter·ticket·checkout slot·만료 sweep을 Seller-SKU 범위로 재사용한다.
-- 롤백: hot 표시를 모두 false로 바꾸고 아래 인덱스를 지운 뒤 campaign_id NOT NULL을 되돌리면 된다.
-- campaign_id를 NULL로 둔 ticket은 Campaign이 없으므로 campaign_id NOT NULL을 되돌리기 전에 지워야 한다.
-- 큰 운영 DB에서 campaign_id NOT NULL 해제는 표 재작성 없는 메타데이터 변경이고, 인덱스는 CONCURRENTLY로
-- 미리 만들어 두면 아래 CREATE INDEX IF NOT EXISTS가 건너뛴다.

-- 판매자가 기존 admission policy API로 이 Seller-SKU를 "핫"으로 표시한다. 표시가 없으면 장바구니 경로는 지금과 같다.
ALTER TABLE seller_sku_admission_policy ADD COLUMN IF NOT EXISTS hot_sku boolean NOT NULL DEFAULT false;

-- Campaign 없이 발급하는 Seller-SKU 범위 ticket. Campaign ticket의 NOT NULL/FK 의미는 그대로다.
ALTER TABLE admission_ticket ALTER COLUMN campaign_id DROP NOT NULL;

-- Seller-SKU 범위 ticket의 멱등 키. Campaign ticket의 (campaign_id, idempotency_key)와 별개다.
-- 같은 구매자가 같은 Seller-SKU에 같은 키로 재시도하면 기존 ticket을 돌려주고 새 ticket을 만들지 않는다.
CREATE UNIQUE INDEX IF NOT EXISTS admission_ticket_hot_idempotency_unique
    ON admission_ticket (seller_id, sku_id, idempotency_key)
    WHERE campaign_id IS NULL;
