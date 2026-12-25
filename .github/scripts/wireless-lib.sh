#!/usr/bin/env bash
# Shared host-side helpers for wireless debugging on the CI emulator (D46 step 0/2).
# Source this file; it expects to run from the repo root with adb on PATH.
# Everything here runs as the normal adb shell user (uid 2000): no adb root.

UI="python3 .github/scripts/ui.py"

wireless_enabled() { adb shell settings get global adb_wifi_enabled | tr -d '\r'; }
wireless_port_setting() { adb shell settings get global adb_wifi_port | tr -d '\r'; }

wireless_on_wireless_screen() {
  $UI texts 2>/dev/null | grep -qE "Use wireless debugging|Pair device with pairing code|Pair new devices using"
}

# Open the Wireless debugging screen through Developer options. Retries when the
# Settings screen is still loading.
wireless_open_screen() {
  if $UI texts 2>/dev/null | grep -q "Pair device with pairing code"; then
    return 0
  fi
  for _attempt in 1 2 3; do
    adb shell am start -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS >/dev/null 2>&1 || true
    sleep 5
    local tapped=0
    for _ in 1 2 3 4 5 6 7 8; do
      if $UI tap-text "Wireless debugging" 3 >/dev/null 2>&1; then
        tapped=1
        break
      fi
      adb shell input swipe 540 1800 540 600 300
      sleep 1
    done
    if [ "$tapped" = "0" ]; then
      adb shell am start -n com.android.settings/.SubSettings \
        -e :settings:show_fragment com.android.settings.development.AdbWirelessDebuggingFragment >/dev/null 2>&1 || true
    fi
    sleep 4
    if wireless_on_wireless_screen; then
      break
    fi
  done
  if ! $UI texts 2>/dev/null | grep -q "Pair device with pairing code"; then
    adb shell input swipe 540 1800 540 600 300
    sleep 2
  fi
}

# Enable developer options and wireless debugging, and accept the network dialog.
# Runs as the normal shell user; returns 0. Check `wireless_enabled` afterwards.
wireless_enable() {
  adb shell settings put global development_settings_enabled 1
  wireless_open_screen
  if [ "$(wireless_enabled)" != "1" ]; then
    $UI tap-text "Use wireless debugging" 6 >/dev/null 2>&1 || true
    sleep 3
  fi
  if [ "$(wireless_enabled)" != "1" ]; then
    # Fallback when the row tap did not toggle: write the global setting while the
    # Wireless debugging screen is open, then accept the confirmation dialog.
    adb shell settings put global adb_wifi_enabled 1
    sleep 3
  fi
  $UI tap-text "Always allow on this network" 5 >/dev/null 2>&1 || true
  $UI tap-text --exact "Allow" 5 >/dev/null 2>&1 || true
  sleep 4
  wireless_open_screen
}

# Open "Pair device with pairing code" and print "code port" on stdout.
# Returns nonzero when the dialog or its fields are not found.
wireless_open_pairing_dialog() {
  wireless_open_screen
  $UI tap-text "Pair device with pairing code" 15 >/dev/null || return 1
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
