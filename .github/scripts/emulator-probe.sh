#!/usr/bin/env bash
# D46 step 0: probe wireless debugging and the pairing-code dialog on the CI emulator.
# Informational: every step is attempted and logged to artifacts/probe.txt.
# Runs as the normal adb shell user (uid 2000): no adb root.
set -uo pipefail

cd "${GITHUB_WORKSPACE:-.}"
mkdir -p artifacts
REPORT=artifacts/probe.txt
: > "$REPORT"
exec > >(tee -a "$REPORT") 2>&1

# Slice 21 (CI cycle time): every device call is bounded so a wedged emulator fails fast.
adb() { timeout "${ADB_TIMEOUT:-30}" command adb "$@"; }

. .github/scripts/wireless-lib.sh

adb wait-for-device
sleep 3

say() { echo; echo "=== $* ==="; }
enabled() { wireless_enabled; }
port_setting() { wireless_port_setting; }

say "device"
adb devices -l
echo "release: $(adb shell getprop ro.build.version.release)"
echo "sdk: $(adb shell getprop ro.build.version.sdk)"
echo "shell id: $(adb shell id | tr -d '\r')"
echo "wifi: $(adb shell cmd wifi status 2>&1 | tr '\n' ' ' | cut -c1-300)"

say "before enabling wireless debugging"
echo "adb_wifi_enabled: $(enabled)"
echo "adb_wifi_port: $(port_setting)"
echo "service.adb.tls.port: $(adb shell getprop service.adb.tls.port | tr -d '\r')"

say "step 0.1: developer options on, open Settings -> Wireless debugging (normal shell user)"
adb shell settings put global development_settings_enabled 1
wireless_open_screen
$UI dump > artifacts/probe-ui-01-wireless.xml 2>/dev/null || true
$UI texts 2>/dev/null || true
echo "adb_wifi_enabled after opening: $(enabled)"

say "step 0.2: settings put global adb_wifi_enabled 1, then read back"
adb shell settings put global adb_wifi_enabled 1
echo "read back right after put: $(enabled)"
sleep 4
echo "read back 4s later: $(enabled)"
$UI dump > artifacts/probe-ui-02-after-put.xml 2>/dev/null || true
$UI texts 2>/dev/null || true

say "step 0.3: accept the network dialog if present"
$UI tap-text "Always allow on this network" 5 2>/dev/null || echo "(no 'Always allow on this network' checkbox)"
$UI tap-text --exact "Allow" 5 2>/dev/null || echo "(no 'Allow' button)"
sleep 3
echo "read back after dialog: $(enabled)"
$UI dump > artifacts/probe-ui-03-after-dialog.xml 2>/dev/null || true
$UI texts 2>/dev/null || true

say "published ports after enabling"
echo "adb_wifi_port: $(port_setting)"
echo "service.adb.tls.port: $(adb shell getprop service.adb.tls.port | tr -d '\r')"
echo "service.adb.tls_server.enable: $(adb shell getprop service.adb.tls_server.enable | tr -d '\r')"
$UI listen-ports 2>/dev/null || true
adb shell ip -4 addr show wlan0 2>/dev/null | grep -E 'inet ' || true

say "step 0.4: Settings -> Wireless debugging -> Pair device with pairing code"
wireless_open_screen
$UI tap-text "Pair device with pairing code" 15 2>/dev/null || echo "could not tap 'Pair device with pairing code'"
sleep 5
$UI dump > artifacts/probe-ui-04-pairing-dialog.xml 2>/dev/null || true
$UI texts 2>/dev/null || true
echo "listen ports while the pairing dialog is open:"
$UI listen-ports 2>/dev/null || true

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

say "close the pairing dialog and dismiss the 'Pairing unsuccessful' notice, then show the paired devices screen"
$UI tap-text --exact "Cancel" 4 2>/dev/null || adb shell input keyevent KEYCODE_BACK
sleep 2
$UI tap-text --exact "OK" 4 2>/dev/null || true
sleep 2
$UI dump > artifacts/probe-ui-05-wireless-final.xml 2>/dev/null || true
$UI texts 2>/dev/null || true

say "summary"
echo "settings put/read back: $(enabled)"
echo "ports published: $(port_setting) (settings), $(adb shell getprop service.adb.tls.port | tr -d '\r') (service.adb.tls.port)"
echo "pairing dialog: code=$([[ "$CODE" =~ ^[0-9]{6}$ ]] && echo yes || echo no) addr=${ADDR:-no}"
exit 0
