#!/usr/bin/env bash
# Commits images into evidence/pr-<pr>/ on the orphan "evidence" branch and prints markdown image lines.
# Images never go into main (.omp experiment-artifact rule); PR bodies link the raw URLs instead.
#
#   publish.sh <pr> <files...>
#
# Works in a throwaway worktree, never touches the caller's checkout, and retries the push when another
# publisher moved the branch. Creates the branch with its README when it does not exist yet.
#
# Published names keep their case (only characters outside [A-Za-z0-9._-] become '-'): raw.githubusercontent.com
# is case-sensitive, so lowercasing here made body URLs written from the local name 404. The exact raw URL of
# every file is printed, and after the push each URL is requested and must return 200 with the same bytes
# (retried for up to 60 s because the CDN lags behind the push).
# Blank captures ("No data", single color) are refused before anything is pushed.
# Env: EVIDENCE_REMOTE (origin), EVIDENCE_BRANCH (evidence), EVIDENCE_NO_VERIFY=1 (skip the URL check, e.g. offline
#      or private repo), EVIDENCE_NO_BLANKCHECK=1 (skip the blank check), EVIDENCE_VERIFY_SECONDS (60).
set -euo pipefail
source "$(dirname "$0")/lib.sh"
ev_need git python3

[[ $# -ge 2 ]] || ev_die "usage: publish.sh <pr> <files...>"
pr="$1"; shift
[[ "$pr" =~ ^[0-9]+$ ]] || ev_die "pr must be a number: $pr"
remote="${EVIDENCE_REMOTE:-origin}"
branch="${EVIDENCE_BRANCH:-evidence}"

names=()
for f in "$@"; do
  [[ -f "$f" ]] || ev_die "no such file: $f"
  name="$(basename "$f" | tr -c 'A-Za-z0-9._\n-' '-')"
  case "$name" in *.png|*.gif|*.jpg|*.jpeg|*.webp|*.svg|*.PNG|*.GIF|*.JPG|*.JPEG|*.WEBP|*.SVG) ;; *) ev_die "images only (png/gif/jpg/webp/svg): $f" ;; esac
  (( $(wc -c <"$f") <= 10485760 )) || ev_die "larger than 10 MiB: $f"
  lower="$(printf '%s' "$name" | tr '[:upper:]' '[:lower:]')"
  for prev in ${names[@]+"${names[@]}"}; do
    [[ "$(printf '%s' "$prev" | tr '[:upper:]' '[:lower:]')" != "$lower" ]] || ev_die "two files map to the same name (case-insensitive): $prev, $name"
  done
  names+=("$name")
done

# Refuse blank captures before anything is pushed. The full local checker (.omp/scripts/evidence-check.py, untracked
# harness) runs when present; the fallback below only catches "No data"/single-color images and needs Pillow.
checker=""
for c in "${EVIDENCE_CHECK:-}" "$EV_REPO_ROOT/.omp/scripts/evidence-check.py"; do
  [[ -n "$c" && -f "$c" ]] && { checker="$c"; break; }
done
if [[ "${EVIDENCE_NO_BLANKCHECK:-0}" != 1 ]]; then
  if [[ -n "$checker" ]]; then
    python3 "$checker" "$pr" --files "$@" >&2 || ev_die "evidence-check.py rejected the images (fix the captures, do not publish)"
  else
    python3 - "$@" <<'PY' || ev_die "blank capture refused"
import sys
try:
    from PIL import Image, ImageChops
except ImportError:
    print("publish.sh: Pillow missing, blank-image check skipped", file=sys.stderr); sys.exit(0)
bad = 0
for p in sys.argv[1:]:
    if p.lower().endswith((".svg", ".gif")):
        continue
    try:
        im = Image.open(p).convert("RGB")
    except Exception as e:
        print(f"publish.sh: cannot open {p}: {e}", file=sys.stderr); bad += 1; continue
    w, h = im.size
    bg = max(im.getcolors(w * h), key=lambda c: c[0])[1]          # most common color = background
    mask = ImageChops.difference(im, Image.new("RGB", im.size, bg)).convert("L").point(lambda v: 255 if v > 24 else 0)
    ink = mask.histogram()[255] / (w * h)
    if ink < 0.004:
        print(f"publish.sh: {p}: blank image (ink {ink:.2%})", file=sys.stderr); bad += 1; continue
    body = mask.crop((2, int(h * 0.09), w - 2, h - 2)).getbbox()  # below the panel title row
    if ink < 0.012 and body:
        bw = (body[2] - body[0]) / w; bh = (body[3] - body[1]) / h
        cx = (body[0] + body[2]) / 2 / w; cy = (body[1] + body[3]) / 2 / h + 0.09
        if bw < 0.12 and bh < 0.08 and 0.35 < cx < 0.65 and 0.3 < cy < 0.7:
            print(f'publish.sh: {p}: Grafana "No data" panel (only a title and a small centered label)', file=sys.stderr); bad += 1
