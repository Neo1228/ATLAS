"""One short-lived, localhost-only stack per arm; no shared DB, .env or volume cleanup."""
import json
import math
import os
import re
import secrets
import select
import subprocess
import threading
import time
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from analyze import (
    DRAIN_MS,
    INPUT_MS,
    STOCK,
    Invalid,
    Violation,
    audit,
    read,
    require,
    rows,
    save,
    trace,
)

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
COMPOSE = ROOT / "load-tests/compose-hot-sku-coordinator.yaml"
SERVICES = ("order-postgres", "location-postgres", "order-mailpit", "location", "app")
TOKEN = "ATLAS_ORDER_INVENTORY_RESERVATION_API_TOKEN"
INVENTORY_TOKEN = "INVENTORY_LOCATION_SERVICE_TOKEN"
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def command(args, *, env=None, stdin=None, timeout=120):
    # Do not copy compose environment or command output (including credentials) to reports.
    p = subprocess.run(args, cwd=ROOT, env=env, input=stdin, capture_output=True, text=True, timeout=timeout, check=False)
    if p.returncode:
        raise RuntimeError(f"{args[0]} {args[1]} exited {p.returncode}")
    return p.stdout.strip()


def local(port, path, *, headers=None, body=None, method="GET"):
    request = urllib.request.Request(f"http://127.0.0.1:{int(port)}{path}", method=method,
                                     headers=headers or {}, data=body)
    try:
        with OPENER.open(request, timeout=5) as r:
            return r.status, r.read().decode()
    except urllib.error.HTTPError as ex:
        return ex.code, ex.read().decode()


def now_ms():
    return time.time_ns() / 1_000_000


def until(query, timeout, reason, delay=1, error=Invalid):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        result = query()
        if result:
            return result
        time.sleep(delay)
    raise error(reason)


def identity(seed, label, stage):
    return str(uuid.uuid5(uuid.NAMESPACE_URL, f"atlas:1333:{seed}:{label}:{stage}"))


def wait_sample(sql):
    data = sql("""SELECT json_build_object(
        'connections', count(*) FILTER (WHERE backend_type='client backend'),
        'waits', (SELECT json_object_agg(kind,n) FROM (
             SELECT coalesce(wait_event_type, 'cpu') AS kind, count(*) AS n
             FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid()
             GROUP BY 1) q),
        'ungranted', (SELECT count(*) FROM pg_locks WHERE NOT granted),
        'vacuum', count(*) FILTER (WHERE backend_type='autovacuum worker'),
        'checkpoints', (SELECT num_timed + num_requested FROM pg_stat_checkpointer))
        FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid();""")
    return json.loads(data)


def capture_worker(body):
    values = {"claims": 0, "failures": 0}
    mapping = {"atlas_order_inventory_recovery_claimed_total": "claims",
               "atlas_order_inventory_recovery_duration_seconds_sum": "duration",
               "atlas_order_inventory_recovery_duration_seconds_count": "polls",
               "atlas_order_inventory_recovery_oldest_due_age_seconds": "age",
               "atlas_order_inventory_needs_review": "review",
               "atlas_order_inventory_recovery_polls_total": "failures"}
    for line in body.splitlines():
        if 'stage="reservation"' not in line:
            continue
        name = line.split("{", 1)[0]
        if name not in mapping or (mapping[name] == "failures" and 'result="failure"' not in line):
            continue
        value = float(line.split()[-1])
        if math.isfinite(value):
            values[mapping[name]] = value
    require(all(k in values for k in ("review", "duration", "polls", "age")), "worker metrics unavailable")
    return values


class WarmSaturation(RuntimeError):
    """A saturated precondition is reported at this rate, not silently repeated."""


