#!/usr/bin/env bash
# Shared settings for the db-scale harness. Source it; it only defines variables and functions.
#   DB_CONTAINER  postgres container (default atlas-scale-pg)   DB_USER atlas   DB_NAME atlas
#   MIN_FREE_GIB  refuse to load when the Docker disk has less free space (default 10)
DB_CONTAINER="${DB_CONTAINER:-atlas-scale-pg}"
DB_USER="${DB_USER:-atlas}"
DB_NAME="${DB_NAME:-atlas}"
MIN_FREE_GIB="${MIN_FREE_GIB:-10}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# Tables the four fixed queries and the drift scan read; secondary indexes on exactly these are dropped during load.
SCALE_TABLES="buyer_checkout purchase_order payment_attempt settlement_journal order_refund_request payment_refund_operation"

psql_db() { docker exec -i "$DB_CONTAINER" psql -U "$DB_USER" -d "$DB_NAME" -v ON_ERROR_STOP=1 "$@"; }

free_gib() { colima ssh -- df -k /var/lib/docker 2>/dev/null | awk 'NR==2{printf "%d", $4/1048576}'; }

require_free() {
  local free; free="$(free_gib)"
  [[ -n "$free" && "$free" -ge "$MIN_FREE_GIB" ]] || { echo "free disk ${free:-?} GiB < ${MIN_FREE_GIB} GiB: stop" >&2; return 1; }
}
