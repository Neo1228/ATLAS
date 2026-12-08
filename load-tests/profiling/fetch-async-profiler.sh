#!/usr/bin/env bash
# Fetch the pinned async-profiler Linux ARM64 release into an ignored tool directory.
set -euo pipefail
repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
version="${ASPROF_VERSION:-4.0}"
dist="async-profiler-${version}-linux-arm64"
url="https://github.com/async-profiler/async-profiler/releases/download/v${version}/${dist}.tar.gz"
expected="482c142075dd8eeb762627087dd663725631e2747822f4480753e3b5507b3a62"
dest="$repo_root/.local/tools"
mkdir -p "$dest"
if [[ -x "$dest/$dist/bin/asprof" ]]; then
  echo "$dest/$dist"
  exit 0
fi
tmp="$(mktemp "${TMPDIR:-/tmp}/async-profiler.XXXXXX.tar.gz")"
trap 'rm -f "$tmp"' EXIT
curl -fsSL "$url" -o "$tmp"
actual="$(sha256sum "$tmp" | awk '{print $1}')"
[[ "$actual" == "$expected" ]] || { echo "async-profiler sha256 mismatch: $actual" >&2; exit 1; }
tar -xzf "$tmp" -C "$dest"
echo "$dest/$dist"
