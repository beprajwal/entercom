#!/usr/bin/env bash
# Release notes: how to install each platform, then the changelog.
#
#   scripts/release-notes.sh <version> <build> [<ref>] [<has-android: true|false>]
set -euo pipefail

version="${1:?usage: release-notes.sh <version> <build> [<ref>] [<has-android>]}"
build="${2:?usage: release-notes.sh <version> <build> [<ref>] [<has-android>]}"
ref="${3:-HEAD}"
has_android="${4:-false}"
here="$(cd "$(dirname "$0")" && pwd)"

cat <<EOF2
Entercom ${version} (build ${build}). Offline push-to-talk for a loop of members, phone to phone.

## Install

EOF2

if [[ "$has_android" == true ]]; then
cat <<EOF2
### Android (sideload)

Download \`entercom-android-${version}.apk\`, then with the phone in USB or wireless debugging:

\`\`\`bash
adb install -r entercom-android-${version}.apk
\`\`\`

Or open the APK on the phone and allow "Install unknown apps" for the browser or file manager. A debug build installed from source has a different signature: uninstall it first (\`adb uninstall com.beprajwal.entercom\`). Going back to an older release needs \`adb install -r -d\`.

EOF2
else
cat <<EOF2
### Android

No Android build in this release yet.

EOF2
fi

cat <<EOF2
### macOS (14 or later)

Download \`Entercom-macOS-${version}.zip\`, unzip it and move \`Entercom.app\` to Applications. The app is **not notarized** (no paid Apple account; it is ad-hoc signed), so Gatekeeper blocks the first launch. Either:

- right-click the app → **Open** → **Open** (on macOS 15 and later: try to open it once, then **System Settings → Privacy & Security → Open Anyway**), or
- clear the quarantine flag: \`xattr -dr com.apple.quarantine /Applications/Entercom.app\`

Limitation of this build: without a signing team the app cannot use the keychain, so saving a loop shows **KEYCHAIN NEEDS A SIGNED BUILD**. For full use, build from source with your own (free) Apple ID: \`make install-mac\`.

### iOS (17 or later)

No IPA: an iOS app can't be signed for other people's phones without a paid Apple Developer account. Build from source with Xcode 26 and a free Apple ID:

\`\`\`bash
git checkout v${version}
make install-ios DEVICE=<device UDID>   # xcrun devicectl list devices
\`\`\`

Set your own team with \`TEAM=<team id>\` (Xcode → Settings → Accounts). Free-team installs expire after 7 days; run it again to renew.

## Changes

EOF2

"$here/changelog.sh" "$ref" "$version"
