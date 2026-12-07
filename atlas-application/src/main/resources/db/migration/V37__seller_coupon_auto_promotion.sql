-- seller coupon을 자동 적용 promotion으로 확장한다. 기존 coupon은 min 0, scope 없음, priority 0, auto false.
ALTER TABLE seller_coupon
    ADD COLUMN min_order_amount_won bigint NOT NULL DEFAULT 0,
    ADD COLUMN sku_id character varying(128),
    ADD COLUMN priority integer NOT NULL DEFAULT 0,
    ADD COLUMN auto_apply boolean NOT NULL DEFAULT false;

ALTER TABLE seller_coupon
    ADD CONSTRAINT seller_coupon_min_order_nonnegative CHECK (min_order_amount_won >= 0),
    ADD CONSTRAINT seller_coupon_priority_valid CHECK (priority BETWEEN 0 AND 1000),
    ADD CONSTRAINT seller_coupon_promotion_sku_nonblank CHECK (sku_id IS NULL OR length(TRIM(BOTH FROM sku_id)) > 0);

CREATE INDEX seller_coupon_auto_apply_idx
    ON seller_coupon (seller_id, priority DESC, discount_amount_won DESC)
    WHERE auto_apply AND active;
