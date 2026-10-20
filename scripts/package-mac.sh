#!/usr/bin/env bash
# Ad-hoc sign an unsigned Entercom.app and zip it for a GitHub Release.
#
#   scripts/package-mac.sh <path/to/Entercom.app> <out.zip>
#
# There is no paid Apple account, so no Developer ID and no notarization:
# the app is signed ad hoc (codesign -s -). It keeps the sandbox, Bluetooth,
# microphone and network entitlements of Entercom/Config/EntercomMac.entitlements
# but not keychain-access-groups, which macOS only honours with a provisioning
# profile from a signing team. Without it, saving a loop
# to the keychain fails and the app says KEYCHAIN NEEDS A SIGNED BUILD; build
# from source (make install-mac) for that.
set -euo pipefail

app="${1:?usage: package-mac.sh <Entercom.app> <out.zip>}"
out="${2:?usage: package-mac.sh <Entercom.app> <out.zip>}"
[[ -d "$app" ]] || { echo "no app at $app" >&2; exit 1; }

ents="$(mktemp "${TMPDIR:-/tmp}/entercom-adhoc.XXXXXX")"
trap 'rm -f "$ents"' EXIT
cat > "$ents" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>com.apple.security.app-sandbox</key><true/>
	<key>com.apple.security.device.audio-input</key><true/>
	<key>com.apple.security.device.bluetooth</key><true/>
	<key>com.apple.security.network.client</key><true/>
	<key>com.apple.security.network.server</key><true/>
</dict>
</plist>
PLIST

codesign --force --deep --sign - --entitlements "$ents" --timestamp=none "$app"
codesign --verify --deep --strict "$app"
codesign -d --entitlements - "$app" >/dev/null

mkdir -p "$(dirname "$out")"
rm -f "$out"
ditto -c -k --sequesterRsrc --keepParent "$app" "$out"
echo "packaged $out ($(du -h "$out" | cut -f1))"
