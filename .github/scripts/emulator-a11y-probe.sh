#!/usr/bin/env bash
# D49 probe: does `settings put secure` enable the accessibility service on API 35
# for a sideloaded app (Android 13+ restricted settings)? Informational only.
set -uo pipefail

cd "${GITHUB_WORKSPACE:-.}"
mkdir -p artifacts
REPORT=artifacts/a11y-probe.txt
: > "$REPORT"
exec > >(tee -a "$REPORT") 2>&1
# Slice 21 (CI cycle time): every device call is bounded so a wedged emulator fails fast.
adb() { timeout "${ADB_TIMEOUT:-30}" command adb "$@"; }

say() { echo; echo "=== $* ==="; }
SVC="dev.ldah.harness/.persistence.HarnessAccessibilityService"

say "device and package state"
adb devices -l
echo "sdk: $(adb shell getprop ro.build.version.sdk | tr -d '\r')"
echo "package: $(adb shell pm path dev.ldah.harness | tr -d '\r')"
echo "installer: $(adb shell pm list packages -U | grep dev.ldah.harness | tr -d '\r')"
echo "shell id: $(adb shell id | tr -d '\r')"

say "before enabling"
echo "enabled_accessibility_services: $(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
echo "accessibility_enabled: $(adb shell settings get secure accessibility_enabled | tr -d '\r')"
adb shell dumpsys accessibility | grep -iE "Enabled services|Binding services|Bound services|enabled=|isEnabled" | head -20

say "appops SYSTEM_ALERT_WINDOW allow"
adb shell appops set dev.ldah.harness SYSTEM_ALERT_WINDOW allow
echo "appops exit: $?"
adb shell appops get dev.ldah.harness SYSTEM_ALERT_WINDOW

say "settings put secure enabled_accessibility_services + accessibility_enabled 1"
adb shell settings put secure enabled_accessibility_services "$SVC"
echo "put enabled_accessibility_services exit: $?"
adb shell settings put secure accessibility_enabled 1
echo "put accessibility_enabled exit: $?"
adb shell settings put secure accessibility_advanced_settings 1 2>/dev/null || true

say "read back"
echo "enabled_accessibility_services: $(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
echo "accessibility_enabled: $(adb shell settings get secure accessibility_enabled | tr -d '\r')"

sleep 5

say "dumpsys accessibility after enabling"
adb shell dumpsys accessibility > artifacts/a11y-dumpsys.txt 2>&1 || true
grep -iE "Enabled services|Binding services|Bound services|dev\.ldah|enabled=|isEnabled|hasService" artifacts/a11y-dumpsys.txt | head -40
echo "--- first 60 lines ---"
sed -n '1,60p' artifacts/a11y-dumpsys.txt

say "process and service state"
adb shell ps -A | grep -i ldah || echo "(no ldah process)"
adb shell dumpsys activity services dev.ldah.harness 2>&1 | head -40

say "logcat: accessibility / restricted / ldah"
adb logcat -d | grep -iE "LdahAccessibility|dev\.ldah\.harness|AccessibilityManagerService|accessibility.*(restrict|denied|not allowed|whitelist)|restricted setting" | tail -60

say "settings suggestions (what the UI would show)"
adb shell cmd accessibility 2>&1 | head -20

say "summary"
echo "settings readback: enabled=$(adb shell settings get secure accessibility_enabled | tr -d '\r') services=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
echo "service bound: $(grep -ciE 'dev\.ldah\.harness' artifacts/a11y-dumpsys.txt) mention(s) in dumpsys accessibility"
echo "appops SYSTEM_ALERT_WINDOW: $(adb shell appops get dev.ldah.harness SYSTEM_ALERT_WINDOW 2>&1 | tr -d '\r')"
exit 0
