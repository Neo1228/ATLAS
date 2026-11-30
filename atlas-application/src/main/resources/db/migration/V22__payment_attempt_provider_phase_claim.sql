ALTER TABLE payment_attempt
    ADD COLUMN provider_call_claim_token uuid,
    ADD COLUMN provider_call_claim_until timestamp with time zone,
    ADD CONSTRAINT payment_attempt_provider_call_claim_pair_check
        CHECK ((provider_call_claim_token IS NULL) = (provider_call_claim_until IS NULL));
