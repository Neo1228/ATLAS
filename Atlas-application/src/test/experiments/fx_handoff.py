#!/usr/bin/env python3
"""EXP-229: 같은 두 시험 파일로 격리한 기준선·후보를 교대로 비교한다."""
from __future__ import annotations

import argparse
import csv
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
from statistics import median
import subprocess
import sys
import tarfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[4]
LOCAL = ROOT / ".local"
BASE = "5d9d63ac27686c341274003c651ff2b2214ff9a0"
SEED = 20261216
TESTS = Path("Atlas-application/src/test/java/com/atlas/payment")
FILES = (TESTS / "FxHandoffFixture.java", TESTS / "FxQuoteHandoffIntegrationTest.java")
CLAIMS = ("expired_lookup", "expired_snapshot", "forbidden_order", "unchanged_snapshot",
          "commit_in_budget", "winner_preserved", "normal_fixed", "recovery", "refund_bound",
          "local_no_sql_or_remote", "stale_allowed", "same_order_amount", "one_snapshot")
COMMAND = ["./gradlew", "--no-daemon", "--offline", "--max-workers=2",
           "-Dorg.gradle.java.installations.auto-download=false", "--no-build-cache",
           ":Atlas-application:test", "--rerun-tasks", "--tests", "*FxQuoteHandoffIntegrationTest"]


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def write(path, value):
    with path.open("x", encoding="utf-8") as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2, sort_keys=True)
        stream.write("\n")


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def shell(*command, env=None):
    result = subprocess.run(command, cwd=ROOT, env=env, check=True, stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True)
    return result.stdout.strip()


def archive(sha, target):
    target.mkdir(parents=True, exist_ok=False)
    with subprocess.Popen(["git", "archive", sha], cwd=ROOT, stdout=subprocess.PIPE) as proc:
        with tarfile.open(fileobj=proc.stdout, mode="r|") as stream:
            stream.extractall(target, filter="data")
        require(proc.wait() == 0, f"git archive 실패: {sha}")


def hashes(tree):
    return {f.name: hashlib.sha256((tree / f).read_bytes()).hexdigest() for f in FILES}


def environment():
    tag = os.environ.get("FX_LOCK_TAG", "")
    require(re.fullmatch("issue-1344[a-zA-Z0-9-]*", tag), "FX_LOCK_TAG=issue-1344 전용 잠금 필요")
    require(not any(key.startswith(("ATLAS_GUARD_", "ATLAS_MEASURE_")) for key in os.environ),
            "측정 잠금 경로 또는 판정 조건 재정의 금지")
    home = Path.home()
    allowed = ("PATH", "HOME", "JAVA_HOME", "LANG", "TMPDIR", "USER", "LOGNAME", "SHELL")
    env = {key: os.environ[key] for key in allowed if key in os.environ}
    env.update(FX_LOCK_TAG=tag, FX_HANDOFF="1", FX_SEED=str(SEED), ATLAS_TEST_FORKS="1",
               DOCKER_HOST=f"unix://{home}/.colima/default/docker.sock",
               TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE="/var/run/docker.sock")
    return env


def guard(env):
    root = Path(shell("git", "rev-parse", "--path-format=absolute", "--git-common-dir")).parent
    script = root / ".omp/scripts/measure-lock.sh"
    subprocess.run(["bash", script, "guard", env["FX_LOCK_TAG"]], env=env, check=True)
    return shell("docker", "info", "--format", "{{.ServerVersion}} {{.NCPU}} {{.MemTotal}}", env=env)


def scrub_xml(tree, out):
    xml = tree / "Atlas-application/build/test-results/test/TEST-com.atlas.payment.FxQuoteHandoffIntegrationTest.xml"
    suite = ET.parse(xml).getroot()
    for element in list(suite.iter()):
        for child in list(element):
            if child.tag in {"system-out", "system-err", "properties"}:
                element.remove(child)
        if element.tag in {"failure", "error"}:
            element.attrib.pop("message", None)
            element.text = None
    suite.attrib.pop("hostname", None)
    ET.ElementTree(suite).write(out / "junit.xml", encoding="utf-8", xml_declaration=True)


