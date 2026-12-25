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
enabled() { adb shell settings get global adb_wifi_enabled | tr -d '\r'; }
port_setting() { adb shell settings get global adb_wifi_port | tr -d '\r'; }

say "device"
adb devices -l
echo "release: $(adb shell getprop ro.build.version.release)"
echo "sdk: $(adb shell getprop ro.build.version.sdk)"
echo "wifi: $(adb shell cmd wifi status 2>&1 | tr '\n' ' ' | cut -c1-300)"

say "before enabling wireless debugging"
echo "adb_wifi_enabled: $(enabled)"
echo "adb_wifi_port: $(port_setting)"
echo "service.adb.tls.port: $(adb shell getprop service.adb.tls.port)"

say "step 0.1a: root + open Settings, then the wireless debugging fragment"
adb root || true
sleep 3
adb wait-for-device
adb shell settings put global development_settings_enabled 1
adb shell am start -a android.settings.SETTINGS
sleep 3
adb shell am start -n com.android.settings/.SubSettings \
  -e :settings:show_fragment com.android.settings.development.AdbWirelessDebuggingFragment
sleep 5
$UI dump > artifacts/probe-ui-01-fragment.xml 2>/dev/null || true
$UI texts 2>/dev/null || true
echo "adb_wifi_enabled after opening fragment: $(enabled)"

say "step 0.1b: settings put global adb_wifi_enabled 1, read back"
adb shell settings put global adb_wifi_enabled 1
echo "read back right after put: $(enabled)"
sleep 5
echo "read back 5s later: $(enabled)"
$UI dump > artifacts/probe-ui-02-after-put.xml 2>/dev/null || true
$UI texts 2>/dev/null || true

say "step 0.1c: accept the network dialog if present"
$UI tap-text "Always allow on this network" 5 2>/dev/null || echo "(no 'Always allow on this network' checkbox)"
$UI tap-text --exact "Allow" 5 2>/dev/null || echo "(no 'Allow' button)"
sleep 3
echo "read back after dialog: $(enabled)"
$UI dump > artifacts/probe-ui-03-after-dialog.xml 2>/dev/null || true
$UI texts 2>/dev/null || true

say "step 0.1d: fallback, open Developer options and tap 'Wireless debugging' if needed"
if ! $UI texts 2>/dev/null | grep -q "Use wireless debugging"; then
  adb shell am start -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS
  sleep 4
  $UI dump > artifacts/probe-ui-04-dev-options.xml 2>/dev/null || true
  $UI texts 2>/dev/null | head -40 || true
  for _ in 1 2 3 4 5 6 7 8; do
    if $UI tap-text "Wireless debugging" 3 2>/dev/null; then
      break
    fi
    adb shell input swipe 540 1800 540 600 300
    sleep 1
  done
  sleep 4
  $UI dump > artifacts/probe-ui-05-wireless.xml 2>/dev/null || true
  $UI texts 2>/dev/null || true
  if ! $UI texts 2>/dev/null | grep -q "Use wireless debugging"; then
    # Toggle the switch on the wireless debugging screen, then allow.
    $UI tap-text "Use wireless debugging" 5 2>/dev/null || true
    sleep 3
    $UI dump > artifacts/probe-ui-06-toggle.xml 2>/dev/null || true
    $UI texts 2>/dev/null || true
    $UI tap-text "Always allow on this network" 5 2>/dev/null || true
    $UI tap-text --exact "Allow" 5 2>/dev/null || true
    sleep 3
    echo "read back after UI toggle: $(enabled)"
    $UI dump > artifacts/probe-ui-07-after-toggle.xml 2>/dev/null || true
    $UI texts 2>/dev/null || true
  fi
fi

say "published ports after enabling"
echo "adb_wifi_port: $(port_setting)"
echo "service.adb.tls.port: $(adb shell getprop service.adb.tls.port)"
echo "service.adb.tls_server.enable: $(adb shell getprop service.adb.tls_server.enable)"
$UI listen-ports 2>/dev/null || true
adb shell ip -4 addr show wlan0 2>/dev/null | grep -E 'inet ' || true

say "step 0.2: Settings -> Wireless debugging -> Pair device with pairing code"
$UI tap-text "Pair device with pairing code" 15 2>/dev/null || echo "could not tap 'Pair device with pairing code'"
sleep 5
$UI dump > artifacts/probe-ui-08-pairing-dialog.xml 2>/dev/null || true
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

say "paired devices screen (close the pairing dialog first)"
# Cancel the pairing dialog and dismiss the resulting 'Pairing unsuccessful' notice
# (closing the dialog disables pairing), then show the Wireless debugging screen.
$UI tap-text --exact "Cancel" 4 2>/dev/null || adb shell input keyevent KEYCODE_BACK
sleep 2
$UI tap-text --exact "OK" 4 2>/dev/null || true
sleep 2
$UI dump > artifacts/probe-ui-09-wireless-final.xml 2>/dev/null || true
$UI texts 2>/dev/null || true

say "summary"
echo "settings put/read back: $(enabled)"
echo "ports published: $(port_setting) (settings), $(adb shell getprop service.adb.tls.port) (service.adb.tls.port)"
echo "pairing dialog: code=$([[ "$CODE" =~ ^[0-9]{6}$ ]] && echo yes || echo no) addr=${ADDR:-no}"
exit 0
