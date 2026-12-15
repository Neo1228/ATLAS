-- pull로 처음 알게 된 분쟁은 대응하는 PayPal webhook event id가 없다(ADR-0119).
-- 두 열을 nullable로 바꿔 pull 경로가 분쟁 행을 만들 수 있게 한다. webhook 경로는 계속 값을 채운다.
ALTER TABLE payment_provider_adjustment
    ALTER COLUMN first_event_id DROP NOT NULL,
    ALTER COLUMN last_event_id DROP NOT NULL;
