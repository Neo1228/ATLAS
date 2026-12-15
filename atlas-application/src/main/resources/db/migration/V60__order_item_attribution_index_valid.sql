-- ADR-0175: precreate한 order_item attribution index가 INVALID이면 조용히 넘어가지 않고 실패한다.
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_index
        WHERE indexrelid = 'order_item_attribution_token_idx'::regclass
          AND NOT indisvalid
    ) THEN
        RAISE EXCEPTION 'order_item_attribution_token_idx is INVALID; rebuild it concurrently before deploy';
    END IF;
END $$;
