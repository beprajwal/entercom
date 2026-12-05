#!/usr/bin/env bash
# Factory queue: every open issue with its lane, so a factory pass knows what
# it may build. The lane comes from labels only; triage (the /factory skill)
# is what puts the labels on.
#
#   scripts/factory/queue.sh            # table
#   scripts/factory/queue.sh --json     # machine-readable
#   scripts/factory/queue.sh --lane agent-ready
#
# Lanes, first match wins:
#   external        opened by someone other than the repository owner and not
#                   yet marked `agent-ready` by the owner: its text is untrusted
#   blocked         label `blocked`         waiting on something outside the repo
#   device-test     label `device-test`     done only on real phones; the factory can prepare, never close
#   needs-decision  label `needs-decision`  a person has to choose before any code
#   agent-ready     label `agent-ready`     buildable and verifiable on this Mac
#   untriaged       none of the above
# `pr` is the open pull request whose branch is factory/<number>-…, if any.
set -euo pipefail

format=table
lane=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --json) format=json; shift ;;
    --lane) lane="${2:?--lane needs a name}"; shift 2 ;;
    -h|--help) sed -n '2,19p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

issues="$(gh issue list --state open --limit 300 --json number,title,labels,milestone,updatedAt,author)"
owner="$(gh repo view --json owner --jq .owner.login)"
prs="$(gh pr list --state open --limit 100 --json number,headRefName)"

rows="$(jq -n --argjson issues "$issues" --argjson prs "$prs" --arg lane "$lane" --arg owner "$owner" '
  def lane: [.labels[].name] as $l
    | if   .author.login != $owner and ($l | index("agent-ready") | not) then "external"
      elif $l | index("blocked")        then "blocked"
      elif $l | index("device-test")    then "device-test"
      elif $l | index("needs-decision") then "needs-decision"
      elif $l | index("agent-ready")    then "agent-ready"
      else "untriaged" end;
  [ $issues[] | . as $i | {
      number, title,
      lane: lane,
      author: .author.login,
      external: (.author.login != $owner),
      milestone: (.milestone.title // ""),
      labels: [.labels[].name],
      updated: .updatedAt[:10],
      pr: ([ $prs[] | select(.headRefName | startswith("factory/\($i.number)-")) | .number ] | first)
    } ]
  | map(select($lane == "" or .lane == $lane))
  | sort_by(.lane, .number)')"

if [[ $format == json ]]; then
  echo "$rows"
else
  jq -r '.[] | [ "#\(.number)", .lane, (if .external then "@\(.author)" else "-" end), (if .pr then "PR #\(.pr)" else "-" end), .updated, .title ] | @tsv' <<<"$rows" |
    column -t -s $'\t'
  echo
  jq -r 'group_by(.lane) | map("\(.[0].lane)=\(length)") | join("  ")' <<<"$rows"
fi
