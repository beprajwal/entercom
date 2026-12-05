#!/usr/bin/env bash
# Factory gate: CI's checks (.github/workflows/ci.yml) on this Mac, before a
# push. Picks the checks from the changed paths the same way the CI `changes`
# job does, runs them, and writes one log per step plus a Markdown summary
# that goes into the PR body. CI on the pull request is still the check that
# counts; this finds the failure first, and covers what Linux cannot (the
# screenshot goldens compare only on macOS).
#
#   scripts/factory/gate.sh                 # checks for what differs from origin/main
#   scripts/factory/gate.sh --base main     # another base
#   scripts/factory/gate.sh --all           # every check, whatever changed
#   scripts/factory/gate.sh --list          # print the plan, run nothing
#   scripts/factory/gate.sh --only android  # one step by name (repeatable)
#
# Checks the checkout it lives in. FACTORY_REPO=<path> points it at another
# worktree (a Dependabot branch, or an issue branch cut before this script
# existed on main).
# Exit status: 0 all ran steps passed, 1 a step failed, 2 usage.
# Device checks (adb, devicectl) are never part of the gate.
set -uo pipefail

repo="${FACTORY_REPO:-$(git -C "$(dirname "$0")" rev-parse --show-toplevel)}"
cd "$repo" || exit 2

export DEVELOPER_DIR="${DEVELOPER_DIR:-/Applications/Xcode.app/Contents/Developer}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"

base="origin/main"
all=false
list=false
only=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --base) base="${2:?--base needs a ref}"; shift 2 ;;
    --all) all=true; shift ;;
    --list) list=true; shift ;;
    --only) only="$only ${2:?--only needs a step name}"; shift 2 ;;
    -h|--help) sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

out="${FACTORY_OUT:-$repo/.claude/factory/gate}"
derived="${DERIVED:-Entercom/build}"

# --- what changed -------------------------------------------------------------
files=""
if ! $all; then
  mb="$(git merge-base "$base" HEAD 2>/dev/null)" || { echo "no merge base with $base" >&2; exit 2; }
  files="$( { git diff --name-only "$mb"; git ls-files --others --exclude-standard; } | sort -u )"
fi
# Docs never trigger a build (same rule as CI).
code="$(grep -vE '(\.md$|^docs/|^LICENSE|^\.github/(dependabot\.yml|pull_request_template\.md)$)' <<<"$files" || true)"
touched() { $all || grep -qE "$1" <<<"$code"; }

# --- the steps ----------------------------------------------------------------
step_apple_tests()   { swift test --package-path Entercom/Packages/EntercomKit; }
step_apple_project() {
  (cd Entercom && xcodegen generate) &&
  git diff --exit-code -- Entercom/Entercom.xcodeproj Entercom/Config || {
    echo "Entercom.xcodeproj or Config/ is out of date: run 'make generate' and commit the result."; return 1; }
}
step_apple_ios() {
  xcodebuild build -project Entercom/Entercom.xcodeproj -scheme Entercom \
    -destination 'generic/platform=iOS' -configuration Debug -derivedDataPath "$derived" \
    CODE_SIGNING_ALLOWED=NO COMPILER_INDEX_STORE_ENABLE=NO -quiet &&
  test -d "$derived/Build/Products/Debug-iphoneos/Entercom.app/PlugIns/EntercomWidgets.appex"
}
step_apple_mac() {
  xcodebuild build -project Entercom/Entercom.xcodeproj -scheme EntercomMac \
    -destination 'generic/platform=macOS' -configuration Debug -derivedDataPath "$derived" \
    CODE_SIGNING_ALLOWED=NO COMPILER_INDEX_STORE_ENABLE=NO -quiet &&
  test -d "$derived/Build/Products/Debug/Entercom.app"
}
step_fixtures()      { scripts/check-fixtures.sh; }
# --continue: one red task (lint, say) must not hide whether the tests pass.
step_android()       { (cd Android && ./gradlew check assembleDebug --continue --console=plain); }
step_android_spike() { (cd spikes/BLEProbeAndroid && ./gradlew assembleDebug testDebugUnitTest --console=plain); }
step_scripts_py()    { python3 -m unittest discover -s scripts/android -p 'test_*.py' -v; }
step_shell() {
  local f rc=0
  while IFS= read -r f; do
    [[ -n "$f" ]] || continue
    bash -n "$f" && echo "ok $f" || rc=1
  done < <(git ls-files 'scripts/*.sh' 'scripts/**/*.sh'; git ls-files --others --exclude-standard 'scripts/*.sh' 'scripts/**/*.sh')
  return $rc
}
step_workflows() {
  ruby -ryaml -e 'ARGV.each { |f| YAML.load_file(f); puts "ok #{f}" }' .github/workflows/*.yml .github/dependabot.yml
}

plan=()
want() { [[ -z "$only" ]] || grep -qw -- "$1" <<<"$only"; }
add()  { want "$1" && plan+=("$1"); }

if touched '^Entercom/'; then
  add apple_tests; add apple_project; add apple_ios; add apple_mac
fi
touched '^fixtures/|^Entercom/Packages/EntercomKit/|^scripts/check-fixtures\.sh$' && add fixtures
[[ -d Android ]] && touched '^Android/|^fixtures/|^scripts/android/' && add android
touched '^spikes/BLEProbeAndroid/' && add android_spike
touched '^scripts/android/.*\.py$' && add scripts_py
touched '^scripts/.*\.sh$' && add shell
touched '^\.github/(workflows/|dependabot\.yml$)' && add workflows

if [[ ${#plan[@]} -eq 0 ]]; then
  echo "gate: nothing to run (docs-only or no changes against $base)"
  mkdir -p "$out"
  printf '### Factory gate\n\nNothing to run: no code paths changed against `%s`.\n' "$base" > "$out/summary.md"
  exit 0
fi
if $list; then printf '%s\n' "${plan[@]}"; exit 0; fi

# --- run ----------------------------------------------------------------------
mkdir -p "$out"
rm -f "$out"/*.log
rows=""
failed=0
for s in "${plan[@]}"; do
  log="$out/$s.log"
  printf '==> %-14s ' "$s"
  start=$SECONDS
  if "step_$s" >"$log" 2>&1; then res=pass; else res=FAIL; failed=1; fi
  secs=$((SECONDS - start))
  echo "$res (${secs}s)  $log"
  note=""
  case "$s" in
    apple_tests) note="$(grep -E 'Test run with [0-9]+ tests' "$log" | tail -1 | sed -E 's/^[^T]*//')" ;;
    android)     note="$(grep -E '^BUILD (SUCCESSFUL|FAILED)' "$log" | tail -1)$(grep -E '^> Task .* FAILED' "$log" | sed -E 's/^> Task //' | tr '\n' ' ' | sed 's/^/; /')" ;;
  esac
  rows="$rows| \`$s\` | $res | ${secs}s | $note |"$'\n'
  [[ $res == FAIL ]] && { echo "---- last lines of $log"; tail -25 "$log"; echo "----"; }
done

{
  echo "### Factory gate"
  echo
  echo "\`scripts/factory/gate.sh\` at \`$(git rev-parse --short HEAD)\`$(git diff --quiet HEAD 2>/dev/null || echo ' + uncommitted changes'), base \`$base\`, $(sw_vers -productName 2>/dev/null) $(sw_vers -productVersion 2>/dev/null)."
  echo
  echo "| Step | Result | Time | Note |"
  echo "|---|---|---|---|"
  printf '%s' "$rows"
  echo
  echo "Host checks only: nothing here ran on a phone."
} > "$out/summary.md"

echo
cat "$out/summary.md"
exit $failed
