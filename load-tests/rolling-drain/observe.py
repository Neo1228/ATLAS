"""두 앱의 예약 부하와 교체 관측. 결제 대역과 운영 환경 변수는 전달하지 않는다."""
import argparse
import base64
import contextlib
import http.client
import json
import os
import pathlib
import queue
import re
import secrets
import signal
import subprocess
import threading
import time
from concurrent.futures import ThreadPoolExecutor

from router import Events, Router, digest, request

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
CELLS = ("L0", "L1", "L2", "L3a", "L3b")
CANARY = "/api/products"
READY = "/actuator/health/readiness"


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def execute(command, env=None):
    return subprocess.run(command, env=env, text=True, stdout=subprocess.PIPE, check=True).stdout.strip()


def guard():
    tag = os.environ["DRAIN_GUARD_TAG"]
    require(re.fullmatch(r"drain1337[a-f0-9]{12}", tag), "invalid owner")
    require("ATLAS_MEASURE_NO_DOCKER" not in os.environ, "read-only guard required")
    execute(["docker", "ps", "-q"])
    execute([os.environ["ATLAS_MEASURE_LOCK"], "guard", tag])
    return tag


@contextlib.contextmanager
def database(events):
    tag = guard()
    project = tag + secrets.token_hex(4)
    env = dict(os.environ, DRAIN_DB_PASSWORD=secrets.token_hex(24))
    base = ["docker", "compose", "--env-file", "/dev/null", "-p", project, "-f", str(HERE / "compose.yaml")]

    def compose(*args):
        return execute([*base, *args], env)

    def rows():
        return execute(["docker", "ps", "-a", "--filter", "label=com.docker.compose.project=" + project,
                        "--format", '{{.ID}} {{.Label "atlasexp"}}']).splitlines()

    require(not rows(), "project exists")
    try:
        compose("up", "--pull", "never", "--wait", "--wait-timeout", "90", "-d", "db")
        guard()
        matching = rows()
        require(len(matching) == 1 and matching[0].endswith(" " + tag), "owner label")
        endpoint = compose("port", "db", "5432")
        require(re.fullmatch(r"127[.]0[.]0[.]1:[0-9]+", endpoint), "non-loopback database")
        events.add("database", project=project, port=int(endpoint.split(":")[1]))

        def sql(text):
            return compose("exec", "-T", "db", "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
                           "-U", "atlas_drain", "-d", "atlas_drain", "-c", text)

        yield {
            "ATLAS_DB_URL": "jdbc:postgresql://" + endpoint + "/atlas_drain",
            "ATLAS_DB_USER": "atlas_drain",
            "ATLAS_DB_PASSWORD": env["DRAIN_DB_PASSWORD"],
            "ATLAS_JWT_SIGNING_SECRET": base64.b64encode(secrets.token_bytes(32)).decode(),
            "ATLAS_PAYMENT_PROVIDER": "disabled",
            "DRAIN_MODE": "reservation",
        }, sql
    finally:
        owned = rows()
        if owned:
            require(len(owned) == 1 and owned[0].endswith(" " + tag), "cleanup owner mismatch")
            compose("down", "--timeout", "20")
            require(not rows(), "cleanup failed")


