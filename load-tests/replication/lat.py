#!/usr/bin/env python3
"""H5 latency: async vs sync(on) vs sync(remote_apply), pgbench -c 4 -j 4 -T 20 -n, 3 interleaved rounds.
ATLAS_MEASURE_LOCK must point to the host measurement-lock script; acquire the lock before running."""
import subprocess, json, re, time, sys, os
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import importlib.util
spec = importlib.util.spec_from_file_location("c4", os.path.join(HERE, "c4.py")); c4 = importlib.util.module_from_spec(spec); spec.loader.exec_module(c4)

LOCK = os.environ.get("ATLAS_MEASURE_LOCK")
if not LOCK:
    sys.exit("ATLAS_MEASURE_LOCK must point to a measurement-lock script (acquire/status/release)")
P, net, names, info = c4.setup("c4lat", "*")
cl = "c4lat-cl"
c4.psql(P, "create sequence seq cache 1", host="localhost")
c4.sh(["docker", "exec", cl, "bash", "-c", "echo \"INSERT INTO t(id) VALUES (nextval('seq'));\" > /var/lib/postgresql/ins.sql"])
rows = []
try:
    for rnd in (1, 2, 3):
        for mode in ("async", "sync_on", "sync_remote_apply"):
            ssn = "" if mode == "async" else "*"
            c4.psql(P, f"alter system set synchronous_standby_names = '{ssn}'", host="localhost")
            c4.psql(P, "select pg_reload_conf()", host="localhost")
            time.sleep(1)
            sc = "remote_apply" if mode == "sync_remote_apply" else "on"
            state = c4.psql(P, "select sync_state from pg_stat_replication", host="localhost")
            status = subprocess.run(["bash", LOCK, "status"], capture_output=True, text=True).stdout.strip().replace("\n", " | ")
            r = c4.sh(["docker", "exec", "-e", f"PGOPTIONS=-c synchronous_commit={sc}", cl, "pgbench", "-h", P, "-U", "postgres",
                       "-n", "-c", "4", "-j", "4", "-T", "20", "-f", "/var/lib/postgresql/ins.sql", "postgres"])
            o = r.stdout
            tps = float(re.search(r"tps = ([\d.]+)", o).group(1))
            lat = float(re.search(r"latency average = ([\d.]+) ms", o).group(1))
            n = int(re.search(r"number of transactions actually processed: (\d+)", o).group(1))
            fail = re.search(r"number of failed transactions: (\d+)", o)
            row = dict(round=rnd, mode=mode, repl_sync_state=state, tps=tps, lat_ms=lat, tx=n,
                       failed=int(fail.group(1)) if fail else None, lock_status=status)
            rows.append(row); print(json.dumps(row), flush=True)
    rows.append({"info": info, "rows_total": c4.psql(P, "select count(*) from t", host="localhost")})
finally:
    c4.cleanup(names, net)
json.dump(rows, open(os.path.join(c4.OUT, "latency.json"), "w"), indent=1)
print(f"latency.json written to {c4.OUT}", file=sys.stderr)
