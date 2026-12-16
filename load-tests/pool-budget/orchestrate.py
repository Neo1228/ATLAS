"""격리된 AB/BA 교체 실험. 외부 배포 대상, 기존 DB, 사용자 자격 증명은 입력받지 않는다."""

import argparse
import base64
import contextlib
import csv
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
import uuid

from judge import check_case, schedule
from observe import Observer, RECONCILE, read_metrics, read_pooler

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]

# 셸과 Python 하네스가 같은 ATLAS_LOCAL 기본값과 override를 사용한다.
sys.path.insert(0, str(HERE.parent / "lib"))
from atlas_local import path as local_path

BASE = "5d9d63ac27686c341274003c651ff2b2214ff9a0"
NODES = ("old1", "old2", "next")
MAXIMA = {"primary": 10, "reservation-status": 5, "catalog-query": 5}
STOCK = """
INSERT INTO inventory_location_stock
    (fulfillment_location_id,seller_id,sku_id,initial_capacity,available_quantity)
SELECT '00000000-0000-0000-0000-000000000001', md5('seller-1')::uuid,
       'sku-1-' || i || '-' || v, 10000, 10000
FROM generate_series(1,1000) i CROSS JOIN generate_series(1,2) v;
"""
POOLER = """[databases]
atlas = host=db port=5432 dbname=atlas
[pgbouncer]
listen_addr = 0.0.0.0
listen_port = 5432
auth_type = scram-sha-256
auth_file = /budget/users.txt
admin_users = atlas
pool_mode = transaction
max_client_conn = 64
max_db_connections = 24
default_pool_size = 24
max_prepared_statements = 200
"""
EFFECTIVE = """ALTER ROLE atlas IN DATABASE atlas SET statement_timeout='30s';
ALTER ROLE atlas IN DATABASE atlas SET lock_timeout='5s';
ALTER ROLE atlas IN DATABASE atlas SET idle_in_transaction_session_timeout='60s';"""


def now():
    return time.time_ns() // 1_000_000


def require(condition, reason):
    if not condition:
        raise RuntimeError(reason)


def write(path, data):
    with path.open("x") as file:
        json.dump(data, file, indent=2, sort_keys=True, allow_nan=False)
        file.write("\n")