class Node:
    def __init__(self, name, root, config, events):
        self.events = events
        self.name = name
        self.lines = queue.Queue()
        self.entered = threading.Event()
        self.term = False
        app = root / "Atlas-application"
        env = dict(config, DRAIN_CONFIG=(app / "src/main/resources").as_uri() + "/")
        command = [str(pathlib.Path(os.environ["JAVA_HOME"]) / "bin/java"), "-Xmx512m", "-XX:ActiveProcessorCount=2",
                   "-cp", (app / "build/drain/runtime.txt").read_text(), "com.atlas.payment.PaymentDrainNode"]
        self.process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
                                        stderr=subprocess.STDOUT, env=env)
        self.thread = threading.Thread(target=self.watch, daemon=True)
        self.thread.start()
        try:
            record = self.lines.get(timeout=120).split()
            require(len(record) == 4 and record[0] == "READY" and int(record[3]) == self.process.pid, "node identity")
            self.http, self.management = map(int, record[1:3])
            require(self.http != self.management, "separate management port")
            events.add("ready", node=name, port=self.http, management=self.management, pid=self.process.pid)
        except BaseException:
            self.close()
            raise

    def watch(self):
        for raw in self.process.stdout:
            if not raw.startswith("DRAIN "):
                continue
            line = raw[6:].strip()
            kind = line.split(" ", 1)[0]
            if kind in ("READY", "OK", "ERROR"):
                self.lines.put(line)
            elif kind == "ENTER":
                _, seq, request_id = line.split()
                self.events.add("entered", node=self.name, seq=seq, request_id=request_id)
                if seq.startswith("hold_"):
                    self.entered.set()
            elif kind == "WRITE":
                _, seq, status, committed = line.split()
                self.events.add("write", node=self.name, seq=seq, status=int(status), committed=committed == "true")
            elif kind in ("CLOSING", "STATE", "POOL"):
                self.events.add("lifecycle", node=self.name, message=line)
        self.lines.put("EXIT")

    def command(self, command):
        self.process.stdin.write(command + "\n")
        self.process.stdin.flush()
        reply = self.lines.get(timeout=30)
        require(reply.startswith("OK "), "fixture creation failed")
        return reply.split()[1:]

    def probe(self, path=CANARY):
        try:
            status, raw = request(self.management, "GET", READY, timeout=2)
            ready = status == 200 and json.loads(raw).get("status") == "UP"
            status, raw = request(self.http, "GET", path, timeout=2)
            return ready, status == 200 and len(raw) > 0
        except (OSError, http.client.HTTPException, ValueError):
            return False, False

    def sample(self):
        try:
            status, raw = request(self.management, "GET", "/actuator/prometheus", timeout=2)
            if status == 200:
                lines = [s for s in raw.decode().splitlines() if s.startswith(
                    ("process_cpu_", "jvm_gc_pause_seconds_", "hikaricp_connections_pending",
                     "hikaricp_connections_acquire_seconds_", "atlas_payment_recovery_poll_failures"))]
                self.events.add("sample", node=self.name, metrics=lines)
        except (OSError, http.client.HTTPException):
            self.events.add("sample_gap", node=self.name)

    def stop(self, budget):
        require(self.process.poll() is None, "unexpected exit")
        self.term = True
        start = time.monotonic()
        self.events.add("term", node=self.name, budget=budget)
        self.process.terminate()
        forced = False
        try:
            code = self.process.wait(timeout=budget)
        except subprocess.TimeoutExpired:
            forced = True
            self.process.kill()
            code = self.process.wait(timeout=10)
        self.thread.join(timeout=5)
        self.events.add("exit", node=self.name, forced=forced, code=code, seconds=time.monotonic() - start)
        return not forced and code in (0, 143, -signal.SIGTERM)

    def close(self):
        if self.process.poll() is None:
            self.process.stdin.close()
            try:
                self.process.wait(timeout=45)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(timeout=10)
                self.events.add("cleanup_timeout", node=self.name)
        self.thread.join(timeout=5)


def k6(router, folder, prefix, rate, seconds):
    env = {"PATH": os.environ["PATH"], "HOME": str(folder), "K6_NO_USAGE_REPORT": "true",
           "DRAIN_ROUTER": "http://127.0.0.1:" + str(router.port), "DRAIN_PREFIX": prefix,
           "DRAIN_KEY": router.key, "DRAIN_RATE": str(rate), "DRAIN_SECONDS": str(seconds)}
    return subprocess.Popen(["k6", "run", "--quiet", "--no-usage-report", "--no-color", "--summary-export",
                             str(folder / (prefix + ".json")), str(HERE / "traffic.js")], env=env)


