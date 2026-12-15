ALTER TABLE order_inventory_event_quarantine
    ADD COLUMN replay_actor character varying(128),
    ADD COLUMN replayed_at timestamp with time zone;
