# evidence

Orphan branch for images that PR and issue bodies of Neo1228/ATLAS link to. It shares no history with `main`;
evidence images are kept out of `main` on purpose.

- Layout: `pr-<N>/<slug>.png`, one directory per PR.
- Link: `https://raw.githubusercontent.com/Neo1228/ATLAS/evidence/pr-<N>/<slug>.png`.
- Written only by `load-tests/evidence/publish.sh` on `main`. How the images are made (stack, fault
  annotations, panel renders, EXPLAIN visuals) is in `load-tests/evidence/README.md` there.
- No secrets, e-mail addresses, tokens, account ids or home paths in any image; mask them before publishing.
