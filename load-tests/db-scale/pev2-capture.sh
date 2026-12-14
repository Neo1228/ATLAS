#!/usr/bin/env bash
# pev2 plan screenshot without a host browser: explain-visual.sh builds the standalone pev2 HTML (a no-op "Chrome" stands in
# for its screenshot step), then a Docker Playwright Chromium renders it at 1600x720.
#
#   pev2-capture.sh <plan.json> <out.png> <title> [query.sql] [tab]
#
# tab: plan (default) or raw. Two-node plans leave most of the plan canvas empty, so a panel that must show the buffer
# numbers uses pev2's Raw tab (the full EXPLAIN JSON including Shared Hit/Read Blocks and I/O timings), clicked by the
# screenshot script instead of drawing anything.
#
# Work files live under $ATLAS_LOCAL/cache/evidence/shots (Colima shares only the home directory with the VM).
source "$(dirname "${BASH_SOURCE[0]}")/../lib/atlas-local.sh"
set -euo pipefail
plan="${1:?plan.json}"; out="${2:?out.png}"; title="${3:?title}"; query="${4:--}"
here="$(cd "$(dirname "$0")" && pwd)"
work="${ATLAS_EVIDENCE_CACHE:-$ATLAS_LOCAL/cache/evidence}/shots"
mkdir -p "$work"
base="$(basename "$out" .png)"
fake="$work/fake-chrome.sh"
printf '#!/bin/bash\nfor a in "$@"; do case "$a" in --screenshot=*) echo x > "${a#--screenshot=}";; esac; done\n' > "$fake"
chmod +x "$fake"
cat > "$work/shot.py" <<'PY'
import sys
from playwright.sync_api import sync_playwright
html, out, tab = sys.argv[1], sys.argv[2], (sys.argv[3] if len(sys.argv) > 3 else "plan")
with sync_playwright() as p:
    b = p.chromium.launch(args=["--no-sandbox"])
    pg = b.new_page(viewport={"width": 1600, "height": 720})
    pg.goto("file://" + html + "?capture")
    if tab == "buffers-crop":
        # Two-node plans fill only the top-left corner of a 1600x720 canvas. Capture the toolbar, the node list on the
        # left and the plan tree as a 1100x430 clip (content only, no empty canvas); the caption says cropped.
        pg.wait_for_selector("text=buffers", timeout=20000)
        pg.get_by_text("buffers", exact=True).first.click()
        pg.wait_for_selector("svg", timeout=20000)
        pg.wait_for_timeout(1800)
        pg.screenshot(path=out, clip={"x": 0, "y": 0, "width": 1100, "height": 430})
        b.close()
        sys.exit(0)
    elif tab == "buffers":
        pg.wait_for_selector("text=buffers", timeout=20000)
        pg.get_by_text("buffers", exact=True).first.click()
        pg.wait_for_selector("svg", timeout=20000)
        pg.wait_for_timeout(1800)
    elif tab == "raw":
        pg.wait_for_selector("text=Raw", timeout=20000)
        pg.get_by_text("Raw", exact=True).first.click()
        pg.wait_for_timeout(1500)
    else:
        pg.wait_for_selector("svg", timeout=20000)
        pg.wait_for_timeout(1500)
    pg.screenshot(path=out)
    b.close()
PY
CHROME="$fake" EXPLAIN_HTML="$work/$base.html" "$here/../evidence/explain-visual.sh" "$plan" "$work/_discard.png" "$query" "$title" >/dev/null
docker run --rm -v "$work:/shots" mcr.microsoft.com/playwright/python:v1.65.0-noble \
  sh -c "pip install -q playwright==1.65.0 >/dev/null 2>&1; python3 /shots/shot.py /shots/$base.html /shots/$base.png ${5:-plan}"
mkdir -p "$(dirname "$out")"
cp "$work/$base.png" "$out"
shasum -a 256 "$out"
