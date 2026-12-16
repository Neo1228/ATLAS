#!/usr/bin/env python3
"""Opt-in #1333 runner. Only the report phase may operate without a local Docker engine."""
import argparse
import hashlib
import os
import platform
import random
import re
import socket
import subprocess
import sys
from pathlib import Path

from analyze import (
    Invalid,
    Violation,
    audit,
    collector_impact,
    compare,
    read,
    require,
    save,
)
from faults import exercise, junit
from stack import HERE, ROOT, Stack, WarmSaturation, command, identity

BASE = "5d9d63ac27686c341274003c651ff2b2214ff9a0"
JARS = [ROOT / m / "build/libs" / (m + ".jar") for m in ("Atlas-application", "Atlas-inventory-location")]


def sha(file):
    h = hashlib.sha256()
    with file.open("rb") as f:
        for buf in iter(lambda: f.read(1024 * 1024), b""):
            h.update(buf)
    return h.hexdigest()


def hashes():
    return {jar.name: sha(jar) for jar in JARS}


def check_local():
    require(not (os.environ.get("DOCKER_HOST") and os.environ.get("DOCKER_CONTEXT")),
            "choose exactly one local Docker selector")
    endpoint = os.environ.get("DOCKER_HOST") or command(
        ["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"])
    require(endpoint.startswith("unix:///"), "select the local Docker Unix socket")
    require(not command(["docker", "ps", "-q"]), "shared Docker engine is busy; stop no other projects")
    cpu, memory = command(["docker", "info", "--format", "{{.NCPU}} {{.MemTotal}}"]).split()
    require(int(cpu) >= 11 and int(memory) >= 10 * 1024**3, "requires 11 vCPU / 10 GiB or a new preregistration")
    return {"vCPU": int(cpu), "bytes": int(memory), "docker": command(["docker", "version", "--format",
            "{{.Server.Version}}"]), "compose": command(["docker", "compose", "version", "--short"]),
            "machine": platform.machine(), "os": platform.system()}


def source(seed):
    require(not command(["git", "status", "--porcelain"]), "commit or isolate local changes before measurement")
    command(["git", "diff", "--exit-code", BASE, "--", ":(glob)Atlas-*/src/main/**",
             ":(glob)Atlas-*/build.gradle", "build.gradle", "settings.gradle", "gradle"])
    jdk = command(["javac", "-version"])
    require(re.match(r"javac 25([. ]|$)", jdk), "JDK 25 required")
    return {"seed": seed, "commit": command(["git", "rev-parse", "HEAD"]), "baseline": BASE,
                "jars": hashes(), "jdk": jdk, "vm": check_local(), "budgetSeconds": [120, 60], "poll": False, "gate": False}


def build_probe(out):
    classes = out / "classes"
    classes.mkdir()
    manifest = out / "probe.mf"
    manifest.write_text("Manifest-Version: 1.0\nPremain-Class: ProcessProbe\n\n")
    command(["javac", "--release", "25", "-d", str(classes), str(HERE / "ProcessProbe.java")])
    command(["jar", "--create", "--file", str(out / "probe.jar"), "--manifest", str(manifest),
             "-C", str(classes), "."])


def protocol_signature(folder):
    info = read(folder / "manifest.json")
    k6 = read(folder / ("measure-exit.json" if info["samples"] else "control-exit.json"))
    return [info["containers"], info["pgVersion"], info["runtimeJdk"], k6["result"].split()[2:]]


def arm(out, folder, pair, rate, code, *, samples=True, case=None):
    folder.mkdir(parents=True)
    base = read(out / "session.json")
    require(base["jars"] == hashes() and sha(out / "probe.jar") == base["probe"], "jar changed during session")
    require(check_local() == base["vm"], "Docker resource profile changed")
    meta = dict(**base, pair=pair, arm=code, runId=identity(base["seed"], pair, "measure"),
                rate=rate, samples=samples, h2c=case != "fallback", fault=case)
    stack = Stack(folder, meta, out / "probe.jar")
    print(f"{pair} arm={code} rate={rate} probes={samples} {folder.relative_to(out)}", flush=True)
    try:
        stack.enter()
        try:
            result = exercise(stack, case) if case else stack.measure()
        except WarmSaturation as ex:
            if not pair.startswith("pilot-"):
                raise Violation(str(ex)) from ex
            result = {"runId": meta["runId"], "rate": rate, "arm": code, "unstable": ["warm-backlog"]}
            result["warmStates"] = stack.sql("SELECT workflow_state,count(*) "
                                             "FROM order_inventory_reservation_workflow "
                                             "GROUP BY workflow_state ORDER BY workflow_state;")
            save(folder / "warm-saturated.json", result)
            return result
        if case is None:
            machines = out / "matched-resources.json"
            signature = protocol_signature(folder)
            if not machines.exists():
                save(machines, signature)
            require(read(machines) == signature, "image ID, PG version or quota changed")
        require(base["jars"] == hashes(), "jar changed mid-arm")
        save(folder / "report.json", result)
        return result
    finally:
        if stack.owned:
            stack.close()


