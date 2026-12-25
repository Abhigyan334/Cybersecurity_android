#!/usr/bin/env bash
# D46 step 0: probe wireless debugging and the pairing-code dialog on the CI emulator.
# Informational: every step is attempted and logged to artifacts/probe.txt.
# Never fails the job on a missing capability; the report says what worked.
set -uo pipefail

cd "${GITHUB_WORKSPACE:-.}"
mkdir -p artifacts
REPORT=artifacts/probe.txt
: > "$REPORT"
exec > >(tee -a "$REPORT") 2>&1

. .github/scripts/wireless-lib.sh

say() { echo; echo "=== $* ==="; }

say "device"
adb devices -l
echo "release: $(adb shell getprop ro.build.version.release)"
echo "sdk: $(adb shell getprop ro.build.version.sdk)"

say "before enabling wireless debugging"
echo "adb_wifi_enabled: $(adb shell settings get global adb_wifi_enabled)"
echo "adb_wifi_port: $(adb shell settings get global adb_wifi_port)"
echo "service.adb.tls.port: $(adb shell getprop service.adb.tls.port)"

say "step 0.1: settings put global adb_wifi_enabled 1, then read back"
adb root || true
sleep 3
adb wait-for-device
adb shell settings put global development_settings_enabled 1
adb shell settings put global adb_wifi_enabled 1
echo "read back adb_wifi_enabled: $(adb shell settings get global adb_wifi_enabled)"

say "open Settings -> Wireless debugging and accept the network dialog"
adb shell am start -n com.android.settings/.SubSettings \
  -e :settings:show_fragment com.android.settings.development.AdbWirelessDebuggingFragment >/dev/null 2>&1 || true
sleep 4
$UI dump > artifacts/probe-ui-01-wireless.xml 2>/dev/null || true
$UI texts 2>/dev/null || true
$UI tap-text "Always allow on this network" 6 2>/dev/null || echo "(no 'Always allow on this network' checkbox)"
$UI tap-text --exact "Allow" 6 2>/dev/null || echo "(no 'Allow' button)"
sleep 3
echo "read back adb_wifi_enabled: $(adb shell settings get global adb_wifi_enabled)"
$UI dump > artifacts/probe-ui-02-wireless-on.xml 2>/dev/null || true
$UI texts 2>/dev/null || true

say "published ports after enabling"
echo "adb_wifi_port: $(adb shell settings get global adb_wifi_port)"
echo "service.adb.tls.port: $(adb shell getprop service.adb.tls.port)"
echo "service.adb.tls_server.enable: $(adb shell getprop service.adb.tls_server.enable)"
$UI listen-ports 2>/dev/null || true
adb shell ip -4 addr show wlan0 2>/dev/null | grep -E 'inet ' || true

say "step 0.2: Settings -> Wireless debugging -> Pair device with pairing code"
$UI tap-text "Pair device with pairing code" 20 2>/dev/null || echo "could not tap 'Pair device with pairing code'"
sleep 5
$UI dump > artifacts/probe-ui-03-pairing-dialog.xml 2>/dev/null || true
$UI texts 2>/dev/null || true

CODE="$($UI text-resource com.android.settings:id/pairing_code 10 2>/dev/null || true)"
ADDR="$($UI text-resource com.android.settings:id/ip_addr 10 2>/dev/null || true)"
if [[ "$CODE" =~ ^[0-9]{6}$ ]]; then
  echo "pairing code: read (6 digits, masked)"
elif [[ -n "$CODE" ]]; then
  echo "pairing code: read but unexpected value (length ${#CODE})"
else
  echo "pairing code: NOT read"
fi
echo "pairing address: ${ADDR:-NOT read}"

say "summary"
echo "settings put/read back: $(adb shell settings get global adb_wifi_enabled)"
echo "ports published: $(adb shell settings get global adb_wifi_port) (settings), $(adb shell getprop service.adb.tls.port) (service.adb.tls.port)"
echo "pairing dialog: code=$([[ "$CODE" =~ ^[0-9]{6}$ ]] && echo yes || echo no) addr=${ADDR:-no}"
exit 0
