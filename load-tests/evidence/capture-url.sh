#!/usr/bin/env bash
# Screenshots a local tool page (Jaeger trace, WireMock request log, Mailpit, k6 HTML report) with headless
# Chrome at a fixed viewport. Use it for loopback URLs of the evidence stack; it starts a fresh browser profile.
#
#   capture-url.sh <url> <out.png> [width] [height]
#
# Defaults 1600x1000. EV_CHROME_BUDGET_MS (15000) is the virtual time the page gets to render.
set -euo pipefail
source "$(dirname "$0")/lib.sh"
[[ $# -ge 2 && $# -le 4 ]] || ev_die "usage: capture-url.sh <url> <out.png> [width] [height]"
case "$1" in
  http://127.0.0.1:*|http://localhost:*|file://*) ;;
  *) ev_die "local URLs only (http://127.0.0.1:<port>/..., http://localhost:..., file://...): $1" ;;
esac
ev_screenshot "$1" "$2" "${3:-1600}" "${4:-1000}"
echo "$2"