def paired(out, name, rate, sequence):
    # A monitor/clock failure reruns both in the same order ONCE. A business
    # failure aborts; ordinary backlog, 503s and slow trials remain in the result.
    for index in (1, 2):
        folder = out / name / f"attempt-{index}"
        try:
            reports = []
            for i, code in enumerate(sequence):
                reports.append(arm(out, folder / f"{i+1}-{code}", name, rate, code,
                                   samples=not (name == "overhead" and i == 0)))
            save(folder / "complete.json", {"order": sequence, "rate": rate})
            return reports
        except Invalid as ex:
            folder.mkdir(parents=True, exist_ok=True)
            save(folder / "excluded.json", {"type": "evidence", "reason": str(ex), "order": sequence})
            if index == 2:
                raise
        except Violation as ex:
            save(folder / "failure.json", {"type": "business", "reason": str(ex)})
            raise


def schedule(seed, n):
    require(10 <= n <= 100 and n % 2 == 0, "use an even pair count from 10 to 100")
    order = ["AB", "BA"] * (n // 2)
    random.Random(seed).shuffle(order)
    return order


def pilot(out, rates):
    summary = {"rates": rates, "tried": [], "selected": None}
    save(out / "pilot.json", summary)
    for rate in rates:
        reports = paired(out, f"pilot-{rate}", rate, "AB")
        summary["tried"].append({"rate": rate, "reasons": [r["unstable"] for r in reports]})
        if all(not r["unstable"] for r in reports):
            summary["selected"] = rate
        save(out / "pilot.json", summary)
        if summary["selected"]:
            return
    raise Invalid("no common stable rate; keep pilot, preregister lower rates separately")


def pairs(out, n, seed):
    rate = read(out / "pilot.json")["selected"]
    require(rate and not (out / "assignment.json").exists(), "no stable pilot or assignment already exists")
    sequence = schedule(seed, n)
    save(out / "assignment.json", {"rate": rate, "order": sequence})
    paired(out, "overhead", rate, "AA")
    for index in range(3):
        paired(out, f"noise-{index+1}", rate, "AA")
    for index, order in enumerate(sequence, start=1):
        paired(out, f"pair-{index:02}", rate, order)


def faults(out):
    folder = out / "faults"
    folder.mkdir()
    junit(folder)
    cases = []
    for name in ("normal", "race", "exhaustion", "restart", "fallback"):
        for code in (("B",) if name == "fallback" else ("A", "B")):
            cases.append(arm(out, folder / (name + "-" + code), name, 1, code, case=name))
    save(folder / "complete.json", {"cases": cases, "junit": "passed"})


def collected(out, pair, order, rate):
    complete = list((out / pair).glob("attempt-*/complete.json"))
    require(len(complete) == 1 and read(complete[0]) == {"order": order, "rate": rate},
            f"no unique completed {pair}")
    base = read(out / "session.json")
    results = []
    for i, code in enumerate(order, start=1):
        directory = complete[0].parent / f"{i}-{code}"
        manifest = read(directory / "manifest.json")
        require(all(manifest[k] == v for k, v in base.items()) and manifest["arm"] == code
                and manifest["samples"] == (pair != "overhead" or i != 1)
                and manifest["runId"] == identity(base["seed"], pair, "measure")
                and manifest["rate"] == rate and manifest["h2c"], f"input drift in {pair}")
        if pair.startswith("pilot-") and (directory / "warm-saturated.json").is_file():
            saturated = read(directory / "warm-saturated.json")
            require(saturated["unstable"] == ["warm-backlog"], "missing warmup saturation evidence")
            results.append(saturated)
            continue
        require(protocol_signature(directory) == read(out / "matched-resources.json"),
                "resource profile differs")
        # Reconstruct from raw data instead of trusting a cached aggregate.
        current = audit(directory)
        require(current == read(directory / "report.json"), f"raw evidence changed in {pair}")
        results.append(current)
    return results


def report(out, seed):
    excluded = [{"path": str(p.relative_to(out)), **read(p)} for p in sorted(out.glob("*/attempt-*/excluded.json"))]
    decision = {"decision": "inconclusive", "excluded": excluded, "default": "simple"}
    save(out / "report.json", decision)
    try:
        assignment = read(out / "assignment.json")
        rate, order = assignment["rate"], assignment["order"]
        require(order == schedule(seed, len(order)) and rate == read(out / "pilot.json")["selected"],
                "order differs from preregistration")
        pilot_data = read(out / "pilot.json")
        points = pilot_data["tried"]
        require(points and points[-1]["rate"] == rate and
                [point["rate"] for point in points] == pilot_data["rates"][:len(points)],
                "missing or reordered pilot arms")
        for point in points:
            data = collected(out, f"pilot-{point['rate']}", "AB", point["rate"])
            require(point["reasons"] == [r["unstable"] for r in data]
                    and (point["rate"] == rate) == all(not r["unstable"] for r in data),
                    "pilot classification changed")
        off, on = collected(out, "overhead", "AA", rate)
        controls = [collected(out, f"noise-{i}", "AA", rate) for i in range(1, 4)]
        arms = [collected(out, f"pair-{i:02}", seq, rate) for i, seq in enumerate(order, start=1)]
        decision["overhead"] = collector_impact(off, on)
        decision.update(compare(arms, controls, seed))
        if decision["overhead"]["materialDifference"]:
            decision["warnings"].append("collector control changed latency, completion or saturation")
            decision["decision"] = "inconclusive"
        decision["peakPerConnection"] = max(r["peakOverlapPerPort"] for group in arms for r in group)
        decision["multiplexingObserved"] = any(r["arm"] == "B" and r["peakOverlapPerPort"] > 1
                                                for group in arms for r in group)
        checks = read(out / "faults/complete.json")
        require(checks["junit"] == "passed" and len(checks["cases"]) == 9, "fault controls incomplete")
        decision["faults"] = checks
        decision["source"] = read(out / "session.json")
        save(out / "report.json", decision)
    except (Invalid, Violation, OSError, ValueError, KeyError, TypeError) as ex:
        save(out / "report.json", dict(decision, decision="inconclusive", reason=str(ex)))
        raise
    print(decision["decision"], out / "report.json")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--phase", choices=("pilot", "pairs", "faults", "report"), required=True)
    parser.add_argument("--seed", type=int, default=20261216)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--pairs", type=int, default=10)
    parser.add_argument("--rates", default="300,150,75,50,25")
    args = parser.parse_args()
    out = args.out.resolve()
    allowed = ROOT / ".local/out/issue-1333"
    require(allowed in out.parents, "choose a new subdirectory of this checkout's .local/out/issue-1333")
    if args.phase == "report":
        require(read(out / "session.json")["seed"] == args.seed, "wrong session seed")
        report(out, args.seed)
        return
    os.umask(0o077)
    with socket.socket() as lock:
        lock.bind(("127.0.0.1", 33371))  # bind only; never listen, no stale lock after interruption
        if args.phase == "pilot":
            rates = [int(x) for x in args.rates.split(",")]
            require(rates == sorted(set(rates), reverse=True) and rates and 0 < min(rates) <= max(rates) <= 300,
                    "rates must be unique, in descending order, between 1 and 300")
            session = source(args.seed)
            out.mkdir(parents=True)
            build_probe(out)
            save(out / "session.json", dict(**session, probe=sha(out / "probe.jar")))
            pilot(out, rates)
        else:
            saved = read(out / "session.json")
            require(saved == dict(**source(args.seed), probe=sha(out / "probe.jar")),
                    "session mismatch; start a new pilot")
            if args.phase == "pairs":
                pairs(out, args.pairs, args.seed)
            else:
                faults(out)


if __name__ == "__main__":
    try:
        main()
    except (Invalid, Violation, OSError, KeyError, TypeError, ValueError, RuntimeError,
            subprocess.TimeoutExpired) as exc:
        print(f"Audit incomplete ({type(exc).__name__}): {exc}", file=sys.stderr)
        sys.exit(2)
