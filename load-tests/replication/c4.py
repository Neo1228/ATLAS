#!/usr/bin/env python3
"""EXP-117 H4/H5 harness. usage: c4.py <scenario> <run> where scenario in
async-disc, async-load, sync-disc, sync-load, syncapply-load, any1.

Raw output goes to EXP117_OUT. When it is unset, a fresh temporary directory
outside the repository is created and its path is printed to stderr."""
import subprocess, sys, time, os, json, threading, tempfile

TAG = "exp117c4"
IMG = "postgres:18"
OUT = os.environ.get("EXP117_OUT") or tempfile.mkdtemp(prefix="exp117c4-")
os.makedirs(OUT, exist_ok=True)
print(f"EXP117_OUT={OUT}", file=sys.stderr)
D = ["docker"]

def sh(args, check=True, input=None, timeout=None):
    r = subprocess.run(args, capture_output=True, text=True, input=input, timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError(f"{args}: {r.returncode} {r.stdout} {r.stderr}")
    return r

def psql(container, sql, host=None, check=True):
    a = D + ["exec", container, "psql", "-U", "postgres", "-At", "-v", "ON_ERROR_STOP=1"]
    if host: a += ["-h", host]
    return sh(a + ["-c", sql], check=check).stdout.strip()

def wait_ready(c, host=None, tries=120):
    for _ in range(tries):
        a = D + ["exec", c, "pg_isready", "-U", "postgres"] + (["-h", host] if host else [])
        if sh(a, check=False).returncode == 0:
            return
        time.sleep(0.5)
    raise RuntimeError(f"{c} not ready")

def cleanup(names, net):
    sh(D + ["rm", "-f", "-v"] + names, check=False)
    sh(D + ["network", "rm", net], check=False)

def setup(prefix, ssn, standbys=("s1",)):
    net = f"{prefix}-net"
    P = f"{prefix}-p"
    names = [P, f"{prefix}-cl"] + [f"{prefix}-{s}" for s in standbys]
    cleanup(names, net)
    sh(D + ["network", "create", "--label", f"atlasexp={TAG}", net])
    sh(D + ["run", "-d", "--name", P, "--hostname", P, "--network", net, "--label", f"atlasexp={TAG}",
            "-e", "POSTGRES_HOST_AUTH_METHOD=trust", IMG,
            "-c", "wal_level=replica", "-c", "max_wal_senders=10",
            "-c", "synchronous_commit=on"])
    # wait for the final server (entrypoint restarts once after init)
    time.sleep(2)
    for _ in range(120):
        if sh(D + ["exec", P, "psql", "-U", "postgres", "-h", "localhost", "-Atc", "select 1"], check=False).returncode == 0:
            break
        time.sleep(0.5)
    sh(D + ["exec", P, "bash", "-c", "echo 'host replication all all trust' >> $PGDATA/pg_hba.conf"])
    psql(P, "select pg_reload_conf()", host="localhost")
    psql(P, "create table t(id bigint primary key, at timestamptz default now())", host="localhost")
    for s in standbys:
        S = f"{prefix}-{s}"
        sh(D + ["run", "-d", "--name", S, "--hostname", S, "--network", net, "--label", f"atlasexp={TAG}",
                "--user", "postgres", IMG, "bash", "-c",
                f"pg_basebackup -h {P} -U postgres -D $PGDATA -R -X stream -c fast && chmod 700 $PGDATA && "
                f"exec postgres -D $PGDATA -c cluster_name={s} -c hot_standby=on"])
    sh(D + ["run", "-d", "--name", f"{prefix}-cl", "--network", net, "--label", f"atlasexp={TAG}",
            "--entrypoint", "sleep", IMG, "infinity"])
    for s in standbys:
        S = f"{prefix}-{s}"
        for _ in range(120):
            if sh(D + ["exec", S, "psql", "-U", "postgres", "-h", "localhost", "-Atc", "select count(*) from t"], check=False).returncode == 0:
                break
            time.sleep(0.5)
    # wait until standbys streaming
    for _ in range(60):
        n = psql(P, "select count(*) from pg_stat_replication where state='streaming'", host="localhost")
        if int(n) == len(standbys): break
        time.sleep(0.5)
    # enable sync only after DDL and standbys are up (DDL commit would otherwise wait for a standby)
    psql(P, f"alter system set synchronous_standby_names = '{ssn}'", host="localhost")
    psql(P, "select pg_reload_conf()", host="localhost")
    time.sleep(1)
    info = {
        "version": psql(P, "select version()", host="localhost"),
        "repl": psql(P, "select application_name, state, sync_state from pg_stat_replication", host="localhost"),
        "ssn": psql(P, "show synchronous_standby_names", host="localhost"),
    }
    return P, net, names, info

def writer(prefix, P, k, start, n, sync_commit, outfile, errfile):
    script = "".join(f"INSERT INTO t(id) VALUES ({start+i}) RETURNING id;\n" for i in range(n))
    env = ["-e", f"PGOPTIONS=-c synchronous_commit={sync_commit}"]
    with open(outfile, "w") as o, open(errfile, "w") as e:
        p = subprocess.Popen(D + ["exec", "-i"] + env + [f"{prefix}-cl", "psql", "-h", P, "-U", "postgres", "-At",
                                  "-v", "ON_ERROR_STOP=1", "-f", "-"],
                             stdin=subprocess.PIPE, stdout=o, stderr=e, text=True)
        try:
            p.stdin.write(script); p.stdin.close()
        except BrokenPipeError:
            pass  # psql exited (server killed) before reading the whole script
        p.wait()
    return p.returncode

def read_ids(f):
    s = set()
    for line in open(f):
        line = line.strip()
        if line.isdigit(): s.add(int(line))
    return s

def standby_ids(S):
    out = psql(S, "select id from t", host="localhost")
    return set(int(x) for x in out.split() if x)

def promote(S):
    # standby keeps retrying the dead primary; promotion replays whatever it received
    psql(S, "select pg_promote(true, 60)", host="localhost")
    return psql(S, "select pg_is_in_recovery()", host="localhost")

def run(scn, runno):
    prefix = f"c4{scn.replace('-','')}{runno}"
    sync = scn.startswith("sync") or scn == "any1"
    ssn = "" if not sync else ("ANY 1 (s1,s2)" if scn == "any1" else "*")
    standbys = ("s1", "s2") if scn == "any1" else ("s1",)
    sc = "remote_apply" if scn.startswith("syncapply") else "on"
    P, net, names, info = setup(prefix, ssn, standbys)
    S = f"{prefix}-s1"
    res = {"scenario": scn, "run": runno, "synchronous_commit": sc, **info}
    base = f"{OUT}/{prefix}"
    try:
        if scn.endswith("disc") or scn == "any1":
            sh(D + ["network", "disconnect", net, S])
            t0 = time.time()
            nw = 1 if scn == "async-disc" else 4
            per = 200 if nw == 1 else 50
            ths = []
            for k in range(nw):
                th = threading.Thread(target=writer, args=(prefix, P, k, k*1_000_000+1, per, sc,
                                                           f"{base}.w{k}.out", f"{base}.w{k}.err"))
                th.start(); ths.append(th)
            if scn == "async-disc":
                for th in ths: th.join()
            else:
                time.sleep(10)
                acked10 = sum(len(read_ids(f"{base}.w{k}.out")) for k in range(nw))
                res["acked_within_10s"] = acked10
                res["primary_rows_local_at_10s"] = psql(P, "select count(*) from t", host="localhost")
                res["waiting_backends"] = psql(P, "select wait_event, count(*) from pg_stat_activity where wait_event='SyncRep' group by 1", host="localhost")
                if scn == "any1":
                    for th in ths: th.join(timeout=30)
                else:
                    # cancel one hanging writer to observe the client-visible message
                    pid = psql(P, "select pid from pg_stat_activity where wait_event='SyncRep' order by pid limit 1", host="localhost")
                    res["cancelled_pid"] = pid
                    psql(P, f"select pg_cancel_backend({pid})", host="localhost")
                    time.sleep(1)
                    res["acked_after_cancel"] = sum(len(read_ids(f"{base}.w{k}.out")) for k in range(nw))
                    res["primary_rows_local_after_cancel"] = psql(P, "select count(*) from t", host="localhost")
                    time.sleep(1)
            acked = set().union(*(read_ids(f"{base}.w{k}.out") for k in range(nw)))
            res["primary_rows_before_kill"] = psql(P, "select count(*) from t", host="localhost")
            sh(D + ["kill", P])
            for th in ths: th.join(timeout=30)
            acked = set().union(*(read_ids(f"{base}.w{k}.out") for k in range(nw)))
            sh(D + ["network", "connect", net, S])
        else:  # load
            nw = 4
            ths = []
            for k in range(nw):
                th = threading.Thread(target=writer, args=(prefix, P, k, k*1_000_000+1, 200_000, sc,
                                                           f"{base}.w{k}.out", f"{base}.w{k}.err"))
                th.start(); ths.append(th)
            time.sleep(4 + runno * 0.37)
            sh(D + ["kill", P])
            for th in ths: th.join(timeout=60)
            acked = set().union(*(read_ids(f"{base}.w{k}.out") for k in range(nw)))
        if scn == "any1":
            S = f"{prefix}-s2"
        res["promoted"] = S
        res["in_recovery_after_promote"] = promote(S)
        got = standby_ids(S)
        res["acked"] = len(acked)
        res["standby_rows"] = len(got)
        res["acked_missing"] = len(acked - got)
        res["present_not_acked"] = len(got - acked)
        errs = []
        for k in range(nw):
            errs += [l.strip() for l in open(f"{base}.w{k}.err") if l.strip()]
        res["client_stderr_distinct"] = sorted(set(errs))[:12]
    finally:
        cleanup(names, net)
    json.dump(res, open(f"{base}.json", "w"), indent=1)
    print(json.dumps(res, ensure_ascii=False))

if __name__ == "__main__":
    run(sys.argv[1], int(sys.argv[2]))
