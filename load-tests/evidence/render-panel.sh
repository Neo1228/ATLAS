#!/usr/bin/env bash
# Captures one dashboard panel as PNG through grafana-image-renderer (/render/d-solo), at a fixed size.
#
#   render-panel.sh <dashboard-uid> <panelId> <from> <to> <out.png> [vars]
#
# <from>/<to>: same formats as annotate.sh. [vars]: '&'-separated query parameters, usually dashboard
# variables, e.g. 'var-uri=/api/checkouts.*&var-paypal_host=toxiproxy.*'. Values are URL-encoded here.
# Env: RENDER_WIDTH (1000), RENDER_HEIGHT (450), RENDER_THEME (light), RENDER_TZ (Asia/Seoul).
set -euo pipefail
source "$(dirname "$0")/lib.sh"
ev_need curl python3

[[ $# -eq 5 || $# -eq 6 ]] || ev_die "usage: render-panel.sh <dashboard-uid> <panelId> <from> <to> <out.png> [vars]"
uid="$1" panel="$2" out="$5" vars="${6:-}"
[[ "$uid" =~ ^[A-Za-z0-9_-]{1,40}$ ]] || ev_die "bad dashboard uid: $uid"
[[ "$panel" =~ ^[0-9]+$ ]] || ev_die "panelId must be a number: $panel"
from_ms="$(ev_ms "$3")" || exit 1
to_ms="$(ev_ms "$4")" || exit 1
(( to_ms > from_ms )) || ev_die "to must be after from ($3 .. $4)"

query="$(python3 -c '
import sys, urllib.parse
panel, start, end, w, h, theme, tz, extra = sys.argv[1:]
params = [("orgId", "1"), ("panelId", panel), ("from", start), ("to", end), ("width", w), ("height", h),
          ("theme", theme), ("tz", tz), ("timeout", "60")]
for item in filter(None, extra.split("&")):
    key, _, value = item.partition("=")
    params.append((key, value))
print(urllib.parse.urlencode(params))
' "$panel" "$from_ms" "$to_ms" "${RENDER_WIDTH:-1000}" "${RENDER_HEIGHT:-450}" "${RENDER_THEME:-light}" \
  "${RENDER_TZ:-Asia/Seoul}" "$vars")"

mkdir -p "$(dirname "$out")"
tmp="$(mktemp "${out}.XXXXXX")"
trap 'rm -f "$tmp"' EXIT
EV_CURL_TIMEOUT=120 ev_grafana_curl -o "$tmp" "$GRAFANA_URL/render/d-solo/$uid/_?$query" \
  || ev_die "render failed for $uid panel $panel (is grafana-image-renderer up?)"
[[ "$(head -c 4 "$tmp" | od -An -c | tr -d ' ')" == "211PNG" ]] \
  || ev_die "renderer did not return a PNG: $(head -c 200 "$tmp")"
mv "$tmp" "$out"
trap - EXIT
echo "$out"
