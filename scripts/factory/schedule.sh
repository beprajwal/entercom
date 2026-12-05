#!/usr/bin/env bash
# Factory schedule: a daily launchd job that writes the maintenance report
# and notifies when something needs attention. It runs no agent and changes
# nothing in the repository or on GitHub.
#
#   scripts/factory/schedule.sh install [HOUR]   # default 9 (local time)
#   scripts/factory/schedule.sh uninstall
#   scripts/factory/schedule.sh status
#
# Install from the main checkout, after this script is on main: the job runs
# the copy at that path. Report: .claude/factory/report.md, log beside it.
set -euo pipefail

label="com.beprajwal.entercom.factory"
plist="$HOME/Library/LaunchAgents/$label.plist"
main="$(git -C "$(dirname "$0")" worktree list --porcelain | sed -n '1s/^worktree //p')"

case "${1:-}" in
  install)
    hour="${2:-9}"
    [[ "$hour" =~ ^[0-9]+$ && "$hour" -lt 24 ]] || { echo "HOUR is 0-23" >&2; exit 2; }
    [[ -x "$main/scripts/factory/maintain.sh" ]] || { echo "$main/scripts/factory/maintain.sh is missing: merge the factory to main first" >&2; exit 1; }
    mkdir -p "$main/.claude/factory" "$(dirname "$plist")"
    cat > "$plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>$label</string>
  <key>ProgramArguments</key>
  <array>
    <string>$main/scripts/factory/maintain.sh</string>
    <string>--notify</string>
    <string>--out</string>
    <string>$main/.claude/factory/report.md</string>
  </array>
  <key>WorkingDirectory</key><string>$main</string>
  <key>EnvironmentVariables</key>
  <dict><key>PATH</key><string>/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin</string></dict>
  <key>StartCalendarInterval</key>
  <dict><key>Hour</key><integer>$hour</integer><key>Minute</key><integer>0</integer></dict>
  <key>StandardOutPath</key><string>$main/.claude/factory/schedule.log</string>
  <key>StandardErrorPath</key><string>$main/.claude/factory/schedule.log</string>
</dict>
</plist>
EOF
    plutil -lint "$plist" >/dev/null
    launchctl bootout "gui/$(id -u)/$label" 2>/dev/null || true
    launchctl bootstrap "gui/$(id -u)" "$plist"
    echo "installed: daily at $hour:00, report at $main/.claude/factory/report.md"
    ;;
  uninstall)
    launchctl bootout "gui/$(id -u)/$label" 2>/dev/null || true
    rm -f "$plist"
    echo "removed"
    ;;
  status)
    launchctl print "gui/$(id -u)/$label" 2>/dev/null | grep -E 'state|last exit|path' || echo "not installed"
    ;;
  *) sed -n '2,11p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
