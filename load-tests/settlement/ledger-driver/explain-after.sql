-- after: 마감 행 + 커서 이후 꼬리. 커서는 리터럴(일반 계획이 선택도를 추정하지 못하게).
\set ON_ERROR_STOP on
\echo '--- after: checkpoint + tail'
EXPLAIN (ANALYZE, BUFFERS, TIMING on, SUMMARY on)
SELECT COALESCE(b.payable_won, 0), COALESCE(b.reserve_won, 0), COALESCE(b.fee_won, 0),
       (SELECT count(*) FROM settlement_entry WHERE seller_id = :'target' AND entry_id >= :'cursor'::uuid) AS tail_rows
  FROM settlement_balance_checkpoint_cursor c
  LEFT JOIN settlement_seller_balance_checkpoint b ON b.seller_id = :'target';