def run_arm(tree, directory, sha, pair, arm, expected, env):
    directory.mkdir(parents=True, exist_ok=False)
    archive(sha, tree)
    for source in FILES:
        shutil.copyfile(ROOT / source, tree / source)
    require(hashes(tree) == expected, "공통 관찰기 해시 불일치")
    runtime = guard(env)
    launch = env | {"FX_ARM": arm, "FX_OUT": str(directory)}
    manifest = dict(sha=sha, pair=pair, arm=arm, seed=SEED, fixture=expected,
                    jdk=shell("java", "-version", env=launch).splitlines()[0], docker=runtime,
                    postgres="18.6", pool=10, lock_timeout_s=5, statement_timeout_s=30,
                    stale_s=600, ttl_s=60, backoff_s=15, offsets=[30, -30, 0],
                    input_won=17200, rates=["1332.4", "1340"], command=COMMAND)
    write(directory / "manifest.json", manifest)
    print(f"pair={pair} arm={arm} sha={sha}", flush=True)
    with subprocess.Popen(COMMAND, cwd=tree, env=launch, stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, text=True) as proc:
        with (directory / "gradle.log").open("x") as output:
            for line in proc.stdout:
                if re.match(r"^(> Task :[A-Za-z:-]+|BUILD (?:SUCCESSFUL|FAILED)|[0-9]+ tests completed)", line):
                    output.write(line)
            code = proc.wait()
            output.write(f"exit={code}\n")
    scrub_xml(tree, directory)
    require((directory / "decision.json").is_file(), "관찰 중단: DB·컴파일·장벽·시각 오차 확인")
    decision = read(directory / "decision.json")
    # 정합성 위반은 보관하고 비교를 계속한다. 기동·컴파일 오류와 혼동하지 않는다.
    require(code == 0 or (code == 1 and decision["status"] == "violation"), "실험 실행 오류")


def order(pair):
    return ("base", "candidate") if pair % 2 == 1 else ("candidate", "base")


def matrix(args):
    require(args.seed == SEED and args.pairs == 6, "시드 20261216과 교대 6쌍 필요")
    require(args.baseline == BASE, "사전 등록한 기준선 SHA 불일치")
    require(re.fullmatch("[0-9a-f]{40}", args.candidate), "후보 전체 SHA 필요")
    require(not shell("git", "status", "--porcelain"), "커밋하지 않은 변경 존재")
    require(shell("git", "rev-parse", "HEAD") == args.candidate, "후보와 HEAD 불일치")
    require(shell("git", "diff", "--name-only", BASE, args.candidate, "--", "Atlas-payment/src/main"),
            "기준선과 동일한 결제 코드")
    env = environment()
    guard(env)
    expected = hashes(ROOT)
    tree = LOCAL / "tmp/issue-1344" / args.out.name
    require(not tree.exists(), "기존 비교 디렉터리 재사용 금지")
    args.out.mkdir(parents=True, exist_ok=True)
    shas = dict(base=BASE, candidate=args.candidate)
    write(args.out / "experiment.json", dict(seed=SEED, pairs=args.pairs, shas=shas, fixture=expected))
    for pair in range(1, args.pairs + 1):
        for arm in order(pair):
            name = f"{pair:02d}-{arm}"
            run_arm(tree / name, args.out / name, shas[arm], pair, arm, expected, env)
    return report(args.out)


def distribution(numbers):
    values = sorted(numbers)
    require(values, "빈 표본")
    result = {"n": len(values), "min": values[0], "max": values[-1], "median": median(values)}
    for p in (50, 95, 99):
        result[f"p{p}"] = values[math.ceil(len(values) * p / 100) - 1]
    if len(values) <= 12:
        result["values"] = values
    return result


