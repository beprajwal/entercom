---
name: factory
description: Run the Entercom software factory - triage the GitHub issues, build the ones a Mac can verify, gate, review, open pull requests, and report repository upkeep. Use for "/factory", "work through the issues", "process the backlog", "check the Dependabot PRs", "maintain the repo".
---

# Entercom software factory

One pass takes the open issues from GitHub to reviewed pull requests, and reports what the repository needs. The main session is the foreman: it triages, writes each brief, judges reviews and writes the pull request. Subagents build and review.

`/factory` runs every stage. `/factory triage`, `/factory build <issue>`, `/factory deps` and `/factory maintain` run one.

## Rules that hold in every stage

- **The factory never merges, never closes an issue, never deletes a branch or worktree.** It opens pull requests and reports. A person merges.
- **Host evidence is not device evidence.** The gate runs on this Mac. An issue whose "Done when" names a phone, a radio link, a lock screen or a ride stays open and keeps `device-test`, whatever the host tests say. Say so in the pull request. Never synthesise a fixture or a result to stand in for a device run.
- **One issue, one worktree, one branch, one pull request.** Never build in the main checkout. Never touch a worktree the factory did not create: `../entercom-wt-*` hold a person's work in progress.
- **Scope is the issue.** Something else found on the way becomes a new issue, not an extra commit.
- Project vocabulary and identifiers follow `README.md` and the pull request template: a *loop* has *members*; commit subjects start with the area (`app:`, `core:`, `ble:`, `voice:`, `listen:`, `android:`, `ci:`, `docs:` …).
- Models: builders run on `sonnet`, reviewers on `opus`. The foreman does not review its own builder's code and does not build.

## 1 · Triage

```
scripts/factory/queue.sh
```

Read every `untriaged` issue in full (`gh issue view <n> --comments`), and the spec or plan it cites under `docs/superpowers/`. Give it exactly one lane label:

| Label | Means | Test |
|---|---|---|
| `agent-ready` | The factory may build it | The change and its proof both fit on this Mac: unit tests, host builds, fixtures. The issue says what done is. |
| `device-test` | Needs real phones | "Done when" depends on hardware. Code may already be merged. |
| `needs-decision` | A person must choose first | Shelved, deferred, open design question, or a tracker with nothing left to build. |
| `blocked` | Waiting on something outside the repo | |

An issue with both host work left and a device gate gets `device-test`; if the host part is well defined, open a child issue for it and label that `agent-ready`.

When a label is not obvious from the issue text, add a one-line comment saying why. Do not comment otherwise.

## 2 · Build (each `agent-ready` issue without a pull request)

Independent issues build in parallel, one builder each. Issues that touch the same files go one after the other.

1. `scripts/factory/start.sh <n>` — prints the worktree path (`.claude/worktrees/issue-<n>`, branch `factory/<n>-<slug>`).
2. Write the brief. The foreman reads the code first and decides the approach; the builder should not have to choose a design. A brief holds: the issue text, the files and functions involved, the approach, the tests that must exist and fail before the fix, what is out of scope, and the worktree path.
3. Dispatch the `factory-builder` agent (`model: sonnet`) with the brief.
4. Gate it yourself; do not take the builder's word:
   ```
   <worktree>/scripts/factory/gate.sh
   ```
   A red gate goes back to the same builder with the failing log lines. Three red rounds: stop, label the issue `needs-decision`, comment with what failed.
   If a step is also red on `origin/main`, it is not this branch's failure: note it in the pull request and open an issue for it.
5. Dispatch the `factory-reviewer` agent (`model: opus`) with the worktree path, the issue number and nothing about how the builder approached it. Findings marked *must fix* go back to the builder, then gate again. Disagree with a finding only with a reason you can write in the pull request.
6. Pull request, from the worktree:
   ```
   git push -u origin HEAD
   gh pr create --base main --title "<area>: <what changed>" --body-file <file>
   ```
   Body: the repository template filled in honestly (untick what was not done; "On devices" stays unticked unless a person ran it), `Closes #<n>` only when host evidence is the whole of "Done when" (otherwise `Refs #<n>`), then the contents of `.claude/factory/gate/summary.md`, then anything the reviewer raised that was left alone and why.
7. Leave the worktree in place until the pull request merges.

## 3 · Dependency pull requests

For each open Dependabot pull request:

```
git worktree add .claude/worktrees/pr-<n> origin/<its branch> --detach
FACTORY_REPO=.claude/worktrees/pr-<n> scripts/factory/gate.sh
```

The gate can only parse a workflow file, so for an actions bump also check that each pinned SHA is the tag in its comment: `gh api repos/<owner>/<repo>/commits/<tag> --jq .sha`. Read the release notes in the pull request body for breaking changes in what the project uses. Then comment on the pull request with the gate summary and a one-line verdict: safe to merge, or what broke. Screenshot goldens that move with a Compose bump are a finding, not something to re-record. Remove the `pr-<n>` worktree afterwards (the factory made it).

## 4 · Maintain

```
scripts/factory/maintain.sh
```

Read the report and act only on what the rules allow:

- Run the gate with `--all` on `origin/main` in a throwaway worktree. A red step on main is the first thing to report; open an issue for it (label it by lane) unless one exists.
- Open pull requests that conflict, or have sat for weeks: say so.
- Issues whose text no longer matches the code (a "blocked" reason that has gone, a spec that moved): comment once with the evidence.
- Merged branches and finished worktrees: list the commands from the report. Do not run them.
- Docs that state a status (`README.md` "Status", `docs/android/*-VERIFICATION.md`): if a merge made one wrong, that is an `agent-ready` docs issue.

## 5 · Report

End every pass with: what was triaged and into which lane, pull requests opened (with links), gate results including anything red on main, Dependabot verdicts, what needs a person (merges, decisions, device sessions), and cleanup commands. Lead with what needs a person.

## Running it on a schedule

`scripts/factory/schedule.sh install` adds a daily launchd job that writes the maintenance report to `.claude/factory/report.md` and posts a notification when there is something to triage, build or merge. It runs no agent and changes nothing. A full pass is still `/factory` (or `/loop 1d /factory` in a session left open).
