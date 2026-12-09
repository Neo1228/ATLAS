#!/usr/bin/env bash
# pev2 plan screenshot without a host browser: explain-visual.sh builds the standalone pev2 HTML (a no-op "Chrome" stands in
# for its screenshot step), then a Docker Playwright Chromium renders it at 1600x720.
#
#   pev2-capture.sh <plan.json> <out.png> <title> [query.sql]
#
# Work files live under ~/.cache/atlas-evidence/shots (Colima shares only the home directory with the VM).
set -euo pipefail
plan="${1:?plan.json}"; out="${2:?out.png}"; title="${3:?title}"; query="${4:--}"
here="$(cd "$(dirname "$0")" && pwd)"
work="${ATLAS_EVIDENCE_CACHE:-$HOME/.cache/atlas-evidence}/shots"
mkdir -p "$work"
base="$(basename "$out" .png)"
fake="$work/fake-chrome.sh"
printf '#!/bin/bash\nfor a in "$@"; do case "$a" in --screenshot=*) echo x > "${a#--screenshot=}";; esac; done\n' > "$fake"
chmod +x "$fake"
cat > "$work/shot.py" <<'PY'
import sys
from playwright.sync_api import sync_playwright
html, out = sys.argv[1], sys.argv[2]
with sync_playwright() as p:
    b = p.chromium.launch(args=["--no-sandbox"])
    pg = b.new_page(viewport={"width": 1600, "height": 720})
    pg.goto("file://" + html + "?capture")
    pg.wait_for_selector("svg", timeout=20000)
    pg.wait_for_timeout(1500)
    pg.screenshot(path=out)
    b.close()
PY
CHROME="$fake" EXPLAIN_HTML="$work/$base.html" "$here/../evidence/explain-visual.sh" "$plan" "$work/_discard.png" "$query" "$title" >/dev/null
docker run --rm -v "$work:/shots" mcr.microsoft.com/playwright/python:v1.65.0-noble \
  sh -c "pip install -q playwright==1.65.0 >/dev/null 2>&1; python3 /shots/shot.py /shots/$base.html /shots/$base.png"
mkdir -p "$(dirname "$out")"
cp "$work/$base.png" "$out"
shasum -a 256 "$out"
