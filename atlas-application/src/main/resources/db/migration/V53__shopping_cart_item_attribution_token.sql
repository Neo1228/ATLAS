-- ADR-0175: 장바구니 항목이 클릭 attribution token을 주문까지 보존한다.
ALTER TABLE shopping_cart_item ADD COLUMN attribution_token varchar(128);
