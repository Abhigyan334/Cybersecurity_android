#!/usr/bin/env bash
# D42 rung 2: emulator smoke script, invoked by reactivecircus/android-emulator-runner.
# android-emulator-runner runs each line of an inline `script` in its own shell, so the
# steps live here as one script instead.
set -euo pipefail

cd "${GITHUB_WORKSPACE:-.}"
mkdir -p artifacts

APK="$(ls app/build/outputs/apk/debug/*.apk | head -n 1)"
echo "Installing $APK"
adb install -r "$APK"

# Launch the harness Settings screen through the launcher alias.
adb shell am start -W -n dev.ldah.harness/.settings.LauncherAlias
sleep 10

adb exec-out screencap -p > artifacts/boot.png

if adb logcat -d | grep -A 8 "FATAL EXCEPTION" | grep -q "Process: dev.ldah.harness"; then
  echo "FATAL EXCEPTION for dev.ldah.harness in logcat"
  adb logcat -d -b crash
  exit 1
fi

echo "Emulator smoke passed: app installed, launched, no FATAL EXCEPTION for dev.ldah.harness"
