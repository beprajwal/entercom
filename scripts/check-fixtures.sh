#!/usr/bin/env bash
# Golden-vector drift check (android spec §3): regenerate fixtures/ from the
# Swift code, fail if anything moved, then run the Kotlin suites against them.
#
#   scripts/check-fixtures.sh
#
# Needs Xcode (swift), JDK 17 and the Android SDK; the defaults below are the
# Homebrew paths and can be overridden from the environment.
set -euo pipefail

repo="$(cd "$(dirname "$0")/.." && pwd)"
export DEVELOPER_DIR="${DEVELOPER_DIR:-/Applications/Xcode.app/Contents/Developer}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export ANDROID_HOME="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"

echo "==> Regenerating fixtures/ from the Swift tests"
ENTERCOM_WRITE_FIXTURES=1 swift test --package-path "$repo/Entercom/Packages/EntercomKit" --filter Fixtures

echo "==> Checking fixtures/ against the checked-in vectors"
if ! git -C "$repo" diff --exit-code --stat -- fixtures/; then
    echo "fixtures/ changed: the Swift wire format moved. Review the diff, commit it, and update the Kotlin port." >&2
    exit 1
fi
if [ -n "$(git -C "$repo" ls-files --others --exclude-standard -- fixtures/)" ]; then
    echo "fixtures/ has new, uncommitted files:" >&2
    git -C "$repo" ls-files --others --exclude-standard -- fixtures/ >&2
    exit 1
fi

echo "==> Kotlin suites against the same vectors"
(cd "$repo/Android" && ./gradlew test --console=plain)
echo "==> fixtures OK"
