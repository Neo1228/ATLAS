#!/usr/bin/env bash
# Capture the HTML produced by async-profiler with a pinned headless Chromium.
# usage: capture-flamegraph.sh <flamegraph.html> <out.png> [width] [height]
set -euo pipefail
[[ $# -ge 2 && $# -le 4 ]] || { echo "usage: $0 <html> <png> [width] [height]" >&2; exit 2; }
html="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
png="$(cd "$(dirname "$2")" && pwd)/$(basename "$2")"
width="${3:-1600}"
height="${4:-1000}"
docker run --rm -v "$(dirname "$html"):/in:ro" -v "$(dirname "$png"):/out" \
  mcr.microsoft.com/playwright@sha256:d25b33f3d4d72b7cdc149823ebe8ced8df5d9cd2ceb543cfc92e1bfac071d2e5 \
  sh -c "npx --yes playwright@1.65.2 screenshot --viewport-size=\"${width},${height}\" --full-page --wait-for-timeout=3000 file:///in/$(basename "$html") /out/$(basename "$png")"
echo "$png"
