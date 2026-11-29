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
d = datetime.datetime.fromisoformat(v.replace("Z", "+00:00"))
if d.tzinfo is None:
    d = d.astimezone()
print(int(d.timestamp() * 1000))
PY
}

ev_grafana_curl() {
  curl -fsS --max-time "${EV_CURL_TIMEOUT:-90}" -u "${GRAFANA_USER}:${GRAFANA_PASSWORD}" "$@"
}
