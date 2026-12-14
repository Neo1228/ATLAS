#!/usr/bin/env bash
# EXP-189 보강: A3 outbox 트리거가 capture 쓰기에 더하는 비용의 원인 분리.
#  1) 항목 1건 삽입의 EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)(트리거 시간이 Trigger 항목으로 나온다) -> pev2 PNG
#  2) capture 트랜잭션 1건당 WAL 바이트(트리거 꺼짐 대 켜짐, 단일 client 고정 횟수)
# compare/run.sh up 으로 만든 컨테이너와 템플릿 DB(tmpl)에서 실행한다. 원자료는 OUT 에만 둔다.
source "$(dirname "${BASH_SOURCE[0]}")/../../../lib/atlas-local.sh"
set -euo pipefail
export DOCKER_HOST=${DOCKER_HOST:-unix://$HOME/.colima/default/docker.sock}
CONTAINER=${CONTAINER:-atlas-eva-cmp}
OUT=${OUT:-$ATLAS_LOCAL/out/eva/cmp}
HERE=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$OUT"
P() { docker exec -i "$CONTAINER" psql -X -q -v ON_ERROR_STOP=1 -U postgres -d "$1" "${@:2}"; }
docker exec "$CONTAINER" psql -X -q -U postgres -c "CREATE DATABASE cause_db TEMPLATE tmpl STRATEGY file_copy" >/dev/null
P cause_db -c "ALTER TABLE settlement_entry ENABLE TRIGGER settlement_entry_event_capture"
for state in on off; do
  [ "$state" = off ] && P cause_db -c "ALTER TABLE settlement_entry DISABLE TRIGGER settlement_entry_event_capture"
  P cause_db -c "VACUUM (ANALYZE)" >/dev/null
  docker cp "$HERE/write.sql" "$CONTAINER:/tmp/write.sql"
  lsn0=$(P cause_db -tA -c "SELECT pg_current_wal_lsn()")
  docker exec "$CONTAINER" pgbench -n -U postgres -d cause_db -f /tmp/write.sql -c 1 -t 5000 >/dev/null
  P cause_db -tA -c "SELECT '$state wal_bytes_per_capture_txn=' || round((pg_wal_lsn_diff(pg_current_wal_lsn(), '$lsn0'::pg_lsn)/5000)::numeric, 1)" | tee -a "$OUT/cause.txt"
done
P cause_db -c "ALTER TABLE settlement_entry ENABLE TRIGGER settlement_entry_event_capture"
P cause_db -tA > "$OUT/explain-entry-insert.json" <<'SQL'
BEGIN;
INSERT INTO settlement_journal (journal_id, source_order_id, source_attempt_id, seller_id, gross_amount_won, fee_amount_won, reserve_amount_won, recorded_at)
VALUES ('018f0000-0000-7000-8000-0000000000aa', gen_random_uuid(), gen_random_uuid(), md5('seller-1')::uuid, 100000, 3000, 5000, now());
EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON)
INSERT INTO settlement_entry (journal_id, seller_id, account_code, entry_side, amount_won, recorded_at)
VALUES ('018f0000-0000-7000-8000-0000000000aa', md5('seller-1')::uuid, 'SELLER_PAYABLE', 'CREDIT', 92000, now());
ROLLBACK;
SQL
grep -o '"Trigger Name": "[^"]*"\|"Time": [0-9.]*' "$OUT/explain-entry-insert.json" | tee -a "$OUT/cause.txt"
docker exec "$CONTAINER" psql -X -q -U postgres -c "DROP DATABASE cause_db WITH (FORCE)" >/dev/null
