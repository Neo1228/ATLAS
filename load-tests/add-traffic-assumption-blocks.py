#!/usr/bin/env python3
"""`트래픽 가정` 절이 없는 EXP 문서에 inventory 기반 블록을 넣는다."""

from __future__ import annotations

import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DOCS = ROOT / "docs" / "03-experiments"
AUDIT = DOCS / "traffic-audit-2026-12.jsonl"


def clean(value: str | None) -> str:
    if not value:
        return "-"
    return value.strip().rstrip(".")


def block(row: dict) -> str:
    rate = clean(row.get("rate"))
    vus = clean(row.get("vus"))
    duration = clean(row.get("duration"))
    dataset = clean(row.get("dataset"))
    profile = clean(row.get("profile"))
    if rate == "-" and vus == "-":
        profile = "S0/P0 (기능·장애)"
        rate = "미해당"
        vus = "미해당"
        formula = "공식 미적용 (부하 0건)"
    else:
        formula = "완료율 = completed / offered; drop = dropped / (completed + dropped)"
    gap = clean(row.get("gap"))
    return "\n".join([
        "## 트래픽 가정",
        "",
        "| 항목 | 값 |",
        "|---|---|",
        f"| 프로필 | {profile} |",
        f"| rate | {rate} |",
        f"| VU/thread | {vus} |",
        f"| duration | {duration} |",
        f"| dataset | {dataset} |",
        f"| 공식 | {formula} |",
        f"| 판정 | EXP 결론 참조 |",
        f"| 한계 | {gap} |",
        "| 출처 | [traffic-scenario-inventory.md](traffic-scenario-inventory.md) |",
        "",
    ])


def main() -> int:
    rows = [json.loads(line) for line in AUDIT.read_text(encoding="utf8").splitlines() if line.strip()]
    changed = 0
    for row in rows:
        if row.get("has_assumption"):
            continue
        path = DOCS / row["file"]
        text = path.read_text(encoding="utf8")
        if "## 트래픽 가정" in text:
            row["has_assumption"] = True
            continue
        parts = text.splitlines()
        insert_at = next((i for i, line in enumerate(parts) if line.startswith("## ")), len(parts))
        # keep the title and existing inventory line before the new block
        prefix = "\n".join(parts[:insert_at]).rstrip() + "\n\n"
        suffix = "\n".join(parts[insert_at:]).lstrip("\n")
        path.write_text(prefix + block(row) + suffix + "\n", encoding="utf8")
        row["has_assumption"] = True
        changed += 1
    AUDIT.write_text("\n".join(json.dumps(row, ensure_ascii=False) for row in rows) + "\n", encoding="utf8")
    print(f"blocks={changed}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
