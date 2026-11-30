-- 핫 SKU의 단일 재고 행 경합을 8개 버킷 행으로 나눈다(EXP-131: offered 1,000/s에서 772.7/s 정체).
-- 판매 가능 수량은 버킷에 고르게 나누고, 이미 예약·판매 확정된 수량은 기존 예약 item이 가리키는
-- bucket 0에 모은다. 같은 이름의 뷰가 버킷 합계를 돌려주므로 /availability·findStock 응답은 그대로다.
-- 버킷 수 8은 InventoryReservationRepository.BUCKET_COUNT와 같아야 한다. 바꾸면 두 곳을 함께 바꾼다.
CREATE TABLE inventory_location_stock_bucket (
    fulfillment_location_id UUID NOT NULL,
    seller_id UUID NOT NULL,
    sku_id VARCHAR(96) NOT NULL,
    bucket_no SMALLINT NOT NULL,
    initial_capacity BIGINT NOT NULL,
    available_quantity BIGINT NOT NULL,
    reserved_quantity BIGINT NOT NULL DEFAULT 0,
    claimed_quantity BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (fulfillment_location_id, seller_id, sku_id, bucket_no),
    CONSTRAINT inventory_location_stock_bucket_nonnegative CHECK (
        bucket_no >= 0
        AND initial_capacity >= 0
        AND available_quantity >= 0
        AND reserved_quantity >= 0
        AND claimed_quantity >= 0
    ),
    CONSTRAINT inventory_location_stock_bucket_conserved CHECK (
        initial_capacity = available_quantity + reserved_quantity + claimed_quantity
    )
);

INSERT INTO inventory_location_stock_bucket
    (fulfillment_location_id, seller_id, sku_id, bucket_no,
     initial_capacity, available_quantity, reserved_quantity, claimed_quantity)
SELECT base.fulfillment_location_id, base.seller_id, base.sku_id, bucket.bucket_no,
       base.available_quantity / 8
           + CASE WHEN bucket.bucket_no < base.available_quantity % 8 THEN 1 ELSE 0 END
           + CASE WHEN bucket.bucket_no = 0 THEN base.reserved_quantity + base.claimed_quantity ELSE 0 END,
       base.available_quantity / 8
           + CASE WHEN bucket.bucket_no < base.available_quantity % 8 THEN 1 ELSE 0 END,
       CASE WHEN bucket.bucket_no = 0 THEN base.reserved_quantity ELSE 0 END,
       CASE WHEN bucket.bucket_no = 0 THEN base.claimed_quantity ELSE 0 END
FROM inventory_location_stock base
CROSS JOIN generate_series(0, 7) AS bucket(bucket_no);

ALTER TABLE inventory_reservation_item ADD COLUMN bucket_no SMALLINT;
-- 이전 예약은 모두 위에서 reserved/claimed를 모은 bucket 0을 가리킨다.
UPDATE inventory_reservation_item SET bucket_no = 0;
ALTER TABLE inventory_reservation_item ALTER COLUMN bucket_no SET NOT NULL;
ALTER TABLE inventory_reservation_item
    ADD CONSTRAINT inventory_reservation_item_bucket_nonnegative CHECK (bucket_no >= 0);

-- 버킷으로 옮기기 전후의 합계가 같지 않으면 마이그레이션을 멈춘다.
DO $$
DECLARE mismatched BIGINT;
BEGIN
    SELECT count(*) INTO mismatched
    FROM inventory_location_stock legacy
    LEFT JOIN (
        SELECT fulfillment_location_id, seller_id, sku_id,
               SUM(initial_capacity) AS initial_capacity,
               SUM(available_quantity) AS available_quantity,
               SUM(reserved_quantity) AS reserved_quantity,
               SUM(claimed_quantity) AS claimed_quantity
        FROM inventory_location_stock_bucket
        GROUP BY fulfillment_location_id, seller_id, sku_id
    ) bucket USING (fulfillment_location_id, seller_id, sku_id)
    WHERE bucket.sku_id IS NULL
       OR bucket.initial_capacity <> legacy.initial_capacity
       OR bucket.available_quantity <> legacy.available_quantity
       OR bucket.reserved_quantity <> legacy.reserved_quantity
       OR bucket.claimed_quantity <> legacy.claimed_quantity;
    IF mismatched > 0 THEN
        RAISE EXCEPTION 'inventory stock bucket migration lost % stock rows', mismatched;
    END IF;
END $$;

DROP TABLE inventory_location_stock;

CREATE VIEW inventory_location_stock AS
SELECT fulfillment_location_id, seller_id, sku_id,
       SUM(initial_capacity)::BIGINT AS initial_capacity,
       SUM(available_quantity)::BIGINT AS available_quantity,
       SUM(reserved_quantity)::BIGINT AS reserved_quantity,
       SUM(claimed_quantity)::BIGINT AS claimed_quantity
FROM inventory_location_stock_bucket
GROUP BY fulfillment_location_id, seller_id, sku_id;
