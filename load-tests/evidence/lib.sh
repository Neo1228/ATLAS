# shellcheck shell=bash
# Shared helpers for load-tests/evidence/*.sh. Source it; do not run it.
# Defaults match compose.evidence.yaml so every script talks to the same stack.

EV_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck disable=SC2034  # used by the scripts that source this file
EV_REPO_ROOT="$(cd "$EV_DIR/../.." && pwd)"

: "${EV_GRAFANA_PORT:=23000}"
: "${GRAFANA_URL:=http://127.0.0.1:${EV_GRAFANA_PORT}}"
: "${GRAFANA_USER:=${GRAFANA_ADMIN_USER:-admin}}"
# compose.yaml's local-only default; override when the stack runs with GRAFANA_ADMIN_PASSWORD set.
: "${GRAFANA_PASSWORD:=${GRAFANA_ADMIN_PASSWORD:-local-only-change-me}}"

ev_die() {
  printf '%s: %s\n' "$(basename "$0")" "$*" >&2
  exit 1
}

ev_need() {
  local cmd
  for cmd in "$@"; do
    command -v "$cmd" >/dev/null 2>&1 || ev_die "required command not found: $cmd"
  done
}

# Prints epoch milliseconds for: epoch seconds (10 digits), epoch ms (13 digits), now, now-<n>[smhd],
# or ISO-8601 (2026-11-29T10:15:00+09:00, ...Z; no offset means the local zone).
ev_ms() {
  python3 - "$1" <<'PY' || ev_die "cannot parse time: $1"
import datetime, re, sys, time
v = sys.argv[1].strip()
now = time.time()
m = re.fullmatch(r"now(?:-(\d+)([smhd]))?", v)
if m:
    off = int(m.group(1) or 0) * {"s": 1, "m": 60, "h": 3600, "d": 86400}.get(m.group(2) or "s")
    print(int((now - off) * 1000)); sys.exit(0)
if re.fullmatch(r"\d{13}", v):
    print(int(v)); sys.exit(0)
if re.fullmatch(r"\d{9,10}", v):
    print(int(v) * 1000); sys.exit(0)
try:
    d = datetime.datetime.fromisoformat(v.replace("Z", "+00:00"))
except ValueError:
    sys.exit(1)
if d.tzinfo is None:
    d = d.astimezone()
print(int(d.timestamp() * 1000))
PY
}

ev_grafana_curl() {
  curl -fsS --max-time "${EV_CURL_TIMEOUT:-90}" -u "${GRAFANA_USER}:${GRAFANA_PASSWORD}" "$@"
}

# Headless Chrome screenshot of a URL at a fixed viewport: ev_screenshot <url> <out.png> <width> <height>.
# Fresh throwaway profile each time, so no cookies or logins of the user's browser are used.
ev_screenshot() {
  local url="$1" out="$2" width="$3" height="$4" chrome="${CHROME:-}" c profile out_abs
  if [[ -z "$chrome" ]]; then
    for c in "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome" google-chrome chromium chromium-browser; do
      if command -v "$c" >/dev/null 2>&1 || [[ -x "$c" ]]; then chrome="$c"; break; fi
    done
  fi
  [[ -n "$chrome" ]] || ev_die "Chrome/Chromium not found; set CHROME"
  mkdir -p "$(dirname "$out")"
  out_abs="$(cd "$(dirname "$out")" && pwd)/$(basename "$out")"
  profile="$(mktemp -d "${TMPDIR:-/tmp}/atlas-chrome.XXXXXX")"
  local rc=0
  "$chrome" --headless=new --disable-gpu --hide-scrollbars --no-first-run --no-default-browser-check \
    --disable-background-networking --disable-extensions --disable-sync --user-data-dir="$profile" \
    --blink-settings=preferredColorScheme=1 \
    --window-size="$width,$height" --virtual-time-budget="${EV_CHROME_BUDGET_MS:-15000}" \
    --screenshot="$out_abs" "$url" >/dev/null 2>&1 || rc=$?
  rm -rf "$profile"
  (( rc == 0 )) && [[ -s "$out_abs" ]] || ev_die "headless Chrome failed for $url"
}
