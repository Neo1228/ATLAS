#!/usr/bin/env bash
# Appends a section to an existing (also closed) PR body without touching anything above it.
#
#   append-pr-section.sh <pr> <section.md>
#
# 1. fetches the current body byte for byte, 2. builds new = old + blank line + section,
# 3. refuses unless old is an exact prefix of new (only appended lines) and the section's first heading is not
#    already in the body, 4. runs the PR body check of .github/workflows/docs-lint.yml (extracted at run time,
#    like CI) on old and new: new must pass, or fail with no message old did not already have,
# 5. gh pr edit, 6. re-fetches and requires the stored body to equal new.
# Env: DRY_RUN=1 stops after step 4. Files are kept in a temp dir that is printed.
set -euo pipefail
source "$(dirname "$0")/lib.sh"
ev_need gh git node python3

[[ $# -eq 2 ]] || ev_die "usage: append-pr-section.sh <pr> <section.md>"
pr="$1" section="$2"
[[ "$pr" =~ ^[0-9]+$ ]] || ev_die "pr must be a number: $pr"
[[ -s "$section" ]] || ev_die "empty or missing section file: $section"

repo="$(git -C "$EV_REPO_ROOT" remote get-url origin | sed -E 's#^(git@[^:]+:|https?://[^/]+/)##; s#\.git$##')"
work="$(mktemp -d "${TMPDIR:-/tmp}/atlas-pr-$pr.XXXXXX")"
echo "work dir: $work" >&2

fetch_body() {
  local json
  json="$(gh pr view "$pr" --repo "$repo" --json body)" || ev_die "cannot read PR #$pr in $repo"
  python3 -c 'import json, sys; sys.stdout.write(json.loads(sys.argv[1])["body"])' "$json" >"$1"
}
fetch_body "$work/old.md"

python3 - "$work/old.md" "$section" "$work/new.md" <<'PY'
import re, sys
old = open(sys.argv[1], encoding="utf-8", newline="").read()
section = open(sys.argv[2], encoding="utf-8", newline="").read().strip("\n") + "\n"
heading = next((l for l in section.split("\n") if re.match(r"#{1,6} ", l)), None)
if heading is None:
    sys.exit("section has no markdown heading")
if heading.strip() in (l.strip() for l in old.replace("\r\n", "\n").split("\n")):
    sys.exit(f"body already has the heading {heading!r}; refusing to append twice")
sep = "" if old == "" else ("\n" if old.endswith("\n") else "\n\n")
if old.endswith("\n\n"):
    sep = ""
new = old + sep + section
assert new.startswith(old)
open(sys.argv[3], "w", encoding="utf-8", newline="").write(new)
PY

# Only appended lines: old is a byte prefix of new (checked above); show the diff for the log.
diff "$work/old.md" "$work/new.md" | sed -n '1,5p' >&2 || true
removed="$(diff "$work/old.md" "$work/new.md" | grep -c '^<' || true)"
[[ "$removed" -le 1 ]] || ev_die "diff removes or changes $removed existing lines; aborting"

python3 - "$EV_REPO_ROOT/.github/workflows/docs-lint.yml" "$work/body-check.cjs" <<'PY'
import sys
lines = open(sys.argv[1], encoding="utf-8").read().split("\n")
blocks, i = [], 0
while i < len(lines):
    if "<<'NODE'" in lines[i]:
        indent = len(lines[i]) - len(lines[i].lstrip())
        j, body = i + 1, []
        while lines[j].strip() != "NODE":
            body.append(lines[j][indent:])
            j += 1
        blocks.append("\n".join(body))
        i = j
    i += 1
if len(blocks) < 2:
    sys.exit("docs-lint.yml no longer has the PR body check block; update append-pr-section.sh")
open(sys.argv[2], "w", encoding="utf-8").write(blocks[1])
PY

lint() {
  PR_BODY="$(cat "$1")" REPOSITORY="$repo" node "$work/body-check.cjs" >"$1.lint" 2>&1
}
old_ok=0; lint "$work/old.md" || old_ok=$?
new_ok=0; lint "$work/new.md" || new_ok=$?
if (( new_ok != 0 )); then
  if (( old_ok == 0 )); then
    cat "$work/new.md.lint" >&2
    ev_die "the appended section breaks the PR body check (old body passed)"
  fi
  if grep -vxF -f "$work/old.md.lint" "$work/new.md.lint" >/dev/null; then
    cat "$work/new.md.lint" >&2
    ev_die "the appended section adds body-check failures"
  fi
  echo "note: PR #$pr body already failed the body check before this edit (left as is):" >&2
  cat "$work/old.md.lint" >&2
fi

if [[ "${DRY_RUN:-0}" == "1" ]]; then
  echo "DRY_RUN: not editing #$pr; new body at $work/new.md" >&2
  exit 0
fi

gh pr edit "$pr" --repo "$repo" --body-file "$work/new.md" >/dev/null
fetch_body "$work/after.md"
cmp -s "$work/new.md" "$work/after.md" || ev_die "stored body differs from new.md (see $work/after.md)"
echo "appended to #$pr ($(wc -c <"$work/new.md") bytes, verified)"
