-- One metrics snapshot. Invoked by run.sh with -v start_lsn=<pg_lsn>.
SELECT 'table', to_char(now(), 'YYYY-MM-DD"T"HH24:MI:SSOF'), relname,
       n_live_tup, n_dead_tup,
       COALESCE(EXTRACT(EPOCH FROM last_autovacuum)::bigint, -1),
       autovacuum_count,
       pg_relation_size(relid), pg_indexes_size(relid), pg_total_relation_size(relid),
       n_tup_ins, n_tup_upd, n_tup_hot_upd, n_tup_del
FROM pg_stat_user_tables
WHERE relname IN (
    'account_notification_outbox',
    'payment_recovery_job',
    'settlement_payout_dispatch_outbox',
    'order_inventory_event',
    'domain_audit_event',
    'payment_attempt',
    'settlement_payout')
ORDER BY relname;

SELECT 'wal', pg_current_wal_lsn(),
       pg_wal_lsn_diff(pg_current_wal_lsn(), CAST(:'start_lsn' AS pg_lsn))::bigint,
       (SELECT wal_bytes FROM pg_stat_wal);

SELECT 'db', xact_commit, xact_rollback, blks_read, blks_hit, temp_bytes
FROM pg_stat_database WHERE datname = current_database();

SELECT 'notif', status, count(*) FROM account_notification_outbox GROUP BY status ORDER BY status;
SELECT 'recovery', status, work_stage, count(*) FROM payment_recovery_job
GROUP BY status, work_stage ORDER BY status, work_stage;
SELECT 'payout', status, count(*) FROM settlement_payout_dispatch_outbox GROUP BY status ORDER BY status;

SELECT 'relay', (SELECT max(event_seq) FROM order_inventory_event) - last_event_seq AS lag_events,
       last_event_seq, updated_at
FROM order_inventory_event_cursor WHERE consumer_group = 'bench-relay';
