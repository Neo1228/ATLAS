#!/usr/bin/env python3
"""감사 JSONL에서 전체 실험 traffic inventory 표 초안을 만든다.

원본: docs/03-experiments/traffic-audit-2026-12.jsonl
재생성: python3 load-tests/generate-traffic-inventory.py
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DOCS = ROOT / "docs" / "03-experiments"
AUDIT = DOCS / "traffic-audit-2026-12.jsonl"
OUT = DOCS / "traffic-scenario-inventory.md"


def title(path: Path) -> str:
    first = path.read_text(encoding="utf8").splitlines()[0]
    return first.lstrip("# ").strip()


def load() -> list[dict]:
    rows = []
    for line in AUDIT.read_text(encoding="utf8").splitlines():
        if line.strip():
            rows.append(json.loads(line))
    return sorted(rows, key=lambda row: row["file"])


def summary(rows: list[dict]) -> list[str]:
    rate = sum(1 for row in rows if not row["rate"])
    vus = sum(1 for row in rows if not row["vus"])
    assumption = sum(1 for row in rows if not row["has_assumption"])
    both = [row for row in rows if row["rate"] and not row["vus"]]
    neither = [row for row in rows if not row["rate"] and not row["vus"]]
    lines = [
        "",
        "## 집계",
        "",
        "| 항목 | 값 |",
        "|---|---:|",
        f"| 실험 파일 | {len(rows)} |",
        f"| rate 미기록 | {rate} |",
        f"| VU/thread 미기록 | {vus} |",
        f"| 가정/공식 절 없음 | {assumption} |",
        f"| rate는 있으나 VU 없음 | {len(both)} |",
        f"| rate와 VU 모두 없음 | {len(neither)} |",
        "",
        "### rate는 있으나 VU가 없는 문서",
        "",
        "| 파일 | rate | gap |",
        "|---|---|---|",
    ]
    lines.extend(f"| [{row['file']}]({row['file']}) | {row['rate']} | {row['gap']} |" for row in both)
    lines.extend([
        "",
        "### rate와 VU가 모두 없는 문서",
        "",
        "- 위 문서는 기능·장애·CI·모델 평가가 많다. `S0/P0`와 `용량 주장 미해당`을 본문에 명시한다.",
        "- 부하 실험인데 두 값이 모두 없으면 표의 gap을 다음 재측정 우선순위로 올린다.",
        "",
        "## VU 산식",
        "",
        "```text",
        "L               = rate × p95_s",
        "preAllocatedVUs = max(1, ceil(L × 1.2))",
        "maxVUs          = max(preAllocatedVUs, ceil(rate × p99_s))",
        "per_generator   = ceil(rate / generators)",
        "polling_vus     = ceil(admitted × poll_interval_s / generators) + 100",
        "```",
        "",
        "- `L`은 Little's law 동시 처리 수다. p50이 아니라 p95/p99를 쓴다.",
        "- `preAllocatedVUs`는 시작 시 미리 만드는 VU다. 부족하면 k6가 `maxVUs`까지 늘린다.",
        "- generator가 N대면 k6의 rate는 전체 rate이고, 각 generator는 `rate/N`을 담당한다.",
        "- polling VU는 admitted 수와 poll 간격으로 정한다. submit VU와 같은 값으로 두지 않는다.",
        "- 문서에 VU만 있고 산식이 없으면 `측정 VU`이며 `산식 VU`가 아니다. 표에서 구분한다.",
        "- 실제 예: EXP-151 `preAllocatedVUs=300`, `maxVUs=6000`; EXP-152/153 `preAllocatedVUs=600`; EXP-060/145/149 `maxVUs=3000`.",
    ])
    return lines


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", default=str(OUT))
    args = parser.parse_args()
    rows = load()
    lines = [
        "# 전체 실험 트래픽·시나리오 inventory",
        "",
        "- 원본 감사: `docs/03-experiments/traffic-audit-2026-12.jsonl`",
        "- 수치: rate, VU/thread, duration, dataset, S/P, 가정 절 유무",
        "- `-`는 원문에서 찾지 못한 값이다. 0이나 추정값이 아니다.",
        "- 측정값과 가정값의 판정은 각 EXP와 [capacity-claim-register](../02-decisions/capacity-claim-register.md)를 따른다.",
        "- 재생성: `python3 load-tests/generate-traffic-inventory.py`",
        "",
        "| 파일 | rate | VU/thread | duration | dataset | S/P | assumption | gap |",
        "|---|---|---|---|---|---|---|---|",
    ]
    for row in rows:
        path = DOCS / row["file"]
        heading = title(path) if path.exists() else row["file"]
        lines.append(
            f"| [{row['file']}]({row['file']}) | {row['rate'] or '-'} | {row['vus'] or '-'} | "
            f"{row['duration'] or '-'} | {row['dataset'] or '-'} | {row['profile'] or '-'} | "
            f"{'yes' if row['has_assumption'] else 'no'} | {row['gap']} |"
        )
    lines.extend(summary(rows))
    Path(args.out).write_text("\n".join(lines) + "\n", encoding="utf8")
    print(f"wrote {args.out} rows={len(rows)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
