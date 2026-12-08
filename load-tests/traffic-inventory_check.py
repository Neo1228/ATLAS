#!/usr/bin/env python3
"""traffic audit JSONL과 inventory 링크의 회귀 검사."""

from __future__ import annotations

import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DOCS = ROOT / "docs" / "03-experiments"
AUDIT = DOCS / "traffic-audit-2026-12.jsonl"
INVENTORY = DOCS / "traffic-scenario-inventory.md"
REQUIRED = {"file", "rate", "vus", "duration", "dataset", "profile", "has_assumption", "gap"}


def main() -> int:
    errors: list[str] = []
    rows = [json.loads(line) for line in AUDIT.read_text(encoding="utf8").splitlines() if line.strip()]
    files = sorted(DOCS.glob("EXP-*.md"))
    names = {path.name for path in files}
    seen: set[str] = set()
    for row in rows:
        missing = REQUIRED - row.keys()
        if missing:
            errors.append(f"{row.get('file')}: missing keys {sorted(missing)}")
        if row["file"] in seen:
            errors.append(f"{row['file']}: duplicate row")
        seen.add(row["file"])
        if row["file"] not in names:
            errors.append(f"{row['file']}: file not found")
        path = DOCS / row["file"]
        if path.exists() and "traffic-scenario-inventory.md" not in path.read_text(encoding="utf8"):
            errors.append(f"{row['file']}: inventory link missing")
    for name in sorted(names - seen):
        errors.append(f"{name}: no audit row")
    text = INVENTORY.read_text(encoding="utf8")
    if "VU 산식" not in text or "재측정 우선순위" not in text:
        errors.append("inventory methodology section missing")
    if errors:
        print("\n".join(errors))
        return 1
    print(f"traffic inventory ok: files={len(files)} rows={len(rows)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
