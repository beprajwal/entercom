#!/usr/bin/env bash
# Markdown changelog for a release: the commits since the previous v* tag,
# grouped by their conventional prefix ("app: ...", "core: ...", "ble: ...").
#
#   scripts/changelog.sh [<ref>] [<version>]   # default HEAD; e.g. scripts/changelog.sh v0.2.0
#
# <version> defaults to <ref> without its "v". A final release (no -suffix)
# covers everything since the previous final release, skipping its
# pre-releases; a pre-release covers the changes since the previous tag.
#
# A subject with several prefixes ("app, locked: ...") is listed under the
# first and shows the others. Subjects without a prefix land under "other".
# Merge commits are skipped.
set -euo pipefail

ref="${1:-HEAD}"
version="${2:-${ref#v}}"
exclude=()
[[ "$version" != *-* ]] && exclude=(--exclude 'v*-*')
prev="$(git describe --tags --abbrev=0 --match 'v*' "${exclude[@]+"${exclude[@]}"}" "${ref}^" 2>/dev/null || true)"
range="${prev:+${prev}..}${ref}"

if [[ -n "$prev" ]]; then
  echo "Changes since ${prev}."
else
  echo "First release: every change so far."
fi
echo

# Known areas first, in this order; anything else follows alphabetically.
order="app core ble mpc voice loop listen locked widgets android ci build docs chore"

git log --no-merges --format='%h%x09%s' "$range" | awk -F'\t' -v order="$order" '
  {
    sha = $1; subject = $2; group = "other"; text = subject; also = ""
    # prefix = up to the first ": ", made of lower-case words, digits, "-", "/", ", "
    if (match(subject, /^[a-z0-9][a-z0-9\/._-]*(, *[a-z0-9][a-z0-9\/._-]*)*: /)) {
      prefix = substr(subject, 1, RLENGTH - 2)
      text = substr(subject, RLENGTH + 1)
      n = split(prefix, parts, /, */)
      group = parts[1]
      for (i = 2; i <= n; i++) also = also (i > 2 ? ", " : "") parts[i]
    }
    line = "- " text (also != "" ? " _(" also ")_" : "") " (" sha ")"
    if (!(group in body)) { groups[++ng] = group }
    body[group] = body[group] line "\n"
  }
  END {
    if (ng == 0) { print "_No changes._"; exit }
    nk = split(order, known, " ")
    for (k = 1; k <= nk; k++) if (known[k] in body) { emit(known[k]); done[known[k]] = 1 }
    # the rest, alphabetically, "other" last
    m = 0
    for (g = 1; g <= ng; g++) if (!(groups[g] in done) && groups[g] != "other") rest[++m] = groups[g]
    for (i = 1; i <= m; i++) for (j = i + 1; j <= m; j++) if (rest[j] < rest[i]) { t = rest[i]; rest[i] = rest[j]; rest[j] = t }
    for (i = 1; i <= m; i++) emit(rest[i])
    if ("other" in body) emit("other")
  }
  function emit(g) { printf "### %s\n\n%s\n", g, body[g] }
'
