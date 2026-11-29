-- SKU 미결제 보유 예산(ADR-0117)은 한 Seller·SKU에서 최근 구간에 결제하지 않고 끝난 hold를 모든 Buyer에 걸쳐 더한다.
-- order_item에는 (order_id, seller_id, sku_id) 유일 인덱스만 있어 SKU로 찾으면 표 전체를 읽는다. order_id는 생성 시각을
-- 앞에 담은 UUIDv7이므로 (seller_id, sku_id, order_id) 순서면 구간 하한 order_id부터 그 SKU의 최근 행만 읽는다.
CREATE INDEX order_item_seller_sku_order_idx ON order_item (seller_id, sku_id, order_id);
