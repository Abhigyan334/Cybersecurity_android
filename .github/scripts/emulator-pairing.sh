#!/usr/bin/env bash
# D46 step 2: self-pairing spike on the CI emulator (non-gating).
# Host-side uiautomator reads the pairing dialog; the debug-only PairingSpikeActivity
# pairs the harness with its own device and runs `id` over loopback.
set -uo pipefail

cd "${GITHUB_WORKSPACE:-.}"
mkdir -p artifacts
POLL=artifacts/pairing-poll.txt
: > "$POLL"
exec > >(tee -a "$POLL") 2>&1

. .github/scripts/wireless-lib.sh

say() { echo; echo "=== $* ==="; }

say "enable wireless debugging (no-op when the probe left it on)"
wireless_enable
echo "adb_wifi_enabled: $(adb shell settings get global adb_wifi_enabled)"
echo "adb_wifi_port: $(adb shell settings get global adb_wifi_port)"

say "read pairing code and port from the Settings dialog (uiautomator)"
PAIRING="$(wireless_open_pairing_dialog)"
if [ -z "$PAIRING" ]; then
  echo "could not read pairing code/port from the dialog"
  $UI dump > artifacts/pairing-ui-01-dialog.xml 2>/dev/null || true
  $UI texts 2>/dev/null || true
  echo "RESULT: pairing did NOT complete (no pairing dialog values)"
  exit 1
fi
PAIR_CODE="${PAIRING%% *}"
PAIR_PORT="${PAIRING##* }"
echo "pairing code: read (6 digits, masked); pairing port: $PAIR_PORT"

say "clear logcat and start PairingSpikeActivity in a freeform window"
# Android 15 Settings removes the pairing dialog in WirelessDebuggingFragment.onPause(),
# which calls disablePairing() and stops the pairing server. A normal activity launch
# would pause Settings and the app would get ECONNREFUSED. Android 10+ multi-resume
# keeps a visible multi-window activity RESUMED, so launch the spike activity in a
# freeform window: Settings stays resumed and the pairing dialog stays open.
adb shell settings put global enable_freeform_support 1
adb shell settings put global development_enable_freeform_windows_support 1
adb shell settings put global force_resizable_activities 1
adb logcat -c
adb shell am start --windowingMode 5 -n dev.ldah.harness/.pairing.PairingSpikeActivity \
  --ei pair_port "$PAIR_PORT" --es pair_code "$PAIR_CODE"
echo "am start exit: $?"

say "poll logcat up to 60s for LDAH_PAIR_OK uid=2000"
FOUND=0
for _ in $(seq 1 30); do
  OUT="$(adb logcat -d -s LdahPairingSpike:I 2>/dev/null || true)"
  if echo "$OUT" | grep -q "LDAH_PAIR_OK uid=2000"; then
    FOUND=1
    break
  fi
  if echo "$OUT" | grep -q "LDAH_PAIR_FAIL"; then
    break
  fi
  sleep 2
done
echo "--- logcat (LdahPairingSpike) ---"
adb logcat -d -s LdahPairingSpike:I 2>/dev/null | tee -a "$POLL" || true

say "paired devices list (find ldah-admin@...)"
sleep 2
$UI dump > artifacts/pairing-ui-02-after-pair.xml 2>/dev/null || true
$UI texts 2>/dev/null || true
if ! $UI texts 2>/dev/null | grep -q "ldah-admin@"; then
  # The dialog may still cover the Wireless debugging screen; go back once and look again.
  adb shell input keyevent KEYCODE_BACK
  sleep 2
  $UI dump > artifacts/pairing-ui-03-wireless.xml 2>/dev/null || true
  $UI texts 2>/dev/null || true
fi

if $UI texts 2>/dev/null | grep -q "ldah-admin@"; then
  echo "RESULT: paired-device name ldah-admin@... is visible under Paired devices"
else
  echo "RESULT: ldah-admin@... was NOT visible on screen (see pairing-ui-*.xml)"
fi

if [ "$FOUND" = "1" ]; then
  echo "RESULT: pairing completed (LDAH_PAIR_OK uid=2000 found)"
  exit 0
else
  echo "RESULT: pairing did NOT complete (marker not found within 60s)"
  exit 1
fi
