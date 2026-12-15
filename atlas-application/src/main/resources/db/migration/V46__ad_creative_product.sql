-- ADR-0173: 광고 소재가 실제 판매 가능 SKU와 연결된 상품을 가리킨다.
ALTER TABLE ad_creative ADD COLUMN product_id uuid;