sys.exit(1 if bad else 0)
PY
  fi
fi

git_root="$(git -C "$EV_REPO_ROOT" rev-parse --show-toplevel)"
slug="$(git -C "$git_root" remote get-url "$remote" | sed -E 's#^(git@[^:]+:|https?://[^/]+/)##; s#\.git$##')"
[[ "$slug" =~ ^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$ ]] || ev_die "cannot derive owner/repo from remote $remote"

readme() {
  cat <<EOF
# evidence

Orphan branch for images that PR and issue bodies of $slug link to. It shares no history with \`main\`;
evidence images are kept out of \`main\` on purpose.

- Layout: \`pr-<N>/<slug>.png\`, one directory per PR.
- Link: \`https://raw.githubusercontent.com/$slug/$branch/pr-<N>/<slug>.png\`.
- Written only by \`load-tests/evidence/publish.sh\` on \`main\`. How the images are made (stack, fault
  annotations, panel renders, EXPLAIN visuals) is in \`load-tests/evidence/README.md\` there.
- No secrets, e-mail addresses, tokens, account ids or home paths in any image; mask them before publishing.
EOF
}

set +e
git -C "$git_root" ls-remote --exit-code "$remote" "refs/heads/$branch" >/dev/null
remote_state=$?
set -e
if (( remote_state == 2 )); then
  tree="$(readme | git -C "$git_root" hash-object -w --stdin | xargs -I{} printf '100644 blob %s\tREADME.md\n' {} \
    | git -C "$git_root" mktree)"
  root_commit="$(git -C "$git_root" commit-tree "$tree" -m "evidence: start orphan branch for PR evidence images")"
  git -C "$git_root" push -q "$remote" "$root_commit:refs/heads/$branch"
  echo "created orphan branch $branch" >&2
elif (( remote_state != 0 )); then
  ev_die "cannot reach $remote"
fi
git -C "$git_root" fetch -q "$remote" "refs/heads/$branch"
base="$(git -C "$git_root" rev-parse FETCH_HEAD)"

wt="$(mktemp -d "${TMPDIR:-/tmp}/atlas-evidence-publish.XXXXXX")"
cleanup() { git -C "$git_root" worktree remove --force "$wt" >/dev/null 2>&1 || true; rm -rf "$wt"; }
trap cleanup EXIT
git -C "$git_root" worktree add -q --detach "$wt" "$base"

mkdir -p "$wt/pr-$pr"
i=0
for f in "$@"; do
  cp "$f" "$wt/pr-$pr/${names[$i]}"
  i=$((i + 1))
done
git -C "$wt" add "pr-$pr"
if git -C "$wt" diff --cached --quiet; then
  echo "nothing new to publish for pr-$pr" >&2
else
  git -C "$wt" commit -q -m "chore(evidence): PR $pr 증거 이미지 ${#names[@]}장 추가"
  for attempt in 1 2 3 4 5; do
    if git -C "$wt" push -q "$remote" "HEAD:refs/heads/$branch" 2>/dev/null; then break; fi
    (( attempt < 5 )) || ev_die "push to $branch kept failing"
    git -C "$wt" fetch -q "$remote" "refs/heads/$branch"
    git -C "$wt" rebase -q FETCH_HEAD || ev_die "rebase onto $branch failed (same file changed concurrently?)"
  done
fi

urls=()
for name in "${names[@]}"; do
  url="https://raw.githubusercontent.com/$slug/$branch/pr-$pr/$name"
  urls+=("$url")
  printf '![%s](%s)\n' "${name%.*}" "$url"
done

# The URLs above are exactly what a PR body must contain. Prove each one is served (case-exact, same bytes).
if [[ "${EVIDENCE_NO_VERIFY:-0}" != 1 ]]; then
  ev_need curl
  limit="${EVIDENCE_VERIFY_SECONDS:-60}"
  i=0
  for f in "$@"; do
    url="${urls[$i]}"; i=$((i + 1))
    want="$(python3 -c 'import hashlib,sys;print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$f")"
    start=$SECONDS; got=""; code=000
    while :; do
      code="$(curl -sS -L -o "$wt/.verify" -w '%{http_code}' --max-time 30 "$url" 2>/dev/null || echo 000)"
      if [[ "$code" == 200 ]]; then
        got="$(python3 -c 'import hashlib,sys;print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$wt/.verify")"
        [[ "$got" == "$want" ]] && break
      fi
      (( SECONDS - start < limit )) || ev_die "published URL not served as pushed after ${limit}s (HTTP $code${got:+, sha256 $got != $want}): $url"
      sleep 3
    done
    echo "verified HTTP 200 sha256 $want $url" >&2
  done
fi
