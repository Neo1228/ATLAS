#!/usr/bin/env bash
# Commits images into evidence/pr-<pr>/ on the orphan "evidence" branch and prints markdown image lines.
# Images never go into main (.omp experiment-artifact rule); PR bodies link the raw URLs instead.
#
#   publish.sh <pr> <files...>
#
# Works in a throwaway worktree, never touches the caller's checkout, and retries the push when another
# publisher moved the branch. Creates the branch with its README when it does not exist yet.
# Env: EVIDENCE_REMOTE (origin), EVIDENCE_BRANCH (evidence).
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
  name="$(basename "$f" | tr '[:upper:]' '[:lower:]' | tr -c 'a-z0-9._\n-' '-')"
  case "$name" in *.png|*.gif|*.jpg|*.jpeg|*.webp|*.svg) ;; *) ev_die "images only (png/gif/jpg/webp/svg): $f" ;; esac
  (( $(wc -c <"$f") <= 10485760 )) || ev_die "larger than 10 MiB: $f"
  names+=("$name")
done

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
  git -C "$wt" commit -q -m "evidence(pr-$pr): ${names[*]}"
  for attempt in 1 2 3 4 5; do
    if git -C "$wt" push -q "$remote" "HEAD:refs/heads/$branch" 2>/dev/null; then break; fi
    (( attempt < 5 )) || ev_die "push to $branch kept failing"
    git -C "$wt" fetch -q "$remote" "refs/heads/$branch"
    git -C "$wt" rebase -q FETCH_HEAD || ev_die "rebase onto $branch failed (same file changed concurrently?)"
  done
fi

for name in "${names[@]}"; do
  printf '![%s](https://raw.githubusercontent.com/%s/%s/pr-%s/%s)\n' "${name%.*}" "$slug" "$branch" "$pr" "$name"
done
