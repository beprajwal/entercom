#!/usr/bin/env bash
# Factory start: an isolated worktree and branch for one issue, cut from
# origin/main. Prints the worktree path on the last line.
#
#   scripts/factory/start.sh 60          # .claude/worktrees/issue-60 on factory/60-<slug>
#   scripts/factory/start.sh 60 --done   # remove the worktree again (the branch stays)
#
# Run from the main checkout. Reuses the worktree if it already exists.
set -euo pipefail

n="${1:?issue number}"
[[ "$n" =~ ^[0-9]+$ ]] || { echo "issue number, not '$n'" >&2; exit 2; }
main="$(git worktree list --porcelain | sed -n '1s/^worktree //p')"
wt="$main/.claude/worktrees/issue-$n"

if [[ "${2:-}" == "--done" ]]; then
  git -C "$main" worktree remove "$wt"
  echo "removed $wt"
  exit 0
fi

if [[ -d "$wt" ]]; then
  echo "$wt"
  exit 0
fi

title="$(gh issue view "$n" --json title --jq .title)"
slug="$(tr '[:upper:]' '[:lower:]' <<<"$title" | sed -E 's/[^a-z0-9]+/-/g; s/^-+|-+$//g' | cut -c1-40 | sed -E 's/-+$//')"
branch="factory/$n-$slug"

git -C "$main" fetch -q origin main
if git -C "$main" show-ref --verify -q "refs/heads/$branch"; then
  git -C "$main" worktree add -q "$wt" "$branch"
else
  git -C "$main" worktree add -q "$wt" -b "$branch" origin/main
fi
echo "branch $branch" >&2
echo "$wt"