def monitor(router, stop):
    while not stop.is_set():
        with router.lock:
            active = router.nodes.copy()
        router.events.add("active", nodes=[node.name for node in active], load=os.getloadavg())
        for node in active:
            node.sample()
        stop.wait(5)


def restore(new, router, broken):
    start = time.monotonic()
    router.events.add("restore", node=new.name)
    successful = attempts = 0
    while time.monotonic() - start < 60:
        attempts += 1
        ready, business = new.probe("/api/missing" if broken else CANARY)
        if ready and business:
            # 관리 응답과 실제 구매자별 예약 조회를 함께 확인한다.
            status, state = router.reserve("w0", "getCanary" + new.name + str(attempts), force=new)
            business = status == 200 and state == "RESERVED"
        router.events.add("canary", node=new.name, ready=ready, business=business, seconds=time.monotonic() - start)
        if broken and ready and not business:
            router.events.add("abort", node=new.name, reason="business")
            return False
        successful = successful + 1 if ready and business else 0
        if successful == 2:
            return True
        time.sleep(3)
    router.events.add("abort", node=new.name, reason="timeout")
    return False


def replace(router, launch, old, survivor, cell, arm, grace, pool):
    negative = cell.startswith("L3")
    held = None
    if negative:
        seq = "hold_13" if cell == "L3a" else "hold_47"
        held = pool.submit(router.reserve, "w0", "getHold", old, seq)
        require(old.entered.wait(timeout=5), "hold barrier")
    if arm == "B1":
        router.route([survivor])
    clean = old.stop(10 if cell == "L3a" else grace)
    if arm == "A":
        router.route([survivor])
    if held:
        status, _ = held.result(timeout=60)
        router.events.add("negative", status=status)
        return None
    if not clean:
        router.events.add("abort", node=old.name, reason="shutdown")
        return None
    new = launch(old.name + "2")
    if not restore(new, router, cell == "L2"):
        return None
    router.route([survivor, new])
    return new


def wait_until(start, offset, proc, router):
    while time.monotonic() - start < offset:
        require(proc.poll() is None, "load ended before replacement")
        if any(e["event"] in {"abort", "loss", "downstream_loss"} or
               (e["event"] == "received" and e["status"] >= 400) for e in router.events.snapshot()):
            router.events.add("abort", reason="client_error")
            return False
        time.sleep(0.1)
    guard()
    return True


def account(sql):
    rows = sql("""
        SELECT b.idempotency_key, b.checkout_id, b.state, o.state, i.quantity
        FROM buyer_checkout b LEFT JOIN purchase_order o USING (checkout_id)
        LEFT JOIN order_item i USING (order_id)
        WHERE b.idempotency_key LIKE 'drain-1337-m%' ORDER BY b.idempotency_key
    """)
    orders = []
    for line in rows.splitlines():
        key, value, state, order_state, quantity = line.split("|")
        orders.append(dict(session=key.split("-")[-1], checkout=digest(value), state=state,
                           order=order_state, quantity=int(quantity or 0)))
    stocks = sql("""
        SELECT initial_capacity, available, reserved, claimed FROM inventory_pool
        WHERE initial_capacity = 1000
    """)
    return dict(orders=orders, stock=list(map(int, stocks.split("|"))), payments=int(sql(
        "SELECT COUNT(*) FROM payment_attempt")), migrations=int(sql(
        "SELECT COUNT(*) FROM flyway_schema_history WHERE success")))