def cmd(*args, env=None, cwd=ROOT, data=None, timeout=60):
    # 런타임 에러 출력에 접속정보·HTTP 본문이 섞일 수 있어 외부 명령은 종류/종료코드만 남긴다.
    try:
        result = subprocess.run(args, cwd=cwd, env=env, input=data, text=True,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    except subprocess.TimeoutExpired:
        raise RuntimeError(f"timeout: {Path(args[0]).name}") from None
    require(result.returncode == 0, f"{Path(args[0]).name}: exit {result.returncode}")
    return result.stdout.strip()


def endpoint():
    require(not os.getenv("DOCKER_HOST"), "select a local Docker context, not DOCKER_HOST")
    name = cmd("docker", "context", "show")
    host = cmd("docker", "context", "inspect", name, "--format", "{{.Endpoints.docker.Host}}")
    # 저장소 공용 lock은 Mac Colima socket을 사용한다. guard와 다른 데몬이면 결과가 안전하지 않다.
    require(host == f"unix://{Path.home()}/.colima/default/docker.sock", "select the repository Colima context")
    cmd("docker", "ps", "-q")
    return name, host, cmd("docker", "info", "--format", "{{.ID}}")


class Lease:
    def __init__(self):
        self.path = os.environ["ATLAS_MEASURE_LOCK"]
        self.tag = "atlas1336-" + secrets.token_hex(6)
        self.context = endpoint()
        self.stopped = threading.Event()
        self.lost = threading.Event()

    def action(self, op, *args):
        env = {k: v for k, v in os.environ.items() if not k.startswith(("ATLAS_MEASURE_", "ATLAS_GUARD_"))}
        env["ATLAS_MEASURE_OWNER_PID"] = str(os.getpid())
        if op in {"acquire", "release"}:
            env["ATLAS_MEASURE_NO_DOCKER"] = "1"
        cmd(self.path, op, self.tag, *args, env=env, timeout=600 if op == "acquire" else 30)

    def guard(self):
        require(not self.lost.is_set() and time.monotonic() < self.expiry and endpoint() == self.context,
                "lost Docker context/lock")
        self.action("guard")

    def heartbeat(self):
        while not self.stopped.wait(45):
            try:
                self.action("heartbeat")
                self.guard()
            except Exception:
                self.lost.set()
                return

    @contextlib.contextmanager
    def hold(self, minutes):
        self.stopped.clear()
        self.lost.clear()
        self.action("acquire", str(minutes))
        self.expiry = time.monotonic() + minutes * 60 - 5
        pulse = threading.Thread(target=self.heartbeat, daemon=True)
        pulse.start()
        try:
            self.guard()
            yield
        finally:
            self.stopped.set()
            pulse.join()
            self.action("release")

    def until(self, deadline):
        while (remaining := deadline - now()) > 0:
            require(not self.lost.wait(min(remaining / 1000, 1)), "lost lock")


def archive(ref, directory):
    directory.mkdir()
    with tempfile.TemporaryFile(dir=directory) as transfer:
        subprocess.run(["git", "archive", ref], check=True, stdout=transfer)
        transfer.seek(0)
        subprocess.run(["tar", "-x", "-C", directory], check=True, stdin=transfer)
    dest = directory / "Atlas-application/src/main/java/com/atlas/application/config/BudgetProbe.java"
    require(not dest.exists(), "probe collision")
    shutil.copyfile(HERE / "BudgetProbe.java", dest)
    location = directory / "Atlas-inventory-location/src/main/java/com/atlas/inventorylocation/config/LocationBudgetProbe.java"
    require(not location.exists(), "location probe collision")
    location.parent.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(HERE / "LocationBudgetProbe.java", location)
    cmd("./gradlew", ":Atlas-application:bootJar", ":Atlas-inventory-location:bootJar", cwd=directory, timeout=1200)
    jars = []
    for module in ("Atlas-application", "Atlas-inventory-location"):
        jar, = [p for p in (directory / module / "build/libs").glob("*.jar") if not p.name.endswith("-plain.jar")]
        jars.append(jar)
    return jars


def inspect_plan(path, work):
    raw = cmd("./gradlew", "-q", ":Atlas-application:poolBudgetPreflight",
              f"--args=--plan {path} --mode warn", cwd=work, timeout=360)
    report = json.loads(raw.splitlines()[-1])
    require(report["inputDigest"] == hashlib.sha256(path.read_bytes()).hexdigest(), "stale plan")
    return report


def plans(out, candidate, args):
    expected = json.loads((HERE / "cases/expected.json").read_text())
    for name, golden in expected.items():
        report = inspect_plan(HERE / f"cases/{name}.json", candidate)
        write(out / f"case-{name}.json", report)
        require(not check_case(report, golden), "preflight golden mismatch")
    write(out / "preflight.json", {"at": now()})
    reports = {}
    for name in args.topologies:
        # 정답표에서 직결 8과 가상 한도 59를 확인한 다음, 별도 위치 DB가 있는 실제 비교군을 다시 계산한다.
        plan = json.loads((HERE / f"cases/{name}.json").read_text())
        plan["groups"] = plan["groups"][:2] + [{"id": "direct", "revision": "L1",
                                               "roleOverrides": {"location": 10}}]
        for phase in plan["phases"]:
            phase["live"]["direct"] = 1
        plan["routes"] = [r for r in plan["routes"] if r["id"] != "direct"]
        plan["routes"].append({"id": "direct", "groups": ["direct"], "roles": ["location"],
                               "target": "inventory", "pooled": False})
        plan["netLimits"].update(app={"same": 60, "split": 45, "pooled": 24}[name], inventory=10)
        path = out / f"plan-{name}.json"
        write(path, plan)
        report = inspect_plan(path, candidate)
        write(out / f"report-{name}.json", report)
        require(report["decision"] == "WITHIN", "normal cell is not admissible")
        reports[name] = report
    return reports


class Stack:
    def __init__(self, args, lease, jars, folder, run, report):
        self.lease, self.args = lease, args
        self.run, self.report = run, report
        self.topology = run["topology"]
        self.databases = ["db", "inventory"] + (["read"] if self.topology == "split" else [])
        self.project = lease.tag + "-" + secrets.token_hex(4)
        self.directory = folder / self.project
        self.out = args.out / run["id"]
        self.out.mkdir()
        for sub in ("clients", "pooler", "edge"):
            (self.directory / sub).mkdir(parents=True)
        self.ids, self.resources, self.events, self.digests = {}, {}, {}, {}
        self.secrets = {
            "PB_DB_PASSWORD": secrets.token_hex(32), "PB_LOCATION": secrets.token_hex(32),
            "PB_JWT": base64.b64encode(secrets.token_bytes(48)).decode(), "PB_SERVICE": secrets.token_hex(32),
        }
        # docker compose에 사용자 .env, COMPOSE_FILE, 기존 프로젝트 이름, 앱 비밀값은 상속하지 않는다.
        self.env = {k: v for k, v in os.environ.items() if k in
                    {"PATH", "HOME", "DOCKER_CONTEXT", "DOCKER_CONFIG", "TMPDIR", "LANG"}}
        self.env.update(self.secrets, PB_PRIVATE=str(self.directory), PB_TAG=lease.tag,
                        PB_USER=f"{os.getuid()}:{os.getgid()}", PB_APP=str(jars[0]), PB_LOCATION_JAR=str(jars[1]),
                        PB_SELLER=str(uuid.UUID(hashlib.md5(b"seller-1", usedforsecurity=False).hexdigest())),
                        PB_CHECKOUTS=str(args.rate * args.seconds // 5), PB_REPORT=str(run["arm"] == "B").lower(),
                        PB_HOST="pooler" if self.topology == "pooled" else "db")
        for i, node in enumerate(NODES, 1):
            self.env[f"PB_READ{i}"] = (f"jdbc:postgresql://read:5432/atlas?ApplicationName={node}&connectTimeout=2"
                                       if self.topology == "split" else "")
        self.compose = ["docker", "compose", "--env-file", "/dev/null", "-p", self.project, "-f", str(HERE / "compose.yaml")]

    def dc(self, *args, timeout=360):
        return cmd(*self.compose, *args, env=self.env, timeout=timeout)

    def up(self, *services, wait=325):
        self.lease.guard()
        self.dc("up", "-d", "--wait", "--wait-timeout", str(wait), *services, timeout=wait + 60)
        for service in services:
            cid = self.dc("ps", "-q", service)
            require(re.fullmatch("[a-f0-9]{12,64}", cid), "container not identified")
            self.ids[service] = cid
            result = cmd("docker", "inspect", "-f",
                         '{{index .Config.Labels "atlasexp"}} {{.HostConfig.NanoCpus}} {{.HostConfig.Memory}} {{.Image}}', cid)
            label, cpus, memory, image = result.split()
            require(label == self.lease.tag, "wrong owner")
            self.resources[service] = {"nanoCpus": int(cpus), "memory": int(memory), "image": image}

    def container_exec(self, service, *args):
        return cmd("docker", "exec", self.ids[service], *args, timeout=10)

    def sql(self, service, query, timeout=15):
        return cmd("docker", "exec", "-i", "-e", "PGAPPNAME=pb-observer", self.ids[service],
                   "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "atlas", "-d", "atlas",
                   data=query, timeout=timeout)

    def pooler(self, sql):
        return cmd("docker", "exec", "-e", "PGPASSWORD", self.ids["db"], "psql",
                   "-Xq", "--csv", "-v", "ON_ERROR_STOP=1", "-h", "pooler", "-U", "atlas", "-d", "pgbouncer",
                   "-c", sql, env={**self.env, "PGPASSWORD": self.secrets["PB_DB_PASSWORD"]}, timeout=10)

    def metrics(self, node):
        response = self.container_exec(node, "bash", "-ec",
            r"exec 3<>/dev/tcp/127.0.0.1/8081; printf 'GET /actuator/prometheus HTTP/1.0\r\n\r\n' >&3; cat <&3")
        require(response.startswith(("HTTP/1.1 200", "HTTP/1.0 200")), "metrics missing")
        return read_metrics(response)

    def allow(self, node):
        # 기동은 수신 허가가 아니다. 물리 풀 상한과 B의 실제 설정 지문을 확인한 뒤에만 edge에 넣는다.
        metrics = self.metrics(node)
        require(all(metrics.get(f"{role}:max") == n for role, n in MAXIMA.items()), "pool maxima mismatch")
        if self.run["arm"] == "B":
            logs = cmd("docker", "logs", self.ids[node])
            matches = re.findall(r"pool_inventory digest=([0-9a-f]{64}) ", logs)
            expected = self.report["inventories"]["new" if node == "next" else "old"]
            require(matches == [expected], "inventory mismatch")
            self.digests[node] = matches[0]
        self.events[f"{node}Ready"] = now()

    def edge(self, nodes):
        table, servers = [], []
        for node in nodes:
            ip = cmd("docker", "inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", self.ids[node])
            require(re.fullmatch(r"[0-9.]+", ip), "unknown node address")
            table.append(f'    "{ip}:8080" {node};')
            servers.append(f"    server {ip}:8080 max_fails=0;")
        path = self.directory / "edge/default.conf"
        temp = path.with_suffix(".tmp")
        temp.write_text("map $upstream_addr $budget_node {\n" + "\n".join(table) + "\n}\n"
                        "upstream atlas {\n" + "\n".join(servers) + "\n}\n"
                        "server { listen 80; access_log off; error_log /dev/null crit;\n"
                        " location / { proxy_pass http://atlas; proxy_next_upstream off;\n"
                        " proxy_read_timeout 6s; add_header X-Budget-Node $budget_node always; } }\n")
        temp.replace(path)
        if "edge" not in self.ids:
            self.up("edge")
        else:
            self.container_exec("edge", "nginx", "-t")
            self.container_exec("edge", "nginx", "-s", "reload")

    def bootstrap(self):
        self.up(*self.databases)
        for db in self.databases:
            self.sql(db, EFFECTIVE)
        self.up("location", "bootstrap")
        require("budget_location maximum=10" in cmd("docker", "logs", self.ids["location"]), "location drift")
        self.events["locationMax"] = 10
        self.dc("stop", "bootstrap")
        seed = (HERE.parent / "seed-catalog-read.sql").read_text()
        self.sql("db", "\\set sellers 1\n\\set products_per_seller 1000\n" + seed, 90)
        self.sql("db", (HERE / "fixture.sql").read_text())
        self.sql("inventory", STOCK)
        if self.topology == "split":
            catalog = cmd("docker", "exec", self.ids["db"], "pg_dump", "-U", "atlas", "-d", "atlas",
                          "--no-owner", "--no-privileges", timeout=90)
            self.sql("read", catalog, 120)
            require(self.sql("read", "SELECT count(*) FROM product") == "1000", "copy incomplete")
        if self.topology == "pooled":
            files = self.directory / "pooler"
            (files / "pgbouncer.ini").write_text(POOLER)
            (files / "users.txt").write_text('"atlas" "' + self.secrets["PB_DB_PASSWORD"] + '"\n')
            self.up("pooler")
            for attempt in range(15):
                try:
                    rows = csv.DictReader(self.pooler("SHOW CONFIG;").splitlines())
                    config = {row["key"]: row["value"] for row in rows}
                    break
                except RuntimeError:
                    if attempt == 14:
                        raise
                    time.sleep(1)
            wanted = {"pool_mode": "transaction", "max_client_conn": "64", "max_db_connections": "24",
                      "default_pool_size": "24", "max_prepared_statements": "200"}
            require(all(config.get(k) == v for k, v in wanted.items()), "pooler configuration drift")
            write(self.out / "pooler.json", wanted)
        self.up("seed", wait=900)
        self.dc("stop", "seed")
        self.events["oldStart"] = now()
        self.up(*NODES[:2])
        for node in NODES[:2]:
            self.allow(node)
        self.edge(NODES[:2])

    def check_buyers(self):
        clients = json.loads((self.directory / "clients/buyers.json").read_text())
        require(len(clients) == int(self.env["PB_CHECKOUTS"]) and len({c["buyer"] for c in clients}) == len(clients),
                "buyer count")
        expiries = [json.loads(base64.urlsafe_b64decode(c["token"].split(".")[1] + "==="))["exp"] for c in clients]
        require(min(expiries) > time.time() + self.args.seconds + 25, "insufficient JWT lifetime")

    def retiring(self):
        if self.topology == "pooled":
            return read_pooler(self)["retiring"]
        return sum(int(self.sql(db, "SELECT count(*) FROM pg_stat_activity WHERE application_name='old1'"))
                   for db in self.databases if db != "inventory")

    def rollout(self, start, obs):
        self.lease.until(start + 60_000)
        self.events["nextStart"] = now()
        obs.state = ("overlap", NODES[:2])
        self.up("next", wait=45)
        self.allow("next")
        require(self.retiring() > 0, "no observed overlap")
        obs.state = ("overlap", NODES)
        self.events["admit"] = now()
        self.edge(NODES)
        require(now() < start + 120_000, "no three-node window")
        self.lease.until(start + 120_000)
        self.events["exclude"] = now()
        self.edge(NODES[1:])
        # reload 이전의 요청에는 종료 유예. 풀과 세션을 확인하기 전에는 교체 완료로 보지 않는다.
        obs.state = ("overlap", NODES[1:])
        self.lease.guard()
        self.lease.until(self.events["exclude"] + 1_000)
        self.dc("stop", "old1", timeout=70)
        self.events["oldStop"] = now()
        code = int(cmd("docker", "inspect", "-f", "{{.State.ExitCode}}", self.ids["old1"]))
        self.events["oldExit"] = code
        while self.retiring():
            require(now() < start + 280_000, "retiring sessions not released")
            time.sleep(0.3)
        self.events["released"] = now()
        obs.state = ("replaced", NODES[1:])

    def traffic(self, stage, obs=None):
        args = ["run", "--rm", "-T", "traffic", "run", "--quiet", "--log-format", "raw", "--log-output", "stdout",
                "--env", f"PB_STAGE={stage}", "--env", f"PB_RATE={self.args.rate}", "--env", f"PB_SEED={self.args.seed}",
                "--env", f"PB_SECONDS={self.args.seconds}", "/scenario.js"]
        started = threading.Event()
        state = {}
        proc = subprocess.Popen(self.compose + args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, env=self.env, bufsize=1)

        def read():
            with (self.out / f"{stage}.jsonl").open("x") as log:
                for line in proc.stdout:
                    if line.startswith("PB_BEGIN "):
                        state["start"] = int(line.split()[1])
                        started.set()
                    elif line.startswith("PB_END "):
                        state["end"] = json.loads(line.removeprefix("PB_END "))
                    elif line.startswith("PB_SAMPLE "):
                        sample = json.loads(line.removeprefix("PB_SAMPLE "))
                        log.write(json.dumps(sample, allow_nan=False) + "\n")

        reader = threading.Thread(target=read, daemon=True)
        reader.start()
        try:
            require(started.wait(45), "no generator start")
            if obs is not None:
                require(abs(now() - state["start"]) < 2000, "clock skew")
                self.rollout(state["start"], obs)
            require(proc.wait(timeout=self.args.seconds + 60) == 0, "generator failed")
        finally:
            if proc.poll() is None:
                proc.terminate()
                proc.wait(timeout=15)
            reader.join(timeout=15)
        require(not reader.is_alive() and "end" in state, "missing summary")
        write(self.out / f"{stage}.json", state)
        return state

    def run_cell(self):
        self.bootstrap()
        warm = self.traffic("warm")
        require(warm["end"]["dropped"] == 0 and warm["end"]["iterations"] == 60 * self.args.rate, "warmup dropped")
        warm_samples = (self.out / "warm.jsonl").read_text().splitlines()
        require(len(warm_samples) == warm["end"]["iterations"] and
                all(200 <= json.loads(line)["status"] < 300 for line in warm_samples), "invalid warmup response")
        remaining = """SELECT count(*) FROM order_inventory_reservation_workflow
                       WHERE idempotency_key LIKE 'pb-warm-%' AND workflow_state <> 'CANCELLED'"""
        end = now() + 60_000
        while int(self.sql("db", remaining)):
            require(now() < end, "warmup did not drain")
            time.sleep(1)
        require(int(self.sql("db", "SELECT count(*) FROM order_inventory_reservation_workflow "
                             "WHERE idempotency_key LIKE 'pb-warm-%'")) == 6 * self.args.rate, "missing warmup")
        require(self.sql("inventory", "SELECT available_quantity=initial_capacity FROM inventory_location_stock "
                         "WHERE sku_id='sku-1-1000-2'") == "t", "warmup stock was not restored")
        self.check_buyers()
        observer = Observer(self, self.report, self.out)
        observer.start()
        try:
            main = self.traffic("main", observer)
            deadline = main["start"] + (self.args.seconds + 120) * 1000
            self.lease.until(deadline)
            result = json.loads(self.sql("db", RECONCILE.replace(":deadline_ms", str(deadline))))
            result.update(deadline=deadline, collected=now())
            self.lease.guard()
            write(self.out / "ledger.json", result)
        finally:
            observer.finish()
        write(self.out / "events.json", self.events)
        write(self.out / "resources.json", self.resources)
        write(self.out / "runtime.json", {"inputDigest": self.report["inputDigest"], "observed": self.digests})
        self.connection_events(main["start"])
        self.lease.guard()

    def connection_events(self, start):
        for service in self.databases:
            logs = subprocess.run(["docker", "logs", "--timestamps", "--since", str(start // 1000), self.ids[service]],
                                  capture_output=True, text=True, check=True, timeout=30)
            # pg_stat_activity 1초 간격 사이에 생겼다 사라진 연결도 카운트한다. 로그 원문은 폐기.
            with (self.out / f"{service}-connections.jsonl").open("x") as out:
                for line in (logs.stderr + "\n" + logs.stdout).splitlines():
                    kind = "open" if "connection authorized:" in line else "close" if "disconnection:" in line else None
                    if kind:
                        out.write(json.dumps({"at": line.split()[0], "kind": kind,
                                              "observer": "pb-observer" in line}) + "\n")

    def close(self):
        require(endpoint() == self.lease.context, "context changed; manual cleanup required")
        owners = cmd("docker", "ps", "-a", "--filter", f"label=com.docker.compose.project={self.project}",
                     "--format", '{{.Label "atlasexp"}}|{{.ID}}')
        require(all(line.split("|")[0] == self.lease.tag for line in owners.splitlines()), "foreign project")
        for resource in ("network", "volume"):
            names = cmd("docker", resource, "ls", "--filter", f"label=com.docker.compose.project={self.project}",
                        "--format", "{{.Name}}")
            for name in names.splitlines():
                owner = cmd("docker", resource, "inspect", "-f", '{{index .Labels "atlasexp"}}', name)
                require(owner == self.lease.tag, "foreign volume/network")
        self.dc("down", "--volumes", timeout=180)


def artifact_paths(out, local_root=None, home=None):
    """외부 링크나 기존 실행 결과를 덮어쓰지 않고, 실행별 전용 폴더만 선택한다."""
    local = Path(local_root if local_root is not None else local_path())
    allowed_home = Path(home).resolve() if home is not None else Path.home().resolve()
    require(local.is_absolute() and local.resolve() == local and allowed_home in local.parents,
            "ATLAS_LOCAL must be a canonical path inside home for Colima bind mounts")
    require(not local.exists() or local.is_dir(), "ATLAS_LOCAL must be a directory")
    output = Path(out).absolute()
    scratch = local / "tmp" / "issue-1336"
    require(output.parent == local / "out" / "issue-1336"
            and re.fullmatch(r"[A-Za-z0-9_-]+", output.name)
            and output.resolve() == output and not output.exists(),
            "fresh local output directory required")
    require(scratch.resolve() == scratch, "scratch cannot be symlinked")
    return output, scratch


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", required=True, choices=[BASE])
    parser.add_argument("--topologies", required=True)
    parser.add_argument("--seed", type=int, choices=[1336], required=True)
    parser.add_argument("--rate", type=int, choices=[40], required=True)
    parser.add_argument("--seconds", type=int, choices=[180], required=True)
    parser.add_argument("--pairs", type=int, choices=range(3, 11), required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    args.topologies = args.topologies.split(",")
    require(sorted(args.topologies) == ["pooled", "same", "split"], "all three arms are required")
    args.out, scratch = artifact_paths(args.out)
    require(not cmd("git", "status", "--porcelain"), "commit all inputs first")
    sha = cmd("git", "rev-parse", "HEAD")
    cmd("git", "merge-base", "--is-ancestor", args.base, sha)
    lease = Lease()
    args.out.mkdir(parents=True)
    scratch.mkdir(parents=True, exist_ok=True)
    runs = schedule(args.topologies, args.pairs)
    write(args.out / "manifest.json", {"base": args.base, "candidate": sha, "runs": runs, "tag": lease.tag,
                                       "rate": args.rate, "seconds": args.seconds, "seed": args.seed,
                                       "pairs": args.pairs, "topologies": args.topologies})
    with tempfile.TemporaryDirectory(dir=scratch) as work:
        work = Path(work)
        with lease.hold(100):
            jars = {"A": archive(args.base, work / "A"), "B": archive(sha, work / "B")}
            reports = plans(args.out, work / "B", args)
        # heartbeat는 소유자가 살아 있는지만 보증한다(고정 만료 연장 아님). 각 쌍이 끝나면 공용 lock을 반환한다.
        for offset in range(0, len(runs), 2):
            with lease.hold(90):
                for run in runs[offset:offset + 2]:
                    lease.guard()
                    require(cmd("git", "rev-parse", "HEAD") == sha and not cmd("git", "status", "--porcelain"),
                            "input changed during experiment")
                    stack = Stack(args, lease, jars[run["arm"]], work, run, reports[run["topology"]])
                    print(f'{run["id"]}: {stack.project}', flush=True)
                    try:
                        stack.run_cell()
                    finally:
                        stack.close()


if __name__ == "__main__":
    os.umask(0o077)
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    main()
