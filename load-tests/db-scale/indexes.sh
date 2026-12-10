#!/usr/bin/env bash
# indexes.sh drop|restore : drop the non-constraint secondary indexes of the scale tables before a bulk load and
# rebuild them afterwards from the definitions saved in seed.saved_index (so the list is never hand-copied).
set -euo pipefail
source "$(dirname "$0")/lib.sh"
case "${1:-}" in
  drop)
    psql_db -q <<SQL
CREATE SCHEMA IF NOT EXISTS seed;
CREATE TABLE IF NOT EXISTS seed.saved_index (name text PRIMARY KEY, def text NOT NULL);
INSERT INTO seed.saved_index
SELECT i.indexrelid::regclass::text, pg_get_indexdef(i.indexrelid)
FROM pg_index i JOIN pg_class c ON c.oid = i.indrelid
WHERE c.relname IN ($(printf "'%s'," $SCALE_TABLES | sed 's/,$//'))
  AND NOT i.indisprimary
  AND NOT EXISTS (SELECT 1 FROM pg_constraint k WHERE k.conindid = i.indexrelid)
ON CONFLICT DO NOTHING;
DO \$\$ DECLARE r record; BEGIN
  FOR r IN SELECT name FROM seed.saved_index LOOP EXECUTE format('DROP INDEX IF EXISTS %s', r.name); END LOOP;
END \$\$;
SQL
    psql_db -Atc "SELECT count(*) || ' secondary indexes dropped' FROM seed.saved_index" ;;
  restore)
    # Rebuild every saved definition in its own session, four at a time.
    psql_db -Atc "SELECT replace(replace(def, 'CREATE UNIQUE INDEX ', 'CREATE UNIQUE INDEX IF NOT EXISTS '), 'CREATE INDEX ', 'CREATE INDEX IF NOT EXISTS ') FROM seed.saved_index" \
      | DB_CONTAINER="$DB_CONTAINER" DB_USER="$DB_USER" DB_NAME="$DB_NAME" python3 -c '
import concurrent.futures as cf, os, subprocess, sys, time
ddls = [l.strip() for l in sys.stdin if l.strip()]
def run(ddl):
    t = time.time()
    sql = "SET maintenance_work_mem=\x27768MB\x27; SET max_parallel_maintenance_workers=2; " + ddl
    p = subprocess.run(["docker", "exec", "-i", os.environ["DB_CONTAINER"], "psql", "-U", os.environ["DB_USER"], "-d", os.environ["DB_NAME"], "-q", "-v", "ON_ERROR_STOP=1", "-c", sql], capture_output=True, text=True)
    return ddl.split(" ON ")[0][-60:], round(time.time() - t, 1), p.returncode, p.stderr.strip()[:200]
with cf.ThreadPoolExecutor(4) as ex:
    bad = 0
    for name, sec, rc, err in ex.map(run, ddls):
        print(name, sec, "s", "FAILED " + err if rc else "ok")
        bad += rc != 0
sys.exit(1 if bad else 0)'
    psql_db -q -c "TRUNCATE seed.saved_index"
    psql_db -q -c "VACUUM (ANALYZE) $(echo $SCALE_TABLES | tr ' ' ',')" ;;
  *) echo "usage: indexes.sh drop|restore" >&2; exit 2 ;;
esac
