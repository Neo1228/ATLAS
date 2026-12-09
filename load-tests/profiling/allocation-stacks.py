#!/usr/bin/env python3
"""JFR ObjectAllocationSample을 thread prefix별 allocation stack으로 집계한다."""

from __future__ import annotations

import argparse
import re
import subprocess
from collections import Counter
from pathlib import Path

WEIGHT = re.compile(r"^\s*weight = ([\d.]+) (kB|MB|GB)")
THREAD = re.compile(r'eventThread = "(.*?)"')
MULTIPLIER = {"kB": 1 / 1024, "MB": 1, "GB": 1024}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("jfr", type=Path)
    parser.add_argument("--jfr-bin", default="jfr")
    parser.add_argument("--thread-prefix", default="atlas-order-inventory-recovery")
    parser.add_argument("--top", type=int, default=12)
    args = parser.parse_args()
    output = subprocess.run([args.jfr_bin, "print", "--events", "jdk.ObjectAllocationSample",
                             "--stack-depth", "64", str(args.jfr)], check=True,
                            capture_output=True, text=True).stdout
    current: dict[str, object] = {}
    weights: Counter[tuple[str, ...]] = Counter()
    counts: Counter[tuple[str, ...]] = Counter()

    def flush() -> None:
        if not current:
            return
        if not str(current.get("thread", "")).startswith(args.thread_prefix):
            current.clear()
            return
        frames = tuple(current.get("frames", ()))
        if frames:
            weights[frames] += float(current.get("weight", 0.0))
            counts[frames] += 1
        current.clear()

    for line in output.splitlines():
        if line.startswith("jdk.ObjectAllocationSample {"):
            flush()
        elif match := WEIGHT.match(line):
            current["weight"] = float(match.group(1)) * MULTIPLIER[match.group(2)]
        elif match := THREAD.search(line):
            current["thread"] = match.group(1)
        elif re.match(r"^\s{4}\S", line) and "stackTrace" not in line:
            current.setdefault("frames", []).append(line.strip())
    flush()

    print(f"thread_prefix={args.thread_prefix}")
    print(f"samples={sum(counts.values())} sampled_mb={sum(weights.values()):.1f}")
    for frames, weight in weights.most_common(args.top):
        print(f"\n{weight:.1f} MB n={counts[frames]}")
        for frame in frames[:12]:
            print(f"  {frame}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
