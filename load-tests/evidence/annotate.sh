#!/usr/bin/env bash
# Marks a time window as a Grafana region annotation tagged "fault" and <tag>.
# The atlas-incident dashboard shades every "fault" annotation, so captures show the injected-fault window.
#
#   annotate.sh <tag> <start> <end> <text>
#
# <start>/<end>: epoch seconds, epoch ms, now, now-<n>[smhd], or ISO-8601. Prints the annotation id.
set -euo pipefail
source "$(dirname "$0")/lib.sh"
ev_need curl python3

[[ $# -eq 4 ]] || ev_die "usage: annotate.sh <tag> <start> <end> <text>"
tag="$1"
[[ "$tag" =~ ^[A-Za-z0-9._-]{1,64}$ ]] || ev_die "tag must match [A-Za-z0-9._-]{1,64}: $tag"
start_ms="$(ev_ms "$2")" || exit 1
end_ms="$(ev_ms "$3")" || exit 1
(( end_ms > start_ms )) || ev_die "end must be after start ($2 .. $3)"

body="$(python3 -c '
import json, sys
tag, start, end, text = sys.argv[1:]
tags = ["fault"] if tag == "fault" else ["fault", tag]
print(json.dumps({"time": int(start), "timeEnd": int(end), "tags": tags, "text": text}))
' "$tag" "$start_ms" "$end_ms" "$4")"

response="$(ev_grafana_curl -H 'Content-Type: application/json' -X POST --data "$body" "$GRAFANA_URL/api/annotations")" \
  || ev_die "Grafana rejected the annotation at $GRAFANA_URL (is the stack up?)"
python3 -c 'import json, sys; print(json.load(sys.stdin)["id"])' <<<"$response"
