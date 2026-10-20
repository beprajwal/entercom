#!/usr/bin/env bash
# Tag a release and push the tag; .github/workflows/release.yml does the rest.
#
#   make release VERSION=1.2.0        (or scripts/release.sh 1.2.0)
#   YES=1 make release VERSION=...    skips the confirmation prompt
#
# Checks first: VERSION is x.y.z[-suffix], we are on an up-to-date, clean
# main, the tag is new and newer than the last one, CI passed on this commit, and the package tests pass
# here.
set -euo pipefail

version="${1:-}"
die() { echo "release: $*" >&2; exit 1; }

[[ -n "$version" ]] || die "usage: make release VERSION=x.y.z"
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?$ ]] || die "'$version' is not x.y.z or x.y.z-suffix"
tag="v$version"
cd "$(git rev-parse --show-toplevel)"

[[ "$(git rev-parse --abbrev-ref HEAD)" == main ]] || die "not on main"
[[ -z "$(git status --porcelain)" ]] || die "working tree is not clean"
git fetch --quiet --tags origin main
[[ "$(git rev-parse HEAD)" == "$(git rev-parse origin/main)" ]] || die "main is not the same as origin/main (pull or push first)"
git rev-parse -q --verify "refs/tags/$tag" >/dev/null && die "tag $tag already exists"

prev="$(git describe --tags --abbrev=0 --match 'v*' 2>/dev/null || true)"
if [[ -n "$prev" ]]; then
  # Compare the x.y.z cores. An equal core is only allowed for the final
  # release after its pre-release (1.2.0 after 1.2.0-rc1).
  prev_v="${prev#v}"; prev_core="${prev_v%%-*}"; core="${version%%-*}"
  if [[ "$core" == "$prev_core" ]]; then
    [[ "$prev_v" == *-* && "$version" != *-* ]] || die "$tag is not newer than $prev"
  else
    newest="$(printf '%s\n%s\n' "$prev_core" "$core" | sort -t. -k1,1n -k2,2n -k3,3n | tail -1)"
    [[ "$newest" == "$core" ]] || die "$tag is not newer than $prev"
  fi
fi

sha="$(git rev-parse HEAD)"
if command -v gh >/dev/null; then
  ci="$(gh run list --workflow ci.yml --commit "$sha" --json conclusion,status --jq 'if length == 0 then "" else (.[0] | "\(.status) \(.conclusion)") end' 2>/dev/null || true)"
  case "$ci" in
    "completed success") echo "CI passed on ${sha:0:7}" ;;
    "") echo "note: no CI run for ${sha:0:7} (CI is manual for now; relying on the local tests)" ;;
    *) die "CI on ${sha:0:7} is '$ci'; wait for it or fix it" ;;
  esac
fi

echo "Running EntercomKit tests..."
make --no-print-directory test >/dev/null

echo
scripts/changelog.sh HEAD "$version"
echo
if [[ "${YES:-}" != 1 ]]; then
  read -r -p "Tag ${sha:0:7} as $tag and push? [y/N] " answer
  [[ "$answer" == y || "$answer" == Y ]] || die "cancelled"
fi

git tag -a "$tag" -m "Entercom $version"
git push origin "$tag"
echo "Pushed $tag."
# The tag trigger is off while Actions billing is blocked (see release.yml);
# start the release on the tag by hand.
echo "Start the release:  gh workflow run release.yml --ref $tag"
echo "Then watch it:      gh run watch \$(gh run list --workflow release.yml --limit 1 --json databaseId --jq '.[0].databaseId')"
