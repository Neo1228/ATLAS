-- 시험 전 읽어 둔 약정값. UUID/시각/금액은 문자열 조합이 아니라 바인딩한다.
WITH expected(subscription_id, period_start, due_at, amount, failures, cutoff) AS (
    VALUES /*bindings*/
)
SELECT e.subscription_id, e.due_at, e.amount,
       s.status AS subscription_status,
       s.failed_payment_count = e.failures AS failures_preserved,
       s.current_period_start = e.due_at
           AND s.current_period_end = e.due_at + interval '720 hours'
           AND s.next_billing_at = e.due_at + interval '720 hours' AS advanced_once,
       a.total, a.by_cutoff, a.model_time, a.commit_time, a.invoice_xid, a.amount_won, a.correct
FROM expected e
LEFT JOIN subscription s ON s.subscription_id = e.subscription_id
LEFT JOIN LATERAL (
    SELECT count(*) AS total,
           count(*) FILTER (WHERE pg_xact_commit_timestamp(i.xmin) <= e.cutoff) AS by_cutoff,
           min(i.created_at) AS model_time, min(pg_xact_commit_timestamp(i.xmin)) AS commit_time,
           min(i.xmin::text) AS invoice_xid, min(i.amount_won) AS amount_won,
           bool_and(i.status = 'OPEN' AND i.attempt_count = 0 AND i.amount_won = e.amount
               AND i.period_start = e.period_start AND i.period_end = e.due_at
               AND i.updated_at = i.created_at) AS correct
    FROM subscription_invoice i WHERE i.subscription_id = e.subscription_id
) a ON true
ORDER BY e.subscription_id
