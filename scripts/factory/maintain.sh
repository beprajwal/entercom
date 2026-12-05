#!/usr/bin/env bash
# Factory maintenance report. Read-only: it changes nothing, and prints the
# command for anything worth cleaning up so a person (or a factory pass that
# was told to) can run it.
#
#   scripts/factory/maintain.sh              # Markdown report on stdout
#   scripts/factory/maintain.sh --notify     # also a macOS notification when something needs attention
#   scripts/factory/maintain.sh --out FILE   # also write the report to FILE
#
# Sections: open pull requests, the issue queue, branches whose pull request
# is merged or closed, worktrees that are finished, CI trigger state.
set -euo pipefail

notify=false
outfile=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --notify) notify=true; shift ;;
    --out) outfile="${2:?--out needs a path}"; shift 2 ;;
    -h|--help) sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

here="$(cd "$(dirname "$0")" && pwd)"
main="$(git -C "$here" worktree list --porcelain | sed -n '1s/^worktree //p')"
cd "$main"
git fetch -q --prune origin

today="$(date +%Y-%m-%d)"
prs="$(gh pr list --state all --limit 500 --json number,title,state,headRefName,author,updatedAt,mergeable,isDraft,isCrossRepository)"
queue="$("$here/queue.sh" --json)"

attention=()
build_report() {
  echo "# Factory maintenance report — $today"
  echo
  echo "## Open pull requests"
  echo
  open="$(jq -r '[.[] | select(.state == "OPEN")] | sort_by(.updatedAt)[] |
    "- #\(.number) \(.title) — `\(.headRefName)`, \(.author.login), updated \(.updatedAt[:10]), \(.mergeable | ascii_downcase)\(if .isDraft then ", draft" else "" end)\(if .isCrossRepository then " — FROM A FORK: review on GitHub, never check out or build locally" else "" end)"' <<<"$prs")"
  echo "${open:-None.}"
  echo
  echo "## Issue queue"
  echo
  jq -r 'group_by(.lane)[] | "- **\(.[0].lane)** (\(length)): " + (map("#\(.number)\(if .pr then " → PR #\(.pr)" else "" end)") | join(", "))' <<<"$queue"
  echo
  echo "## Remote branches with no open pull request"
  echo
  echo "Merged or closed pull request, branch still on origin. Dependabot's are left to Dependabot."
  echo
  stale=""
  while IFS= read -r b; do
    [[ -n "$b" && "$b" != main && "$b" != HEAD && "$b" != dependabot/* ]] || continue
    state="$(jq -r --arg b "$b" '[.[] | select(.headRefName == $b)] | if any(.state == "OPEN") then "OPEN"
      elif any(.state == "MERGED") then "MERGED #\(map(select(.state == "MERGED"))[0].number)"
      elif length > 0 then "CLOSED #\(.[0].number)" else "NO PR" end' <<<"$prs")"
    case "$state" in
      OPEN) ;;
      MERGED*) stale="$stale- \`$b\` — $state: \`git push origin --delete $b\`"$'\n' ;;
      *)       stale="$stale- \`$b\` — $state, $(git rev-list --count "origin/main..origin/$b") commits not on main: check before deleting"$'\n' ;;
    esac
  done < <(git for-each-ref --format='%(refname:lstrip=3)' refs/remotes/origin)
  printf '%s' "${stale:-None.$'\n'}"
  echo
  echo "## Worktrees"
  echo
  wts=""
  while IFS=$'\t' read -r path branch; do
    [[ "$path" != "$main" && -n "$branch" ]] || continue
    ahead="$(git rev-list --count "origin/main..$branch" 2>/dev/null || echo '?')"
    dirty="$(git -C "$path" status --porcelain 2>/dev/null | wc -l | tr -d ' ')"
    merged="$(jq -r --arg b "$branch" 'any(.[]; .headRefName == $b and .state == "MERGED")' <<<"$prs")"
    hint=""
    if [[ "$dirty" == 0 && ( "$merged" == true || "$ahead" == 0 ) ]]; then hint=" — finished: \`git worktree remove '$path'\`"; fi
    wts="$wts- \`$path\` on \`$branch\`: $ahead ahead of main, $dirty uncommitted$hint"$'\n'
  done < <(git worktree list --porcelain | awk '/^worktree /{p=substr($0,10)} /^branch /{b=$2; sub("refs/heads/","",b); print p "\t" b}')
  printf '%s' "${wts:-None.$'\n'}"
  echo
  echo "## CI"
  echo
  if grep -qE '^  (pull_request|push):' .github/workflows/ci.yml; then
    echo "GitHub Actions runs CI on pull requests."
  else
    echo "GitHub Actions CI is manual only (see the header of \`.github/workflows/ci.yml\`). \`scripts/factory/gate.sh\` is the gate."
  fi
}
report="$(build_report)"

echo "$report"
[[ -n "$outfile" ]] && { mkdir -p "$(dirname "$outfile")"; echo "$report" > "$outfile"; }

if $notify; then
  n_untriaged="$(jq '[.[] | select(.lane == "untriaged")] | length' <<<"$queue")"
  n_ready="$(jq '[.[] | select(.lane == "agent-ready" and .pr == null)] | length' <<<"$queue")"
  n_prs="$(jq '[.[] | select(.state == "OPEN")] | length' <<<"$prs")"
  [[ "$n_untriaged" -gt 0 ]] && attention+=("$n_untriaged untriaged")
  [[ "$n_ready" -gt 0 ]] && attention+=("$n_ready ready to build")
  [[ "$n_prs" -gt 0 ]] && attention+=("$n_prs open PRs")
  if [[ ${#attention[@]} -gt 0 ]]; then
    msg="$(IFS=,; echo "${attention[*]}" | sed 's/,/, /g')"
    osascript -e "display notification \"$msg — run /factory\" with title \"Entercom factory\"" >/dev/null 2>&1 || true
  fi
fi
