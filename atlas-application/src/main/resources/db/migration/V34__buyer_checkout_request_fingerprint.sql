-- 같은 buyer/idempotency key의 coupon·queue ticket·spending cap 사실을 replay에서 비교한다(ADR-0134).
ALTER TABLE buyer_checkout
    ADD COLUMN IF NOT EXISTS request_fingerprint character varying(64);
