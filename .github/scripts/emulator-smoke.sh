#!/usr/bin/env bash
# D42 rung 2 + D44: emulator smoke script, invoked by reactivecircus/android-emulator-runner.
# android-emulator-runner runs each line of an inline `script` in its own shell, so the
# steps live here as one script instead.
set -euo pipefail

cd "${GITHUB_WORKSPACE:-.}"
mkdir -p artifacts
# Slice 21 (CI cycle time): every device call is bounded so a wedged emulator fails fast.
adb() { timeout "${ADB_TIMEOUT:-30}" command adb "$@"; }

APK="$(ls app/build/outputs/apk/debug/*.apk | head -n 1)"
echo "Installing $APK"
adb install -r "$APK"

# D44: grant POST_NOTIFICATIONS before first launch so the runtime dialog does not appear.
adb shell pm grant dev.ldah.harness android.permission.POST_NOTIFICATIONS

# Launch the harness Settings screen through the launcher alias.
adb shell am start -W -n dev.ldah.harness/.settings.LauncherAlias
sleep 5
adb exec-out screencap -p > artifacts/boot.png
sleep 5
adb exec-out screencap -p > artifacts/screen.png

if adb logcat -d | grep -A 8 "FATAL EXCEPTION" | grep -q "Process: dev.ldah.harness"; then
  echo "FATAL EXCEPTION for dev.ldah.harness in logcat"
  adb logcat -d -b crash
  exit 1
fi

echo "Emulator smoke passed: app installed, launched, no FATAL EXCEPTION for dev.ldah.harness"
