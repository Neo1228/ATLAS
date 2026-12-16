\set ON_ERROR_STOP on
-- Each branch is one statement/one snapshot. Never use the owner's current
-- workflow_state or the trigger's occurred_at as a substitute for the commit.
\if :orders
COPY (
  SELECT w.order_id, w.idempotency_key AS logical_key, w.workflow_id,
         w.attempt_count, w.lease_token IS NOT NULL AS leased, w.last_error_code,
         c.fulfillment_location_id AS location_id, c.idempotency_key AS remote_key,
         c.remote_reservation_id AS remote_id, c.command_state,
         i.seller_id, i.sku_id, i.quantity,
         e.aggregate_version AS version, e.event_type,
         extract(epoch FROM e.occurred_at)*1000 AS occurred_ms,
         extract(epoch FROM pg_xact_commit_timestamp(e.xmin))*1000 AS commit_ms,
         e.last_error_code AS event_error
  FROM order_inventory_reservation_workflow w
  LEFT JOIN order_inventory_event e USING (workflow_id,order_id)
  LEFT JOIN order_inventory_location_command c ON c.workflow_id=w.workflow_id
  LEFT JOIN order_inventory_location_item i ON i.workflow_id=w.workflow_id
          AND i.fulfillment_location_id=c.fulfillment_location_id
  WHERE w.idempotency_key LIKE (:'run_id' || '-%')
     OR w.order_id::text LIKE (left(:'run_id',8) || '-%')
  ORDER BY w.order_id,e.aggregate_version
) TO STDOUT WITH (FORMAT csv, HEADER true);
\else
COPY (
  WITH facts AS (
    SELECT r.order_id, r.reservation_id, r.idempotency_key AS remote_key,
           r.fulfillment_location_id AS location_id, r.status, i.seller_id,
           i.sku_id, i.quantity, extract(epoch FROM r.expires_at)*1000 AS expires_ms
    FROM inventory_reservation r
    LEFT JOIN inventory_reservation_item i USING (reservation_id)
    WHERE r.order_id::text LIKE (left(:'run_id',8) || '-%')
       OR i.sku_id='hot-coordinator-' || :'run_id'
  ), stock AS (
    SELECT fulfillment_location_id AS location_id, seller_id, sku_id,
           initial_capacity, available_quantity, reserved_quantity, claimed_quantity
    FROM inventory_location_stock WHERE sku_id='hot-coordinator-' || :'run_id'
  )
  SELECT location_id,seller_id,sku_id,initial_capacity,available_quantity,
         reserved_quantity,claimed_quantity,order_id,reservation_id,remote_key,
         status,quantity,expires_ms,extract(epoch FROM statement_timestamp())*1000 AS snapshot_ms
  FROM stock FULL JOIN facts USING (location_id,seller_id,sku_id)
  ORDER BY order_id
) TO STDOUT WITH (FORMAT csv, HEADER true);
\endif
