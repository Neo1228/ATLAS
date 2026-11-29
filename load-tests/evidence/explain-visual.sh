#!/usr/bin/env bash
# Turns EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) output into a PNG with pev2 (dalibo), rendered locally:
# pinned npm assets (cached, integrity-checked) are inlined with the plan into one standalone HTML file and
# headless Chrome screenshots it. The plan never leaves the machine (no explain.dalibo.com or any other site);
# the page's CSP allows no network or file loads.
#
#   explain-visual.sh <plan.json> <out.png> [query.sql|-] [title]
#
# Env: EXPLAIN_WIDTH (1600), EXPLAIN_HEIGHT (1000), CHROME (Chrome/Chromium binary), EXPLAIN_HTML (also keep
#      the standalone HTML at this path, for opening the interactive plan later),
#      ATLAS_EVIDENCE_CACHE (~/.cache/atlas-evidence; assets are downloaded once and integrity-checked).
set -euo pipefail
source "$(dirname "$0")/lib.sh"
ev_need curl python3 openssl tar

[[ $# -ge 2 && $# -le 4 ]] || ev_die "usage: explain-visual.sh <plan.json> <out.png> [query.sql|-] [title]"
plan="$1" out="$2" query="${3:--}" title="${4:-}"
[[ -f "$plan" ]] || ev_die "no such plan file: $plan"
[[ "$query" == "-" || -f "$query" ]] || ev_die "no such query file: $query"

# name|version|npm integrity|file inside the package
assets=(
  "pev2|1.25.0|sha512-Znxamm312oKWK/1q6XexHUn/a4UkquWh24Pii5VFOcoh2iMOBmrnCi88y4KMQAYhdjOJDC4Zfq3aGUoH34hEUA==|dist/pev2.umd.js dist/pev2.css"
  "vue|3.5.46|sha512-0kW5CgfjMPBqmH158049SaE1muufp+K/ZyrwvSEwrwYky6QB7zL2y8kXfruneKb9O12eh0xAJL6CVSpzb9o0Kg==|dist/vue.global.prod.js"
  "bootstrap|5.3.9|sha512-20cU0rcfw8WdxtVbmfU+xT2EjvVTw9Ror/h1Qvd7DXCujRg8OO9mdBCsmTHdJFf3BuadmBNJtgIuUXsBqSkk/w==|dist/css/bootstrap.min.css"
)
cache="${ATLAS_EVIDENCE_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/atlas-evidence}"
work="$(mktemp -d "${TMPDIR:-/tmp}/atlas-explain.XXXXXX")"
trap 'rm -rf "$work"' EXIT

for entry in "${assets[@]}"; do
  IFS='|' read -r name version integrity files <<<"$entry"
  dir="$cache/$name-$version"
  if [[ ! -f "$dir/.ok" ]]; then
    mkdir -p "$dir"
    tgz="$dir/package.tgz"
    curl -fsSL --max-time 120 -o "$tgz" "https://registry.npmjs.org/$name/-/$name-$version.tgz" \
      || ev_die "cannot download $name@$version from the npm registry"
    actual="sha512-$(openssl dgst -sha512 -binary "$tgz" | openssl base64 -A)"
    [[ "$actual" == "$integrity" ]] || { rm -f "$tgz"; ev_die "integrity mismatch for $name@$version"; }
    tar -xzf "$tgz" -C "$dir"
    rm -f "$tgz"
    touch "$dir/.ok"
  fi
  for f in $files; do cp "$dir/package/$f" "$work/"; done
done

python3 - "$plan" "$query" "$title" "$work" <<'PY'
import html, json, os, sys
plan_path, query_path, title, work = sys.argv[1:]
raw = open(plan_path, encoding="utf-8").read()
try:
    parsed = json.loads(raw)
except ValueError as error:
    sys.exit(f"plan is not JSON (use EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) and psql -XAt): {error}")
if isinstance(parsed, dict):
    parsed = [parsed]
if not (isinstance(parsed, list) and parsed and isinstance(parsed[0], dict) and "Plan" in parsed[0]):
    sys.exit("plan JSON has no top-level Plan node")
query = "" if query_path == "-" else open(query_path, encoding="utf-8").read()
def js(value):
    return json.dumps(value).replace("</", "<\\/")
def asset(name):
    text = open(os.path.join(work, name), encoding="utf-8").read()
    return text.replace("</script", "<\\/script").replace("</style", "<\\/style")
# One self-contained file: assets inlined, so the page needs no file or network access (CSP allows neither).
page = f"""<!doctype html>
<html><head><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline' 'unsafe-eval'; style-src 'unsafe-inline'; img-src data:; font-src data:">
<title>{html.escape(title or 'EXPLAIN')}</title>
<style>{asset('bootstrap.min.css')}</style><style>{asset('pev2.css')}</style>
<style>.capture svg rect, .capture svg foreignObject {{ transition: none !important; }}</style>
<script>if (new URLSearchParams(location.search).has("capture")) document.documentElement.classList.add("capture");</script>
<script>{asset('vue.global.prod.js')}</script><script>{asset('pev2.umd.js')}</script>
</head><body>
<div id="app" class="d-flex flex-column vh-100"><pev2 :plan-source="plan" :plan-query="query" :plan-comment="comment"></pev2></div>
<script>
Vue.createApp({{ data() {{ return {{ plan: {js(json.dumps(parsed, indent=2))}, query: {js(query)}, comment: {js(title)} }}; }} }})
  .component("pev2", pev2.Plan).mount("#app");
</script></body></html>"""
open(os.path.join(work, "index.html"), "w", encoding="utf-8").write(page)
PY

# pev2 moves node boxes into place with a CSS transition (pev2.css: `.ready rect, .ready foreignObject
# {transition: all .2s}`) in the same tick it lays the tree out, while edges (paths) jump straight to their final
# place. Headless Chrome's --screenshot does not wait for CSS transitions, so a capture could land mid-animation:
# boxes still piled where they started, edges already final, shown as overlapping nodes (most visibly with a CTE
# subplan box, #776). `?capture` turns those transitions off for the screenshot only; EXPLAIN_HTML still animates.
ev_screenshot "file://$work/index.html?capture" "$out" "${EXPLAIN_WIDTH:-1600}" "${EXPLAIN_HEIGHT:-1000}"
if [[ -n "${EXPLAIN_HTML:-}" ]]; then cp "$work/index.html" "$EXPLAIN_HTML"; fi
echo "$out"
