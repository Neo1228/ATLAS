#!/usr/bin/env python3
"""JFR ObjectAllocationSample을 class와 thread별 weighted MB로 집계한다."""

from __future__ import annotations

import argparse
import re
import subprocess
from collections import Counter, defaultdict
from pathlib import Path

WEIGHT = re.compile(r"^\s*weight = ([\d.]+) (kB|MB|GB)")
CLASS = re.compile(r"objectClass = (.*?)(?: \(classLoader|$)")
THREAD = re.compile(r'eventThread = "(.*?)"')
MULTIPLIER = {"kB": 1 / 1024, "MB": 1, "GB": 1024}
NOISE = ("JFR Recording Scheduler", "C1 CompilerThread", "VM Thread")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("jfr", type=Path)
    parser.add_argument("--jfr-bin", default="jfr")
    parser.add_argument("--noise", action="store_true", help="JFR/VM thread도 포함")
    args = parser.parse_args()
    output = subprocess.run([args.jfr_bin, "print", "--events", "jdk.ObjectAllocationSample",
                             "--stack-depth", "1", str(args.jfr)], check=True,
                            capture_output=True, text=True).stdout
    current: dict[str, object] = {}
    by_class: Counter[str] = Counter()
    by_thread: Counter[str] = Counter()

    def flush() -> None:
        if not current:
            return
        weight = float(current.get("weight", 0.0))
        klass = str(current.get("class", "?"))
        thread = str(current.get("thread", "?"))
        by_class[klass] += weight
        by_thread[thread] += weight
        current.clear()

    for line in output.splitlines():
        if line.startswith("jdk.ObjectAllocationSample {"):
            flush()
        elif match := CLASS.search(line):
            current["class"] = match.group(1).strip()
        elif match := WEIGHT.match(line):
            current["weight"] = float(match.group(1)) * MULTIPLIER[match.group(2)]
        elif match := THREAD.search(line):
            current["thread"] = match.group(1)
    flush()

    print(f"sampled_total_mb={sum(by_class.values()):.1f}")
    print("top_classes_mb")
    for klass, weight in by_class.most_common(20):
        print(f"{weight:.1f}\t{klass}")
    print("top_threads_mb")
    for thread, weight in by_thread.most_common(15):
        if not args.noise and any(noise in thread for noise in NOISE):
            continue
        print(f"{weight:.1f}\t{thread}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
