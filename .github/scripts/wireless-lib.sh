#!/usr/bin/env bash
# Shared host-side helpers for wireless debugging on the CI emulator (D46 step 0/2).
# Source this file; it expects to run from the repo root with adb on PATH.

UI="python3 .github/scripts/ui.py"

# Enable developer options and start wireless debugging on the emulator.
# Returns 0 always; check `settings get global adb_wifi_enabled` afterwards.
wireless_enable() {
  adb root >/dev/null 2>&1 || true
  sleep 3
  adb wait-for-device
  adb shell settings put global development_settings_enabled 1
  adb shell settings put global adb_wifi_enabled 1
  sleep 5
  # Open the Wireless debugging screen (root is needed for this fragment).
  for _ in 1 2 3; do
    adb shell am start -n com.android.settings/.SubSettings \
      -e :settings:show_fragment com.android.settings.development.AdbWirelessDebuggingFragment >/dev/null 2>&1 || true
    sleep 3
    if $UI texts >/dev/null 2>&1; then
      break
    fi
  done
  # Network confirmation dialog: tick "Always allow on this network", then Allow.
  $UI tap-text "Always allow on this network" 6 >/dev/null 2>&1 || true
  $UI tap-text --exact "Allow" 6 >/dev/null 2>&1 || true
  sleep 2
}

# Open "Pair device with pairing code" and print "code port" on stdout.
# Returns nonzero when the dialog or its fields are not found.
wireless_open_pairing_dialog() {
  $UI tap-text "Pair device with pairing code" 20 >/dev/null || return 1
  local code addr
  code="$($UI text-resource com.android.settings:id/pairing_code 20 2>/dev/null)" || return 1
  addr="$($UI text-resource com.android.settings:id/ip_addr 20 2>/dev/null)" || return 1
  local port="${addr##*:}"
  if ! [[ "$code" =~ ^[0-9]{6}$ ]] || ! [[ "$port" =~ ^[0-9]+$ ]]; then
    echo "bad pairing dialog values: code_len=${#code} addr=$addr" >&2
    return 1
  fi
  echo "$code $port"
}