def load_arm(path, spec, pair, arm):
    manifest = read(path / "manifest.json")
    require(manifest["pair"] == pair and manifest["arm"] == arm, "실험 번호·비교군 불일치")
    require(manifest["sha"] == spec["shas"][arm] and manifest["seed"] == SEED, "SHA·시드 불일치")
    require(manifest["fixture"] == spec["fixture"], "공통 관찰기 불일치")
    xml = ET.parse(path / "junit.xml").getroot()
    require(int(xml.get("tests", "0")) == 1 and int(xml.get("skipped", "0")) == 0, "실행 시험 누락")
    decision = read(path / "decision.json")
    require(decision["arm"] == arm and decision["seed"] == SEED, "판정 입력 불일치")
    counts = decision["counts"]
    errors = decision["violations"]
    require(all(counts.get(key, 0) > 0 for key in CLAIMS), "분모 없는 정합성 판정")
    require(all(0 < value <= counts.get(key, 0) for key, value in errors.items()), "위반 집계 불일치")
    require(decision["status"] == ("violation" if errors else "pass"), "판정과 위반 수 불일치")
    require(int(xml.get("errors", "0")) == 0 and int(xml.get("failures", "0")) ==
            int(arm == "candidate" and bool(errors)), "JUnit과 판정 불일치")
    events = [json.loads(line) for line in (path / "events.jsonl").read_text().splitlines()]
    cases = {event["case"].split("-")[0] for event in events if event["event"] == "begin"}
    require(cases == {f"F{index:02d}" for index in range(1, 13)}, "F01~F12 표본 누락")
    require(all(event["arm"] == arm for event in events), "다른 비교군의 이벤트 혼입")
    with (path / "snapshots.csv").open() as stream:
        snapshots = list(csv.DictReader(stream))
    require(snapshots and all(row["committed_at"] for row in snapshots), "고정 시각 미확인")
    times = {}
    nodes = {"1": 0, "2": 0}
    with (path / "calls.csv").open() as stream:
        for row in csv.DictReader(stream):
            name = row["operation"]
            ns = int(row["elapsed_ns"])
            require(ns >= 0, "경과 시간 역행")
            times.setdefault(name, []).append(ns)
            if name == "local":
                nodes[row["node"]] += 1
    require(nodes == {"1": 512, "2": 512} and len(times.get("batch", [])) == 16, "동시 적중 표본 누락")
    require(all(times.get(name) for name in ("lookup", "delegate", "shared_read", "shared_write",
                                              "attempt_lock", "flush")), "SQL 또는 외부 호출 관찰 누락")
    ratios = {key: {"violations": errors.get(key, 0), "n": n, "ratio": errors.get(key, 0) / n}
              for key, n in counts.items()}
    return {"runtime": [manifest["jdk"], manifest["docker"]], "checks": ratios, "errors": errors,
            "ns": {name: distribution(values) for name, values in times.items()},
            "reader_cost": [event for event in events if event["event"] == "reader_cost"]}


def report(out):
    spec = read(out / "experiment.json")
    require(spec["seed"] == SEED and spec["pairs"] == 6 and spec["shas"]["base"] == BASE,
            "사전 등록 조건 불일치")
    arms, diffs, reasons, invalid = {}, [], [], {}
    for pair in range(1, 7):
        try:
            current = {arm: load_arm(out / f"{pair:02d}-{arm}", spec, pair, arm) for arm in order(pair)}
            base, candidate = current["base"], current["candidate"]
            require(base["runtime"] == candidate["runtime"], "실행 자원 불일치")
            before = base["ns"]["local"]["p95"]
            after = candidate["ns"]["local"]["p95"]
            require(before > 0, "기준선 타이머 분해능 미달")
            diffs.append({"pair": pair, "p95_delta_ns": after - before, "p95_ratio": after / before})
            if candidate["errors"]:
                reasons.append(f"{pair}쌍 후보 위반: {sorted(candidate['errors'])}")
            if not base["errors"].get("expired_lookup"):
                reasons.append(f"{pair}쌍 기준선 반례 미관찰")
            arms[pair] = current
        except (OSError, ValueError, KeyError, ET.ParseError) as error:
            invalid[pair] = str(error)
    if invalid:
        reasons.append("무효 쌍 재측정 필요")
    if sum(row["p95_ratio"] > 1.1 for row in diffs) >= 5:
        reasons.append("6쌍 중 5쌍 이상에서 정상 적중 p95가 10% 넘게 악화")
    result = {"status": "hold" if reasons else "eligible", "reasons": reasons, "invalid": invalid,
              "pairs": arms, "delta": diffs}
    if diffs:
        result["delta_ns"] = distribution([row["p95_delta_ns"] for row in diffs])
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 1 if reasons else 0


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="mode", required=True)
    compare = modes.add_parser("matrix")
    compare.add_argument("--baseline", required=True)
    compare.add_argument("--candidate", required=True)
    compare.add_argument("--pairs", type=int, default=6)
    compare.add_argument("--seed", type=int, default=SEED)
    for mode in (compare, modes.add_parser("report")):
        mode.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    args.out = args.out.resolve()
    require(args.out.parent == (LOCAL / "out/issue-1344").resolve(), "워크트리 안의 전용 실행 경로 필요")
    return matrix(args) if args.mode == "matrix" else report(args.out)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except subprocess.CalledProcessError as error:
        print(f"실행 중단: {error.cmd[0]} exit={error.returncode}", file=sys.stderr)
        sys.exit(error.returncode)
    except (OSError, ValueError, ET.ParseError) as error:
        print(f"실험 판정 보류: {error}", file=sys.stderr)
        sys.exit(2)