def scenario(opts, cell, arm, pair):
    destination = opts.out / f"{cell}-{pair}-{arm}"
    destination.mkdir()
    events = Events(destination / "events.jsonl")
    root = pathlib.Path(os.environ["DRAIN_BASE"]) if arm == "A" else ROOT
    result = dict(kind="L", cell=cell, arm=arm, pair=pair, seed=opts.seed, rate=opts.rate, seconds=opts.duration,
                  offered=opts.rate * opts.duration, grace=opts.grace, finished=False)
    try:
        with database(events) as (config, sql), contextlib.ExitStack() as stack:
            def launch(name):
                node = Node(name, root, config, events)
                stack.callback(node.close)
                return node

            a, b = launch("A"), launch("B")
            require(all(a.probe()) and all(b.probe()), "readiness")
            router = Router(events)
            stack.callback(router.close)
            router.route([a] if cell == "L0" else [a, b])
            for prefix, count in (("w", 30 * opts.rate), ("m", result["offered"])):
                router.products[prefix] = a.command("sku " + str(1000 if prefix == "m" else count))
                for n in range(count):
                    router.buyers[prefix + str(n)] = a.command("buyer")
            warm = k6(router, destination, "w", opts.rate, 30)
            try:
                result["warm_exit"] = warm.wait(timeout=105)
            finally:
                if warm.poll() is None:
                    warm.terminate()
                    warm.wait(timeout=10)
            warm_metrics = json.loads((destination / "w.json").read_text())["metrics"]
            require(result["warm_exit"] == 0 and "w0" in router.orders
                    and int(warm_metrics.get("reserved", {}).get("count", 0)) == 30 * opts.rate, "warmup")
            guard()
            stop = threading.Event()
            monitor_thread = threading.Thread(target=monitor, args=(router, stop), daemon=True)
            monitor_thread.start()
            proc = k6(router, destination, "m", opts.rate, opts.duration)
            try:
                deadline = time.monotonic() + 15
                while not any(e.get("session") == "m0" for e in events.snapshot()):
                    require(time.monotonic() < deadline and proc.poll() is None, "no main traffic")
                    time.sleep(0.05)
                start = time.monotonic()
                events.add("main")
                with ThreadPoolExecutor(max_workers=1) as pool:
                    if cell != "L0" and wait_until(start, 45, proc, router):
                        replacement = replace(router, launch, a, b, cell, arm, opts.grace, pool)
                        if cell == "L1" and replacement and wait_until(start, 120, proc, router):
                            replace(router, launch, b, replacement, cell, arm, opts.grace, pool)
                result["exit"] = proc.wait(timeout=opts.duration + 80)
                result.update(account(sql))
                guard()
            finally:
                if proc.poll() is None:
                    proc.terminate()
                    proc.wait(timeout=10)
                stop.set()
                monitor_thread.join(timeout=8)
        result["finished"] = True
    finally:
        events.file.close()
        (destination / "result.json").write_text(json.dumps(result))
    from judge import evaluate_load
    verdict = evaluate_load(destination, 60, opts.grace)
    (destination / "verdict.json").write_text(json.dumps(verdict))
    require(verdict["passed"] or arm == "A" and cell != "L0" and verdict["valid"], "stop: " + str(verdict["errors"]))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", type=pathlib.Path, required=True)
    parser.add_argument("--pairs", type=int, default=3)
    parser.add_argument("--seed", type=int, default=1337)
    parser.add_argument("--rate", type=int, default=2)
    parser.add_argument("--duration", type=int, default=180)
    parser.add_argument("--grace", type=int, default=45)
    parser.add_argument("--cells", default=",".join(CELLS))
    opts = parser.parse_args()
    require(opts.out.resolve().is_relative_to(ROOT / ".local/out/issue-1337"), "output location")
    require(opts.seed == 1337 and 1 <= opts.pairs <= 10 and opts.rate in (1, 2)
            and opts.duration == 180 and opts.grace == 45, "unregistered conditions")
    cells = opts.cells.split(",")
    require(cells and len(set(cells)) == len(cells) and set(cells).issubset(CELLS), "unknown cells")
    for cell in cells:
        for pair in range(1, opts.pairs + 1):
            for arm in (("A", "B1") if pair % 2 else ("B1", "A")):
                scenario(opts, cell, arm, pair)


if __name__ == "__main__":
    main()
