#!/usr/bin/env bash
# load.sh <from> <to> [chunk=1000000] : load orders [from, to) of the deterministic seed into the six scale tables.
# Every value is a pure function of the order number i (seed.* functions), so any split gives the same data.
# Run `indexes.sh drop` before and `indexes.sh restore` after. Refuses to start a chunk below MIN_FREE_GIB free disk.
set -euo pipefail
source "$(dirname "$0")/lib.sh"
from="${1:?from}"; to="${2:?to}"; chunk="${3:-1000000}"
psql_db -q < "$HERE/seed/00-functions.sql"
for ((a = from; a < to; a += chunk)); do
  b=$((a + chunk)); ((b > to)) && b=$to
  require_free
  echo "== chunk [$a, $b) $(date +%T) free=$(free_gib)GiB"
  printf '%s\n' 10-buyer_checkout 11-purchase_order 12-payment_attempt 13-settlement_journal 14-refunds \
    | xargs -P5 -I{} sh -c 'docker exec -i '"$DB_CONTAINER"' psql -U '"$DB_USER"' -d '"$DB_NAME"' -v ON_ERROR_STOP=1 -v a='"$a"' -v b='"$b"' -f - < '"$HERE"'/seed/{}.sql 2>&1 | grep -E "^(ERROR|psql)" || true'
done
echo "== loaded [$from, $to) $(date +%T) free=$(free_gib)GiB"