class Stack:
    def __init__(self, directory, plan, probe):
        self.dir = directory
        self.meta = plan
        self.owned = False
        self.project = "atlas-transport-" + secrets.token_hex(8)
        (self.dir / "empty.env").touch(exist_ok=False)
        self.dc = ["docker", "compose", "--env-file", str(self.dir / "empty.env"), "-p", self.project,
                   "-f", str(COMPOSE), "-f", str(HERE / "compose.audit.yaml"), "--profile", "load"]
        # Disallow ambient replicas, callback, proxy, load gate or application settings.
        self.env = {k: v for k, v in os.environ.items() if k in
                    ("HOME", "PATH", "USER", "DOCKER_HOST", "DOCKER_CONTEXT", "DOCKER_CONFIG", "TMPDIR")}
        self.env.update({k: secrets.token_hex(32) for k in
                         ("DB_PASSWORD", TOKEN, INVENTORY_TOKEN, "ATLAS_JWT_SIGNING_SECRET")})
        self.env.update(RESULTS_DIR=str(directory), PROBE_JAR=str(probe),
                        AUDIT_UID=str(os.getuid()), AUDIT_GID=str(os.getgid()),
                        LOCATION_HTTP_CLIENT="simple" if plan["arm"] == "A" else "jdk",
                        TRANSPORT_H2C=str(plan.get("h2c", True)).lower(),
                        TRANSPORT_SAMPLES=str(plan["samples"]).lower())
        self.ids = {}
        self.stop = threading.Event()

    def compose(self, *args, stdin=None):
        return command([*self.dc, *args], env=self.env, stdin=stdin, timeout=240)

    def docker(self, *args):
        return command(["docker", *args], env=self.env, timeout=20)

    def sql_args(self, role):
        user, db = ("atlas", "atlas_order") if role == "order" else ("atlas_inventory", "atlas_inventory")
        return ["docker", "exec", "-i", self.ids[role + "-postgres"], "psql", "-XqAt",
                "-U", user, "-d", db, "-v", "ON_ERROR_STOP=1"]

    def sql(self, text, role="order"):
        return command(self.sql_args(role), env=self.env, stdin=text + "\n", timeout=20)

    def port(self, role, port):
        binding = self.docker("port", self.ids[role], f"{port}/tcp")
        require(re.fullmatch(r"127\.0\.0\.1:[0-9]+", binding), "unexpected non-loopback port")
        return int(binding.split(":")[1])

    def ready(self):
        def healthy():
            try:
                status, body = local(self.management, "/actuator/health")
                if status != 200 or json.loads(body).get("status") != "UP":
                    return False
                metrics = local(self.management, "/actuator/prometheus")[1]
                return any('priority="critical"' in ln and ln.startswith("atlas_http_load_shedding_limit{")
                           and float(ln.split()[-1]) == 8 for ln in metrics.splitlines())
            except (OSError, ValueError):
                return False
        until(healthy, 180, "app not healthy or critical threshold differs", error=Violation)

    def enter(self):
        require(not self.docker("ps", "-aq", "--filter", "label=com.docker.compose.project=" + self.project),
                "project already exists")
        for resource in ("volume", "network"):
            require(not self.docker(resource, "ls", "-q", "--filter", "label=com.docker.compose.project=" + self.project),
                    "existing project resources")
        self.owned = True
        self.compose("up", "-d", "--wait", "--wait-timeout", "180", *SERVICES)
        for name in SERVICES:
            self.ids[name] = self.compose("ps", "-q", name)
            require(re.fullmatch("[0-9a-f]{12,64}", self.ids[name]), "unexpected service multiplicity")
        self.management = self.port("app", 8081)
        self.clock_ports = {role: self.port(role, 18191) for role in ("app", "location")}
        self.ready()
        require(self.sql("SHOW track_commit_timestamp;") == "on", "commit tracking not active")
        image_info = {name: self.docker("inspect", "--format",
                                      "{{.Image}} {{.HostConfig.NanoCpus}} {{.HostConfig.Memory}}", cid)
                      for name, cid in self.ids.items()}
        # Clear the agent while reading an image's JRE version, avoiding a second clock port.
        runtime = {role: self.docker("exec", "-e", "JAVA_TOOL_OPTIONS=", self.ids[role],
                                    "java", "--version") for role in ("app", "location")}
        require(all(re.match(r"openjdk 25([. ]|$)", text) for text in runtime.values()),
                "runtime is not JDK 25")
        self.meta.update(project=self.project, containers=image_info, runtimeJdk=runtime,
                         pgVersion=self.sql("SHOW server_version;"),
                         hostLoadStart=os.getloadavg(), pools={"order": 10, "status": 5, "location": 10})
        save(self.dir / "manifest.json", self.meta)
        if self.meta["samples"]:
            def seen():
                for role, name in (("app", "audit-order"), ("location", "audit-location")):
                    data = [r for r in rows(self.dir / (role + ".csv")) if r["pool"] == name]
                    if len(data) < 2 or not 0 < int(data[0]["cpu_ns"]) < int(data[-1]["cpu_ns"]):
                        return False
                return True
            until(seen, 15, "no positive CPU delta or no primary Hikari Pool MBean")

    def close(self):
        # Only this random project's two ephemeral database volumes; no orphan sweep,
        # volume prune, bind path deletion, force removal of unrelated containers or global settings.
        # Compose versions differ on whether down removes one-off containers.
        # Stop only this arm's exact labelled load generators if the CLI was interrupted.
        for cid in self.docker("ps", "-aq", "--filter", "label=com.docker.compose.project=" + self.project,
                               "--filter", "label=com.docker.compose.service=k6").split():
            if self.docker("inspect", "--format", "{{.State.Running}}", cid) == "true":
                self.docker("stop", "--time", "5", cid)
            self.docker("rm", cid)
        self.compose("down", "--volumes", "--timeout", "20")
        require(not self.docker("ps", "-aq", "--filter", "label=com.docker.compose.project=" + self.project),
                "scratch containers remain; inspect only this project before continuing", Violation)

    def stamp(self, role):
        status, value = local(self.clock_ports[role], "/time")
        require(status == 200, "JVM clock unavailable")
        return int(value)

    def calibrate(self):
        result = {"order": [], "app": [], "location": []}
        with subprocess.Popen(self.sql_args("order"), env=self.env, cwd=ROOT, stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True) as proc:
            try:
                for _ in range(12):
                    a = now_ms()
                    proc.stdin.write("SELECT extract(epoch FROM clock_timestamp())*1000;\n")
                    proc.stdin.flush()
                    require(select.select([proc.stdout], [], [], 5)[0], "PG clock timed out")
                    utc = float(proc.stdout.readline().strip())
                    result["order"].append((a, utc, now_ms()))
                    for role in ("app", "location"):
                        a = now_ms()
                        result[role].append((a, self.stamp(role), now_ms()))
            finally:
                proc.stdin.close()
                if proc.poll() is None:
                    try:
                        proc.wait(timeout=3)
                    except subprocess.TimeoutExpired:
                        proc.terminate()
        return result

    def k6(self, stage, run_id, rate, seconds, capacity):
        main = stage in ("control", "measure")
        summary = "summary.json" if main else stage + ".json"
        filename = "requests.log" if main else stage + ".log"
        name = self.project + "-" + stage
        # Force the binary regardless of whether the image uses ENTRYPOINT or CMD.
        args = [*self.dc, "run", "-T", "--no-deps", "--entrypoint", "k6", "--name", name]
        settings = {"RUN_ID": run_id, "RATE": rate, "DURATION": f"{seconds}s", "STOCK": capacity,
                        "SUMMARY_FILE": "/results/" + summary, "TRANSPORT_STAGE": stage}
        for k, v in settings.items():
            args.extend(["-e", f"{k}={v}"])
        args.extend(["k6", "run", "--console-output", "/results/" + filename, "/scenario.js"])
        # stdout and stderr are not evidence channels: k6 warnings may include HTTP details.
        run = subprocess.run(args, cwd=ROOT, env=self.env, stdout=subprocess.DEVNULL,
                             stderr=subprocess.DEVNULL, timeout=seconds + 110, check=False)
        record = self.docker("inspect", "--format",
                             "{{.State.ExitCode}} {{.State.OOMKilled}} {{.Image}} {{.HostConfig.NanoCpus}} {{.HostConfig.Memory}}", name)
        save(self.dir / (stage + "-exit.json"), {"exit": run.returncode, "result": record})
        require(run.returncode == 0 and record.startswith("0 false ") and (self.dir / summary).is_file(),
                "k6 failed, OOM or missing summary")
        data = read(self.dir / summary)
        require(data["runId"] == run_id and data["iterations"] > 0, "wrong k6 summary")
        return data

    def warm(self):
        rate, seed, pair = self.meta["rate"], self.meta["seed"], self.meta["pair"]
        ids = [identity(seed, pair, x) for x in ("reject", "warm", "measure")]
        require(len({u[:8] for u in ids}) == 3, "deterministic order prefix collision")
        for stage, run, speed, seconds, stock, state in [
            ("reject", ids[0], min(10, math.ceil(rate / 2)), 5, 0, "FAILED"),
            ("warm", ids[1], math.ceil(rate / 2), 60, STOCK, "RESERVED"),
        ]:
            self.k6(stage, run, speed, seconds, stock)
            where = f"FROM order_inventory_reservation_workflow WHERE idempotency_key LIKE '{run}-%'"
            until(lambda where=where: self.sql(f"SELECT count(*) {where} AND workflow_state NOT IN ('RESERVED','FAILED','CANCELLED','NEEDS_REVIEW');") == "0",
                  180, "warmup backlog did not settle", delay=2, error=WarmSaturation)
            counts = self.sql(f"SELECT workflow_state, count(*) {where} GROUP BY workflow_state;")
            require(counts.startswith(state + "|") and "\n" not in counts,
                    "warmup did not exercise the expected terminal outcome", Violation)
            save(self.dir / (stage + "-states.json"), {"runId": run, "outcome": counts, "pending": 0})
        # Always separate expiry work rather than selectively repeating only slow arms.
        time.sleep(125)
        stock = self.sql("SELECT initial_capacity,available_quantity,reserved_quantity,claimed_quantity "
                         f"FROM inventory_location_stock WHERE sku_id='hot-coordinator-{ids[1]}';", "location")
        require(stock == f"{STOCK}|{STOCK}|0|0", "warm-up inventory not fully expired", Violation)
        # A post-expiry idle reference, not part of the main cost or subtracted from it.
        time.sleep(12)
        save(self.dir / "warm-expiry.json", {"sku": ids[1], "after": stock, "fixedIdleSeconds": 125,
                                                 "idleEndMs": self.stamp("app")})

    def monitor(self):
        tick = time.monotonic()
        with (self.dir / "samples.jsonl").open("w") as file:
            while not self.stop.is_set():
                projects = self.docker("ps", "--format",
                                       '{{.ID}}|{{.Label "com.docker.compose.project"}}').splitlines()
                require(projects and all(row.split("|")[-1] == self.project for row in projects),
                        "another stack was started during the arm")
                sample = {"ms": self.stamp("app"), "load": os.getloadavg(), "k6": None}
                raw = local(self.management, "/actuator/prometheus")[1]
                sample.update(capture_worker(raw))
                if sample["review"] or sample["failures"]:
                    save(self.dir / "worker-alert.json", {k: sample[k] for k in ("ms", "review", "failures")})
                for role in ("order", "location"):
                    sample[role] = wait_sample(lambda q, role=role: self.sql(q, role))
                name = self.project + "-measure"
                if self.docker("ps", "-q", "--filter", "name=^/" + name + "$"):
                    pct = self.docker("stats", "--no-stream", "--format", "{{.CPUPerc}}", name)
                    if pct.endswith("%"):
                        sample["k6"] = float(pct[:-1])
                file.write(json.dumps(sample, allow_nan=False) + "\n")
                file.flush()
                tick += 5
                self.stop.wait(max(0, tick - time.monotonic()))

    def export(self, run_id):
        # Query the owner DB first. A concurrent post-cutoff location reservation may
        # appear later; it is reconciled against intent, never counted as completion.
        for role, file in (("order", "events.csv"), ("location", "inventory.csv")):
            args = [*self.sql_args(role), "-v", f"run_id={uuid.UUID(run_id)}",
                    "-v", "orders=" + ("true" if role == "order" else "false")]
            csv = command(args, env=self.env, stdin=(HERE / "audit.sql").read_text())
            (self.dir / file).write_text(csv + "\n")

    def measure(self):
        self.warm()
        clocks = {"before": self.calibrate()}
        run_id = self.meta["runId"]
        detailed = self.meta["samples"]
        with ThreadPoolExecutor(max_workers=1) as pool:
            observer = pool.submit(self.monitor) if detailed else None
            try:
                summary = self.k6("measure" if detailed else "control", run_id, self.meta["rate"], 120, STOCK)
                # k6's scenario anchor, not CLI launch or summary time.
                start, _, _ = trace(self.dir / "requests.log", summary, detailed)
                target = start + INPUT_MS + DRAIN_MS + 2500
                remaining = (target - self.stamp("app")) / 1000
                require(-90 <= remaining <= 185, "unexpected k6 scenario clock")
                time.sleep(max(0, remaining))
            finally:
                self.stop.set()
            if observer is not None:
                observer.result(timeout=60)
        clocks["after"] = self.calibrate()
        save(self.dir / "clocks.json", clocks)
        self.export(run_id)
        for service in ("app", "location", "order-postgres", "location-postgres"):
            state = self.docker("inspect", "--format", "{{.State.Running}} {{.State.OOMKilled}} {{.RestartCount}}",
                                self.ids[service])
            require(state == "true false 0", service + " exited or restarted", Violation)
        self.meta["hostLoadEnd"] = os.getloadavg()
        save(self.dir / "manifest.json", self.meta)
        return audit(self.dir)
