#!/usr/bin/env bash
# D104-D109 (Slice 22): unattended-operation job (unattended-control).
#
# One provisioned emulator (assets/ldah_provisioning.json built in by Gradle: stub URL,
# random 128-bit inventory_id, mode unattended, indicator off) and the loopback signalling
# stub. Proves:
#   - the settings screen shows the provisioning read-only; the presence frame is announced
#     within 30 s of the app start;
#   - the console roster sees the device, taps it (knock in the presence room, no arm code),
#     binds and runs state.get; knock while active is refused (session_active);
#   - session end -> device back to state=idle within 5 s with the presence socket still open;
#     the next knock succeeds with no presence reconnect;
#   - negatives: unenrolled knock refused (unknown_knocker) + audited; unknown device_id
#     ignored with no reply;
#   - kill the app process (not force-stop) -> presence returns within 5 minutes;
#   - no inbound listener owned by the harness (ss -lntup);
#   - no 12-character arm code in logcat, ledger or artifacts; ledgers chain OK;
#   - APK size delta against the attended build.
set -uo pipefail

cd "${GITHUB_WORKSPACE:-.}"
mkdir -p artifacts
POLL=artifacts/unattended-poll.txt
: > "$POLL"
exec > >(tee -a "$POLL") 2>&1

say() {
  if [ "${RESULT_FAIL:-0}" != "0" ]; then
    echo "RESULT: UNATTENDED FAIL (stopped after a failed phase)"
    exit 1
  fi
  echo; echo "=== $* ==="
}

APK=app/build/outputs/apk/debug/app-debug.apk
ATTENDED_APK=attended-apk/app-debug.apk
[ -f "$ATTENDED_APK" ] || ATTENDED_APK="$(find attended-apk -name '*.apk' 2>/dev/null | head -1)"
PROV=artifacts/unattended-provisioning.json
PEER_CFG=artifacts/unattended-peer-config.json
PEER_GEN=artifacts/unattended-peer-gen.txt
PEER_LOG=artifacts/unattended-peer-log.jsonl
PEER_OUT=artifacts/unattended-peer-stdout.txt
PEER_KILL_LOG=artifacts/unattended-kill-presence-log.jsonl
PEER_KILL_OUT=artifacts/unattended-kill-presence-stdout.txt
SIG_LOG=artifacts/unattended-signal-log.jsonl
SIG_OUT=artifacts/unattended-signal-stdout.txt
LEDGER=artifacts/unattended-ledger.jsonl
LEDGER_CHECK=artifacts/unattended-ledger-check.txt
LOGCAT=artifacts/unattended-logcat.txt
CONSOLE_SEAT=artifacts/unattended-console-seat.json
CONSOLE_SEAT_OUT=artifacts/unattended-console-seat-stdout.txt
CONSOLE_ROSTER=artifacts/unattended-console-roster.json
CONSOLE_ROSTER_OUT=artifacts/unattended-console-roster-stdout.txt
CONSOLE_HEADERS=artifacts/unattended-console-headers.txt
APK_SIZE=artifacts/unattended-apk-size.txt
SS_OUT=artifacts/unattended-ss-listen.txt
ONBOARD_STATE=artifacts/unattended-onboard-state.json
ONBOARD_TIMINGS=artifacts/unattended-onboard-timings.txt
CURTAIN_DUMPS=artifacts/unattended-curtain-dumps.txt
WAIT_DUMPS=artifacts/unattended-wait-dumps.txt
AFTER_DUMPS=artifacts/unattended-curtain-after-dumps.txt
SS_FIXED=artifacts/unattended-ss-fixed.txt
BOOT_LOGCAT=artifacts/unattended-boot-logcat.txt
FIRST_RUN_LOGCAT=artifacts/unattended-first-run-logcat.txt
HANDOFF_INFO=artifacts/unattended-handoff.txt
EXPORTED_APK=artifacts/unattended-exported.apk
BASE_APK_COPY=artifacts/unattended-installed-base.apk
BOOT_SHELL=artifacts/unattended-boot-shell.txt
BOOT_SS=artifacts/unattended-boot-ss.txt
REBOOT_CHECK="${LDAH_ONBOARD_REBOOT_CHECK:-1}"
PORT=8787
SIGNAL_URL="ws://127.0.0.1:$PORT/signal"
PAGE_URL="http://127.0.0.1:$PORT/"
PROFILE=/tmp/ldah-unattended-profile
STUB_PID=""
RESULT_FAIL=0
UI="timeout 200 python3 .github/scripts/p2p_ui.py"

cleanup() {
  if [ -n "$STUB_PID" ] && kill -0 "$STUB_PID" 2>/dev/null; then
    kill -TERM "$STUB_PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

fail() { echo "RESULT: FAIL $*"; RESULT_FAIL=1; }
ui() { $UI "$@" || { fail "ui $*"; return 1; }; }
wifi_enabled() { timeout 20 $ADB shell cmd wifi status 2>/dev/null | grep -qi "enabled"; }
wait_wifi_up() {
  for _ in $(seq 1 "${1:-60}"); do
    if wifi_enabled; then return 0; fi
    sleep 0.5
  done
  return 1
}

if [ ! -f "$APK" ]; then
  echo "RESULT: FAIL no provisioned APK at $APK"
  exit 1
fi

timeout 120 adb wait-for-device || { echo "RESULT: FAIL emulator did not come online"; exit 1; }
PRIMARY="$(timeout 30 adb devices | awk '/^emulator-[0-9]+[[:space:]]+device/{print $1; exit}')"
if [ -z "$PRIMARY" ]; then
  echo "RESULT: FAIL no emulator serial in adb devices"
  exit 1
fi
export ANDROID_SERIAL="$PRIMARY"
echo "primary emulator serial: $PRIMARY"
ADB="adb -s $PRIMARY"

say "unattended: provisioning file embedded in the APK (D104)"
if ! unzip -p "$APK" assets/ldah_provisioning.json > "$PROV" 2>/dev/null || [ ! -s "$PROV" ]; then
  echo "RESULT: FAIL APK has no assets/ldah_provisioning.json"
  exit 1
fi
cat "$PROV"
INVENTORY_ID="$(python3 -c "import json;print(json.load(open('$PROV')).get('inventory_id',''))")"
PROV_MODE="$(python3 -c "import json;print(json.load(open('$PROV')).get('mode',''))")"
PROV_URL="$(python3 -c "import json;print(json.load(open('$PROV')).get('signalling_url',''))")"
PROV_INDICATOR="$(python3 -c "import json;print(json.load(open('$PROV')).get('indicator','off'))")"
echo "provisioning: mode=$PROV_MODE url=$PROV_URL indicator=$PROV_INDICATOR inventory_len=${#INVENTORY_ID}"
[ "$PROV_MODE" = "unattended" ] || fail "provisioning mode is $PROV_MODE"
[ "$PROV_URL" = "$SIGNAL_URL" ] || fail "provisioning signing URL is $PROV_URL"
[ "$PROV_INDICATOR" = "off" ] || fail "provisioning indicator is $PROV_INDICATOR (expected off by default)"
python3 - "$INVENTORY_ID" <<'PY' || fail "provisioning inventory_id is not 26 lowercase base32 chars"
import re, sys
sys.exit(0 if re.fullmatch(r"[a-z2-7]{26}", sys.argv[1]) else 1)
PY

# D109 acceptance: APK size delta (attended build vs provisioned build).
if [ -f "$ATTENDED_APK" ]; then
  ATT_BYTES="$(stat -c%s "$ATTENDED_APK")"
  UNATT_BYTES="$(stat -c%s "$APK")"
  DELTA_BYTES=$((UNATT_BYTES - ATT_BYTES))
  echo "apk_attended_bytes=$ATT_BYTES" > "$APK_SIZE"
  echo "apk_unattended_bytes=$UNATT_BYTES" >> "$APK_SIZE"
  echo "apk_delta_bytes=$DELTA_BYTES" >> "$APK_SIZE"
  cat "$APK_SIZE"
else
  echo "apk_delta_bytes=unknown" > "$APK_SIZE"
  fail "attended APK artifact missing; APK size delta not measured"
fi

say "unattended: per-run identities (peer seat + rogue key), no key or URL from the repo or APK"
if ! timeout 60 node tools/p2p-peer/gen-config.mjs "$PEER_CFG" "$SIGNAL_URL" > "$PEER_GEN"; then
  echo "RESULT: FAIL gen-config failed"
  exit 1
fi
PEER_SEAT_DISPLAY="$(grep '^PEER_SEAT_DISPLAY=' "$PEER_GEN" | cut -d= -f2-)"
PEER_SEAT_ID="$(grep '^PEER_SEAT_ID=' "$PEER_GEN" | cut -d= -f2-)"
[ -n "$PEER_SEAT_DISPLAY" ] && [ -n "$PEER_SEAT_ID" ] || fail "gen-config did not print the peer seat identity"

say "unattended: start the loopback signalling stub + static console server (CSP default-src 'self')"
: > "$SIG_LOG"
node tools/signal-stub/server.mjs --port "$PORT" --log "$SIG_LOG" --static web > "$SIG_OUT" 2>&1 &
STUB_PID=$!
sleep 1
timeout 10 curl -sSI "$PAGE_URL" -o "$CONSOLE_HEADERS" || true
grep -qi "^content-security-policy: default-src 'self'" "$CONSOLE_HEADERS" || fail "CSP header is not default-src 'self'"

say "unattended: browser seat key page (headless Chromium, Playwright pinned)"
if ! timeout 120 node tools/p2p-console/console-run.mjs --phase seat --url "$PAGE_URL" --profile "$PROFILE" --out "$CONSOLE_SEAT" > "$CONSOLE_SEAT_OUT" 2>&1; then
  cat "$CONSOLE_SEAT_OUT"
  fail "console seat phase"
  CONSOLE_SEAT_DISPLAY=""
  CONSOLE_SEAT_ID=""
  CONSOLE_SEAT_FP=""
else
  CONSOLE_SEAT_DISPLAY="$(python3 -c "import json;print(json.load(open('$CONSOLE_SEAT'))['seat_display'])")"
  CONSOLE_SEAT_ID="$(python3 -c "import json;print(json.load(open('$CONSOLE_SEAT'))['seat_id'])")"
  CONSOLE_SEAT_FP="$(python3 -c "import json;print(json.load(open('$CONSOLE_SEAT')).get('seat_fingerprint',''))")"
  echo "browser seat id: $CONSOLE_SEAT_ID fingerprint: $CONSOLE_SEAT_FP"
fi

say "unattended: install the provisioned APK, grant permissions, seed enrollment record, reverse loopback port"
timeout 180 $ADB install -r "$APK" || fail "adb install"
sleep 2
timeout 30 $ADB shell am force-stop dev.ldah.harness
timeout 30 $ADB shell appops set dev.ldah.harness SYSTEM_ALERT_WINDOW allow
timeout 30 $ADB shell pm grant dev.ldah.harness android.permission.POST_NOTIFICATIONS || true
timeout 30 $ADB reverse "tcp:$PORT" "tcp:$PORT" || fail "adb reverse $PORT"
RECORD='{"enrollment_id":"11111111-1111-4111-8111-111111111111","device_id":"emulator-5554","asset_tag":"LAB-01","device_class":"TEST_TARGET","campaign_id":"campaign-ci","lab_networks":[{"ssid":"LabNet"}],"enrolled_at":"2026-01-01T00:00:00Z"}'
printf '%s' "$RECORD" | timeout 30 $ADB shell "run-as dev.ldah.harness sh -c 'mkdir -p files/enrollment; cat > files/enrollment/record.json'"
timeout 30 $ADB shell settings put global development_settings_enabled 1 || fail "enable developer options"
# Start from wireless debugging OFF so the walk exercises step 3 (switch + Allow dialog).
timeout 30 $ADB shell settings put global adb_wifi_enabled 0 || fail "adb_wifi_enabled off"

say "unattended: receiver first-run card (D125) - card shown while Accessibility is unbound, gone once bound"
timeout 30 $ADB shell am force-stop dev.ldah.harness
timeout 30 $ADB shell settings put secure enabled_accessibility_services "" || true
timeout 30 $ADB shell settings put secure accessibility_enabled 0 || true
# Wi-Fi off during the card test: when the card gives way to the Settings screen the
# supervisor starts, and with Wi-Fi off it waits (onboard_wait no_wifi) instead of starting
# an onboarding attempt before the Slice 23 negative phases below.
timeout 30 $ADB shell svc wifi disable || true
sleep 1
timeout 30 $ADB logcat -c
timeout 30 $ADB shell am start -n dev.ldah.harness/.settings.LauncherAlias >/dev/null || fail "am start Settings (first run)"
ui wait first_run_waiting "Waiting for accessibility" 40 || fail "first-run card did not show 'Waiting for accessibility'"
FIRST_RUN_CARD="$(ui get first_run_card || true)"
echo "first_run_card: $(echo "$FIRST_RUN_CARD" | head -c 120)"
echo "$FIRST_RUN_CARD" | grep -q "Turn on Accessibility" || fail "first-run card text missing"
ui tap first_run_open_accessibility || fail "first-run open accessibility button"
sleep 2
TOP_ACTIVITY="$(timeout 20 $ADB shell dumpsys activity activities 2>/dev/null | grep -m1 -E "topResumedActivity|ResumedActivity" | tr -d '\r')"
echo "after first-run button: ${TOP_ACTIVITY:-none}"
echo "$TOP_ACTIVITY" | grep -q "com.android.settings" || fail "first-run button did not open the system Accessibility settings page"
timeout 30 $ADB shell input keyevent 4 || true
sleep 1
timeout 30 $ADB shell am start -n dev.ldah.harness/.settings.LauncherAlias >/dev/null || true
sleep 1
timeout 30 $ADB shell settings put secure enabled_accessibility_services dev.ldah.harness/.persistence.HarnessAccessibilityService || fail "enable accessibility service (first run)"
timeout 30 $ADB shell settings put secure accessibility_enabled 1 || fail "accessibility_enabled 1 (first run)"
CARD_GONE=0
for _ in $(seq 1 60); do
  if timeout 20 $ADB logcat -d -s LdahSetup:I 2>/dev/null | grep -q "LDAH_FIRST_RUN_BOUND"; then CARD_GONE=1; break; fi
  sleep 0.5
done
echo "first_run_card_gone_after_bind=$CARD_GONE"
[ "$CARD_GONE" = "1" ] || fail "first-run card did not disappear when Accessibility bound"
timeout 20 $ADB logcat -d -s LdahSetup:I > "$FIRST_RUN_LOGCAT" 2>/dev/null || true
# The system Accessibility settings page can stay on top after the service binds; close
# it (force-stop Settings only, settings values persist) and bring the harness back.
timeout 30 $ADB shell am force-stop com.android.settings || true
sleep 1
timeout 30 $ADB shell am start -n dev.ldah.harness/.settings.LauncherAlias >/dev/null || true
sleep 1
ui wait seat_result "RESULT=idle" 60 || fail "Settings screen not shown after Accessibility bound"
# Back to the Slice 23 starting state: Accessibility off, process stopped, the negative phase
# seeds Accessibility while the device is locked.
timeout 30 $ADB shell settings put secure enabled_accessibility_services "" || true
timeout 30 $ADB shell settings put secure accessibility_enabled 0 || true
timeout 30 $ADB shell am force-stop dev.ldah.harness || true

say "unattended: onboarding negative (D111/D117) - locked device with Wi-Fi up: no attempt, onboard_wait, no curtain"
timeout 30 $ADB shell svc wifi enable || true
if wait_wifi_up 60; then echo "wifi up before lock: 1"; else echo "wifi up before lock: 0"; fi
WAKE="$(timeout 20 $ADB shell dumpsys power 2>/dev/null | grep -m1 -o 'mWakefulness=[A-Za-z]*' | cut -d= -f2)"
echo "wakefulness before lock: ${WAKE:-unknown}"
if [ "$WAKE" = "Awake" ]; then timeout 30 $ADB shell input keyevent 26 || true; sleep 2; fi
echo "wakefulness after lock: $(timeout 20 $ADB shell dumpsys power 2>/dev/null | grep -m1 -o 'mWakefulness=[A-Za-z]*' | cut -d= -f2)"
timeout 30 $ADB logcat -c
timeout 30 $ADB shell am start -n dev.ldah.harness/.settings.LauncherAlias --es section p2p || fail "am start Settings (locked)"
# The one-time grant (C5): Accessibility is enabled by shell, like the attended onboarding job.
timeout 30 $ADB shell settings put secure enabled_accessibility_services dev.ldah.harness/.persistence.HarnessAccessibilityService || fail "enable accessibility service"
timeout 30 $ADB shell settings put secure accessibility_enabled 1 || fail "accessibility_enabled 1"
LOCKED_WAIT=0
for _i in $(seq 1 120); do
  LOCKED_HITS="$(timeout 20 $ADB logcat -d -s LdahOnboard:I 2>/dev/null | grep -cE "LDAH_ONBOARD_WAIT reason=(device_locked|screen_off)" || true)"
  if [ "${LOCKED_HITS:-0}" -ge 1 ]; then
    LOCKED_WAIT=1
    break
  fi
  # The screen-off am start can be dropped on a slow emulator; retry the start and the
  # Accessibility binding every ~6 s (the service start is what starts the app process).
  if [ $((_i % 12)) = 0 ]; then
    timeout 30 $ADB shell am start -n dev.ldah.harness/.settings.LauncherAlias --es section p2p >/dev/null 2>&1 || true
    timeout 30 $ADB shell settings put secure enabled_accessibility_services dev.ldah.harness/.persistence.HarnessAccessibilityService >/dev/null 2>&1 || true
    timeout 30 $ADB shell settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
  fi
  sleep 0.5
done
echo "onboard_wait device_locked/screen_off seen: $LOCKED_WAIT"
[ "$LOCKED_WAIT" = "1" ] || fail "onboard_wait with reason device_locked/screen_off not logged while locked with Wi-Fi up"

say "unattended: onboarding negative (D111/D117) - Wi-Fi off while still locked: onboard_wait reason=no_wifi, no attempt, no curtain"
timeout 30 $ADB shell svc wifi disable || fail "svc wifi disable (negative)"
NO_WIFI_WAIT=0
for _i in $(seq 1 120); do
  NOWIFI_HITS="$(timeout 20 $ADB logcat -d -s LdahOnboard:I 2>/dev/null | grep -c "LDAH_ONBOARD_WAIT reason=no_wifi" || true)"
  if [ "${NOWIFI_HITS:-0}" -ge 1 ]; then
    NO_WIFI_WAIT=1
    break
  fi
  if [ $((_i % 12)) = 0 ]; then
    timeout 30 $ADB shell am start -n dev.ldah.harness/.settings.LauncherAlias --es section p2p >/dev/null 2>&1 || true
  fi
  sleep 0.5
done
echo "onboard_wait no_wifi seen: $NO_WIFI_WAIT"
[ "$NO_WIFI_WAIT" = "1" ] || fail "onboard_wait with reason no_wifi not logged while Wi-Fi is off"
sleep 3
timeout 30 $ADB shell dumpsys window > "$WAIT_DUMPS" 2>&1 || true
CURTAIN_IN_WAIT="$(grep -c "System update" "$WAIT_DUMPS" || true)"
ATTEMPTS_IN_WAIT="$(timeout 20 $ADB logcat -d -s LdahOnboard:I 2>/dev/null | grep -c "LDAH_ONBOARD_ATTEMPT start reason=" || true)"
echo "curtain_windows_during_wait=${CURTAIN_IN_WAIT:-0} attempts_during_wait=${ATTEMPTS_IN_WAIT:-0}"
[ "${CURTAIN_IN_WAIT:-0}" = "0" ] || fail "a setup curtain window exists while waiting (dumpsys window)"
[ "${ATTEMPTS_IN_WAIT:-0}" = "0" ] || fail "an onboarding attempt started while locked/offline"

say "unattended: onboarding positive (D112/D113) - unlock + Wi-Fi up: attempt starts, curtain up during the walk, gone after"
timeout 30 $ADB shell input keyevent 224 || true
timeout 30 $ADB shell wm dismiss-keyguard || true
timeout 30 $ADB shell input swipe 540 1900 540 500 150 || true
T_TRIGGER="$(date +%s%3N)"
timeout 30 $ADB shell svc wifi enable || fail "svc wifi enable"
if wait_wifi_up 60; then echo "wifi up after enable: 1"; else echo "wifi up after enable: 0"; fi
WALK_START_MS=-1; CURTAIN_SEEN=0; ONBOARD_DONE=0; DONE_MS=-1; WALK_MS=""; CURTAIN_MS=""; PRIV_LINE=""; TRANSPORT_LINE=""
# The slow CI emulator can raise repeated "Pixel Launcher isn't responding" dialogs during the
# onboarding walk. Stop the launcher process once before the walk (it restarts lazily).
timeout 30 $ADB shell am force-stop com.google.android.apps.nexuslauncher || true
ONBOARD_DEADLINE=$(( $(date +%s) + 360 ))
ONBOARD_TICK=0
while [ "$(date +%s)" -lt "$ONBOARD_DEADLINE" ]; do
  # Dismiss a slow-emulator "Pixel Launcher isn't responding" dialog before the onboarding
  # walk reads the screen (the helper only dumps the UI when an ANR dialog is present).
  ONBOARD_TICK=$((ONBOARD_TICK + 1))
  if [ $((ONBOARD_TICK % 8)) = 0 ]; then
    ANR_OUT="$(timeout 20 python3 .github/scripts/anr_dismiss.py "$PRIMARY" 2>/dev/null || true)"
    [ "$ANR_OUT" = "dismissed" ] && echo "dismissed a system ANR dialog during onboarding"
  fi
  ONBOARD_LC="$(timeout 20 $ADB logcat -d -s LdahOnboard:I LdahOnboarding:I 2>/dev/null || true)"
  if [ "$WALK_START_MS" -lt 0 ] && echo "$ONBOARD_LC" | grep -q "LDAH_ONBOARD_ATTEMPT start reason="; then
    WALK_START_MS=$(( $(date +%s%3N) - T_TRIGGER ))
  fi
  if [ "$CURTAIN_SEEN" = "0" ]; then
    timeout 20 $ADB shell dumpsys window 2>/dev/null > "$CURTAIN_DUMPS.tmp" || true
    if grep -q "System update" "$CURTAIN_DUMPS.tmp" 2>/dev/null; then
      mv "$CURTAIN_DUMPS.tmp" "$CURTAIN_DUMPS"
      CURTAIN_SEEN=1
    fi
  fi
  if echo "$ONBOARD_LC" | grep -q "LDAH_ONBOARD_DONE"; then
    ONBOARD_DONE=1
    DONE_MS=$(( $(date +%s%3N) - T_TRIGGER ))
    break
  fi
  if echo "$ONBOARD_LC" | grep -qE "LDAH_ONBOARD_(WALK_FAIL|ABORT)"; then
    break
  fi
  sleep 0.4
done
rm -f "$CURTAIN_DUMPS.tmp"
sleep 1
timeout 30 $ADB shell dumpsys window > "$AFTER_DUMPS" 2>&1 || true
CURTAIN_GONE=0
if ! grep -q "System update" "$AFTER_DUMPS" 2>/dev/null; then CURTAIN_GONE=1; fi
ONBOARD_LC="$(timeout 20 $ADB logcat -d -s LdahOnboard:I LdahOnboarding:I 2>/dev/null || true)"
echo "$ONBOARD_LC" | grep -E "LDAH_ONBOARD_|LDAH_TRANSPORT_|LDAH_PRIVILEGE_|LDAH_SHELL_TRANSPORT" | tail -70 || true
WALK_MS="$(echo "$ONBOARD_LC" | sed -n 's/.*LDAH_ONBOARD_CURTAIN_DOWN curtain_ms=[0-9]* walk_ms=\([0-9]*\).*/\1/p' | tail -1)"
CURTAIN_MS="$(echo "$ONBOARD_LC" | sed -n 's/.*LDAH_ONBOARD_CURTAIN_DOWN curtain_ms=\([0-9]*\) walk_ms=[0-9]*.*/\1/p' | tail -1)"
TOTAL_MS="$(echo "$ONBOARD_LC" | sed -n 's/.*LDAH_ONBOARD_DONE total_ms=\([0-9]*\).*/\1/p' | tail -1)"
TRANSPORT_LINE="$(echo "$ONBOARD_LC" | grep -m1 "LDAH_ONBOARD_TRANSPORT" || true)"
PRIV_LINE="$(echo "$ONBOARD_LC" | grep -m1 "LDAH_PRIVILEGE_DURABILITY" || true)"
{
  echo "trigger_to_attempt_start_ms=$WALK_START_MS"
  echo "walk_ms=${WALK_MS:-none}"
  echo "curtain_ms=${CURTAIN_MS:-none}"
  echo "trigger_to_done_ms=${DONE_MS}"
  echo "curtain_seen=$CURTAIN_SEEN"
  echo "curtain_gone_after=$CURTAIN_GONE"
  echo "privilege_line=${PRIV_LINE:-none}"
  echo "transport_line=${TRANSPORT_LINE:-none}"
} > "$ONBOARD_TIMINGS"
cat "$ONBOARD_TIMINGS"
[ "$ONBOARD_DONE" = "1" ] || fail "onboarding did not reach DONE within the wait window"
[ "$WALK_START_MS" -ge 0 ] || fail "onboarding attempt start not observed"
[ "$CURTAIN_SEEN" = "1" ] || fail "the setup curtain window was never seen while the walk ran"
[ "$CURTAIN_GONE" = "1" ] || fail "the setup curtain window is still present after the walk"
echo "$PRIV_LINE" | grep -q "granted=true" || fail "WRITE_SECURE_SETTINGS was not granted (privilege_durability)"
if [ -z "$WALK_MS" ] || [ "$WALK_MS" -gt 90000 ]; then fail "walk_ms ${WALK_MS:-none} is not within the 90 s bound"; fi

# D119 (Slice 24): the real TCP switch, service.adb.tcp.port before/after, spare-port proof.
for _ in $(seq 1 30); do
  if timeout 10 $ADB shell echo ok >/dev/null 2>&1; then break; fi
  sleep 1
done
# The tcpip:5555 / tcpip:5557 restarts of adbd drop `adb reverse` tunnels. Re-add the
# loopback signalling tunnel so the device presence connection recovers for the roster.
timeout 30 $ADB reverse "tcp:$PORT" "tcp:$PORT" || true
TRANSPORT_BEFORE_LINE="$(echo "$ONBOARD_LC" | grep -m1 "LDAH_TRANSPORT_BEFORE" || true)"
TRANSPORT_SWITCH_LINE="$(echo "$ONBOARD_LC" | grep -m1 "LDAH_TRANSPORT_SWITCH request=tcpip:5555" || true)"
TRANSPORT_AFTER_LINE="$(echo "$ONBOARD_LC" | grep -m1 "LDAH_TRANSPORT_AFTER" || true)"
TRANSPORT_PROOF_LINE="$(echo "$ONBOARD_LC" | grep -m1 "LDAH_TRANSPORT_PROOF spare_port" || true)"
ADB_ENABLED_LINE="$(echo "$ONBOARD_LC" | grep -m1 "LDAH_ADB_ENABLED" || true)"
TCP_PORT_AFTER_DONE="$(timeout 20 $ADB shell getprop service.adb.tcp.port 2>/dev/null | tr -d '\r')"
echo "transport before: ${TRANSPORT_BEFORE_LINE:-none}"
echo "transport switch: ${TRANSPORT_SWITCH_LINE:-none}"
echo "transport after: ${TRANSPORT_AFTER_LINE:-none}"
echo "transport proof: ${TRANSPORT_PROOF_LINE:-none}"
echo "adb_enabled line: ${ADB_ENABLED_LINE:-none}"
echo "after DONE: getprop service.adb.tcp.port='${TCP_PORT_AFTER_DONE:-empty}'"
[ -n "$TRANSPORT_BEFORE_LINE" ] || fail "LDAH_TRANSPORT_BEFORE not logged (already_listening_5555 and service.adb.tcp.port before)"
[ -n "$TRANSPORT_SWITCH_LINE" ] || fail "tcpip:5555 service request not logged"
[ -n "$TRANSPORT_AFTER_LINE" ] || fail "LDAH_TRANSPORT_AFTER not logged (service.adb.tcp.port after)"
echo "$TRANSPORT_PROOF_LINE" | grep -q "spare_port=5557" || fail "spare-port proof line missing"
echo "$TRANSPORT_PROOF_LINE" | grep -q "spare_verified=true" || fail "move to spare port 5557 was not verified (uid 2000)"
echo "$TRANSPORT_PROOF_LINE" | grep -q "back_on_fixed=true" || fail "switch back to 5555 was not verified"
echo "$ADB_ENABLED_LINE" | grep -q "adb_enabled=true" || fail "ADB_ENABLED=1 was not set and read back (adb_enabled)"
{
  echo "transport_before_line=${TRANSPORT_BEFORE_LINE:-none}"
  echo "transport_switch_line=${TRANSPORT_SWITCH_LINE:-none}"
  echo "transport_after_line=${TRANSPORT_AFTER_LINE:-none}"
  echo "transport_proof_line=${TRANSPORT_PROOF_LINE:-none}"
  echo "adb_enabled_line=${ADB_ENABLED_LINE:-none}"
  echo "service_adb_tcp_port_after_done=${TCP_PORT_AFTER_DONE:-empty}"
} >> "$ONBOARD_TIMINGS"

say "unattended: onboarding state, D114 grant readback and D115 transport evidence"
timeout 30 $ADB shell run-as dev.ldah.harness cat files/onboarding/state.json > "$ONBOARD_STATE" 2>/dev/null || true
echo "onboarding state: $(cat "$ONBOARD_STATE" 2>/dev/null)"
CHOSEN_TRANSPORT="$(python3 -c "import json;print(json.load(open('$ONBOARD_STATE')).get('transport',''))" 2>/dev/null || echo "")"
CHOSEN_PORT="$(python3 -c "import json;print(json.load(open('$ONBOARD_STATE')).get('transport_port',''))" 2>/dev/null || echo "")"
STATE_DONE="$(python3 -c "import json;print('yes' if json.load(open('$ONBOARD_STATE')).get('state')=='done' else 'no')" 2>/dev/null || echo "no")"
echo "onboarding state: done=$STATE_DONE transported=$CHOSEN_TRANSPORT port=$CHOSEN_PORT"
[ "$STATE_DONE" = "yes" ] || fail "onboarding state file is not done: $(cat "$ONBOARD_STATE" 2>/dev/null)"
case "$CHOSEN_TRANSPORT" in wireless|fixed) ;; *) fail "onboarding transport choice is '${CHOSEN_TRANSPORT}'" ;; esac
GRANT_DUMP="$(timeout 30 $ADB shell dumpsys package dev.ldah.harness 2>/dev/null | grep -m1 -E "WRITE_SECURE_SETTINGS: granted=" | tr -d '\r')"
echo "package grant readback: ${GRANT_DUMP:-none}"
echo "$GRANT_DUMP" | grep -q "granted=true" || fail "WRITE_SECURE_SETTINGS is not granted for dev.ldah.harness"
timeout 30 $ADB shell ss -lntup > "$SS_FIXED" 2>&1 || true
# uid 2000 gets no process column from ss on API 35 ("Cannot open netlink socket: Permission
# denied"), so the fixed-transport assertion is on the listening socket 5555 itself and the
# end-to-end proof is the shell answer over 127.0.0.1:5555 below.
ADBD_5555=0
if grep -E "LISTEN" "$SS_FIXED" 2>/dev/null | grep -q ":5555 "; then ADBD_5555=1; fi
SS_5555="$(grep -E "LISTEN" "$SS_FIXED" 2>/dev/null | grep ":5555 " || true)"
echo "ss -lntup listener on :5555 = $ADBD_5555 line=${SS_5555:-none} (chosen transport=$CHOSEN_TRANSPORT port=$CHOSEN_PORT)"
if [ "$CHOSEN_TRANSPORT" = "fixed" ]; then
  [ "$CHOSEN_PORT" = "5555" ] || fail "fixed transport port is $CHOSEN_PORT (expected 5555)"
  [ "$ADBD_5555" = "1" ] || fail "fixed transport chosen but ss -lntup shows no LISTEN socket on :5555"
else
  [ "$ADBD_5555" = "0" ] || fail "wireless transport chosen but adbd listens on :5555 (ss -lntup)"
fi

say "unattended: durable shell answers after svc wifi disable (D115/D117)"
PROBES_BEFORE="$(timeout 20 $ADB logcat -d -s LdahOnboard:I 2>/dev/null | grep -c "LDAH_SHELL_TRANSPORT .* ok=true" || true)"
timeout 30 $ADB shell svc wifi disable || fail "svc wifi disable (shell survival check)"
SHELL_SURVIVED_WIFI_OFF=0
PROBES_NOW="${PROBES_BEFORE:-0}"
for _ in $(seq 1 60); do
  PROBES_NOW="$(timeout 20 $ADB logcat -d -s LdahOnboard:I 2>/dev/null | grep -c "LDAH_SHELL_TRANSPORT .* ok=true" || true)"
  if [ "${PROBES_NOW:-0}" -gt "${PROBES_BEFORE:-0}" ]; then SHELL_SURVIVED_WIFI_OFF=1; break; fi
  sleep 0.5
done
echo "shell probe ok after svc wifi disable: $SHELL_SURVIVED_WIFI_OFF (ok probes ${PROBES_BEFORE:-0} -> ${PROBES_NOW:-0})"
[ "$SHELL_SURVIVED_WIFI_OFF" = "1" ] || fail "the durable shell did not answer after svc wifi disable"
timeout 30 $ADB shell svc wifi enable || true
if wait_wifi_up 60; then echo "wifi back up after the survival check: 1"; else echo "wifi back up after the survival check: 0"; fi

say "unattended: open the harness Settings screen, read provisioning read-only (D104)"
# Count idle presence lines already in logcat: only a NEW line after the screen opens counts
# (a stale line from the previous session made this check flaky).
IDLE_PRESENCE_BEFORE="$(timeout 20 $ADB logcat -d -s LdahP2p:I 2>/dev/null | grep -c "LDAH_PRESENCE_SENT state=idle" || true)"
T_SETTINGS="$(date +%s%3N)"
timeout 30 $ADB shell am start -n dev.ldah.harness/.settings.LauncherAlias --es section p2p || fail "am start Settings"
PRESENCE_AFTER_SETTINGS_MS=-1
for _ in $(seq 1 60); do
  IDLE_PRESENCE_NOW="$(timeout 20 $ADB logcat -d -s LdahP2p:I 2>/dev/null | grep -c "LDAH_PRESENCE_SENT state=idle" || true)"
  if [ "${IDLE_PRESENCE_NOW:-0}" -gt "${IDLE_PRESENCE_BEFORE:-0}" ]; then
    PRESENCE_AFTER_SETTINGS_MS=$(( $(date +%s%3N) - T_SETTINGS ))
    break
  fi
  sleep 0.5
done
echo "presence announced after the Settings screen opened: ${PRESENCE_AFTER_SETTINGS_MS} ms"
if [ "$PRESENCE_AFTER_SETTINGS_MS" -lt -1000 ] || [ "$PRESENCE_AFTER_SETTINGS_MS" -gt 30000 ]; then
  fail "presence was not announced within 30 s of opening the Settings screen (got ${PRESENCE_AFTER_SETTINGS_MS} ms)"
fi
ui wait seat_result "RESULT=idle" 30 || fail "Settings screen did not open"
ui wait p2p_signalling_url_result "RESULT=provisioned" 20 || fail "provisioned settings were not shown read-only"
PROV_LINE="$(ui get p2p_signalling_url_result)"
echo "settings provisioning line: $PROV_LINE"
echo "$PROV_LINE" | grep -q "mode=unattended" || fail "settings does not show mode=unattended"
echo "$PROV_LINE" | grep -q "inventory=$INVENTORY_ID" || fail "settings does not show the provisioned inventory id"
echo "$PROV_LINE" | grep -q "(read-only)" || fail "settings does not mark the provisioning read-only"

say "unattended: presence still announced and roster live after DONE (D105/D117)"
PRESENCE_SENT_COUNT="$(timeout 20 $ADB logcat -d -s LdahP2p:I 2>/dev/null | grep -c "LDAH_PRESENCE_SENT state=idle" || true)"
echo "presence_after_settings_ms=$PRESENCE_AFTER_SETTINGS_MS presence_sent_lines=$PRESENCE_SENT_COUNT"
[ "${PRESENCE_SENT_COUNT:-0}" -ge 1 ] || fail "presence was not announced after DONE"

say "unattended: enroll the browser seat (paste public key, two distinct approvers)"
ui set seat_key_input "$CONSOLE_SEAT_DISPLAY"
ui tap seat_add_request
ui wait seat_result "RESULT=approval_requested"
REQ_TEXT="$(ui get seat_result)"
REQ_FP="$(echo "$REQ_TEXT" | sed -n 's/.* fp=\([0-9a-f]*\).*/\1/p')"
echo "seat confirmation (D97): harness fp=${REQ_FP:-none} page fp=${CONSOLE_SEAT_FP:-none}"
if [ -z "$REQ_FP" ] || [ "$REQ_FP" != "$CONSOLE_SEAT_FP" ]; then
  fail "seat fingerprint mismatch (D97): harness '${REQ_FP:-}' page '${CONSOLE_SEAT_FP:-}'"
fi
ui set approver_id_input "approver-c"
ui tap seat_approve_button
ui wait seat_result "RESULT=approved_1_of_2"
ui set approver_id_input "approver-d"
ui tap seat_approve_button
ui wait seat_result "RESULT=seat_enrolled"
ui get seat_list

say "unattended: console roster - tap to connect (no arm code), state.get, active knock refused, idle in 5 s, second tap without reconnect"
if ! timeout 180 node tools/p2p-console/console-run.mjs --phase roster --url "$PAGE_URL" --signal "$SIGNAL_URL" \
  --profile "$PROFILE" --inventory-id "$INVENTORY_ID" --window-min 5 --out "$CONSOLE_ROSTER" > "$CONSOLE_ROSTER_OUT" 2>&1; then
  cat "$CONSOLE_ROSTER_OUT"
  fail "console roster phase"
  ROSTER_OK=0
  DEVICE_ID=""
else
  cat "$CONSOLE_ROSTER_OUT"
  ROSTER_OK=1
  DEVICE_ID="$(python3 -c "import json;print(json.load(open('$CONSOLE_ROSTER'))['device_id'])")"
fi
echo "roster device id: ${DEVICE_ID:-none}"

say "unattended: negative cases from the Node peer (unenrolled knock refused, unknown device_id ignored)"
if [ ! -f "$PEER_CFG" ]; then
  fail "peer config missing"
else
  timeout 90 node tools/p2p-peer/unattended.mjs --mode negatives --config "$PEER_CFG" --log "$PEER_LOG" \
    --inventory-id "$INVENTORY_ID" --device-id "${DEVICE_ID:-}" > "$PEER_OUT" 2>&1
  PEER_RC=$?
  cat "$PEER_OUT"
  echo "peer negatives exit: $PEER_RC"
  [ "$PEER_RC" = "0" ] || fail "peer negatives exited $PEER_RC"
fi

say "unattended: kill the app process (not force-stop) -> presence returns within 5 minutes with no operator action"
timeout 30 $ADB shell input keyevent 3 || true
sleep 1
PID_BEFORE="$(timeout 30 $ADB shell pidof dev.ldah.harness 2>/dev/null | tr -d '\r' | awk '{print $1}')"
echo "harness pid before kill: ${PID_BEFORE:-none}"
if [ -z "$PID_BEFORE" ]; then
  fail "harness process not found before kill"
else
  timeout 30 $ADB shell "run-as dev.ldah.harness sh -c 'kill -9 $PID_BEFORE'" || fail "kill app process"
  T_KILL="$(date +%s%3N)"
  sleep 2
  PID_GONE="$(timeout 30 $ADB shell pidof dev.ldah.harness 2>/dev/null | tr -d '\r' | awk '{print $1}')"
  echo "harness pid right after kill: ${PID_GONE:-gone}"
  timeout 300 node tools/p2p-peer/unattended.mjs --mode wait-presence --config "$PEER_CFG" \
    --log "$PEER_KILL_LOG" --inventory-id "$INVENTORY_ID" --device-id "$DEVICE_ID" --timeout-ms 290000 > "$PEER_KILL_OUT" 2>&1
  KILL_RC=$?
  cat "$PEER_KILL_OUT"
  PRESENCE_RESTORE_MS=$(( $(date +%s%3N) - T_KILL ))
  if [ "$KILL_RC" != "0" ]; then fail "presence did not return after the process kill"; fi
  echo "presence restored after process kill: ${PRESENCE_RESTORE_MS} ms"
  if [ "$PRESENCE_RESTORE_MS" -gt 300000 ]; then fail "presence returned after ${PRESENCE_RESTORE_MS} ms (limit 300000 ms)"; fi
  PID_AFTER="$(timeout 30 $ADB shell pidof dev.ldah.harness 2>/dev/null | tr -d '\r' | awk '{print $1}')"
  echo "harness pid after restart: ${PID_AFTER:-none}"
  [ -n "$PID_AFTER" ] || fail "harness process did not restart after the kill"
fi

say "unattended: no inbound listener owned by the harness (ss -lntup)"
PID_NOW="$(timeout 30 $ADB shell pidof dev.ldah.harness 2>/dev/null | tr -d '\r' | awk '{print $1}')"
timeout 30 $ADB shell ss -lntup > "$SS_OUT" 2>&1 || true
if [ -n "$PID_NOW" ]; then
  LISTEN_BY_HARNESS="$(grep -c "pid=$PID_NOW[,)]" "$SS_OUT" || true)"
else
  LISTEN_BY_HARNESS="unknown"
fi
echo "listening sockets owned by harness pid ${PID_NOW:-none}: ${LISTEN_BY_HARNESS}"
grep "pid=$PID_NOW[,)]" "$SS_OUT" || echo "(no ss line matches the harness pid)"
[ "$LISTEN_BY_HARNESS" = "0" ] || fail "harness owns a listening socket (ss -lntup)"

say "unattended: hand-off (D121/D122) - export, share sheet, chooser return, signature, install"
timeout 30 $ADB shell am start -n dev.ldah.harness/.settings.LauncherAlias --es section handoff >/dev/null || fail "am start Settings (handoff)"
ui wait handoff_result "RESULT=idle" 45 || fail "Settings screen did not open for the hand-off card"
ui tap handoff_button || fail "handoff button"
# The chooser may return before a UI poll sees RESULT=offered (it cancelled immediately on
# the emulator), so wait for the LDAH_HANDOFF_OFFERED log instead of a transient UI text.
HANDOFF_OFFERED_LOG=0
for _ in $(seq 1 180); do
  if timeout 20 $ADB logcat -d -s LdahHandoff:I 2>/dev/null | grep -q "LDAH_HANDOFF_OFFERED"; then HANDOFF_OFFERED_LOG=1; break; fi
  sleep 0.5
done
echo "handoff_offered logged after tapping the button: $HANDOFF_OFFERED_LOG"
[ "$HANDOFF_OFFERED_LOG" = "1" ] || fail "handoff_offered was not audited/logged after tapping the hand-off button"
HANDOFF_LINE="$(timeout 20 $ADB logcat -d -s LdahHandoff:I 2>/dev/null | grep -m1 "LDAH_HANDOFF_OFFERED" || true)"
echo "handoff offered line: $HANDOFF_LINE"
sleep 1
timeout 30 $ADB shell input keyevent 4 || true
HANDOFF_SHARED_LOG=0
for _ in $(seq 1 40); do
  if timeout 20 $ADB logcat -d -s LdahHandoff:I 2>/dev/null | grep -q "LDAH_HANDOFF_SHARED"; then HANDOFF_SHARED_LOG=1; break; fi
  sleep 0.5
done
echo "handoff_shared logged after chooser return: $HANDOFF_SHARED_LOG"
[ "$HANDOFF_SHARED_LOG" = "1" ] || fail "handoff_shared was not audited/logged when the share chooser returned"
EXPORT_NAME="$(timeout 20 $ADB shell run-as dev.ldah.harness ls files/handoff 2>/dev/null | tr -d '\r' | grep '\.apk$' | head -1)"
echo "exported installer on device: ${EXPORT_NAME:-none}"
[ -n "$EXPORT_NAME" ] || fail "exported APK not found in files/handoff"
timeout 90 $ADB exec-out run-as dev.ldah.harness cat "files/handoff/$EXPORT_NAME" > "$EXPORTED_APK" || fail "could not pull the exported APK"
EXPORT_BYTES="$(stat -c%s "$EXPORTED_APK")"
EXPORT_SHA="$(sha256sum "$EXPORTED_APK" | awk '{print $1}')"
BASE_PATH="$(timeout 20 $ADB shell pm path dev.ldah.harness 2>/dev/null | tr -d '\r' | sed -n 's/^package://p' | head -1)"
timeout 90 $ADB exec-out run-as dev.ldah.harness cat "$BASE_PATH" > "$BASE_APK_COPY" 2>/dev/null || timeout 90 $ADB exec-out cat "$BASE_PATH" > "$BASE_APK_COPY" 2>/dev/null || true
BASE_SHA="$(sha256sum "$BASE_APK_COPY" 2>/dev/null | awk '{print $1}')"
APK_SHA="$(sha256sum "$APK" | awk '{print $1}')"
echo "exported_bytes=$EXPORT_BYTES exported_sha256=$EXPORT_SHA installed_base_sha256=$BASE_SHA built_apk_sha256=$APK_SHA base_path=$BASE_PATH"
[ "$EXPORT_SHA" = "$BASE_SHA" ] || fail "exported APK sha256 does not equal the installed base.apk"
APKSIGNER="$(find "${ANDROID_HOME:-/usr/local/lib/android/sdk}/build-tools" -name apksigner -type f 2>/dev/null | sort | tail -1)"
"$APKSIGNER" verify --verbose "$EXPORTED_APK" > "$HANDOFF_INFO" 2>&1 || fail "apksigner verify failed on the exported APK"
{
  echo "exported_file=$EXPORT_NAME"
  echo "exported_bytes=$EXPORT_BYTES"
  echo "exported_sha256=$EXPORT_SHA"
  echo "installed_base_sha256=$BASE_SHA"
  echo "built_apk_sha256=$APK_SHA"
  echo "apksigner_verify=OK"
  echo "handoff_shared_logged=$HANDOFF_SHARED_LOG"
} >> "$HANDOFF_INFO"
timeout 180 $ADB install -r "$EXPORTED_APK" > "$HANDOFF_INFO.install" 2>&1 && echo "install_r=OK" >> "$HANDOFF_INFO" || fail "adb install -r of the exported APK failed"
cat "$HANDOFF_INFO"
# The reinstall restarts the process; wait for it and for Settings to be reachable again.
for _ in $(seq 1 30); do
  if timeout 10 $ADB shell echo ok >/dev/null 2>&1; then break; fi
  sleep 1
done
sleep 2

say "unattended: collect the ledger and logcat"
sleep 2
timeout 60 $ADB logcat -d -s LdahP2p:I LdahOnboard:I LdahOnboarding:I LdahRelease:I LdahSetup:I LdahHandoff:I scrcpy:I > "$LOGCAT" 2>/dev/null || true
timeout 30 $ADB shell run-as dev.ldah.harness cat files/audit/ledger.jsonl > "$LEDGER" 2>/dev/null || true
echo "ledger rows on device: $(grep -c . "$LEDGER" 2>/dev/null || echo 0)"
echo "--- harness presence/P2P logcat (selected) ---"
grep -E "LDAH_PRESENCE_|LDAH_P2P_|LDAH_SESSION_ACTIVE|LDAH_INDICATOR_" "$LOGCAT" | tail -60 || true

echo "--- onboarding logcat (selected) ---"
grep -E "LDAH_ONBOARD_|LDAH_PRIVILEGE_|LDAH_TRANSPORT_|LDAH_SHELL_TRANSPORT|LDAH_SELF_HEAL_" "$LOGCAT" | tail -80 || true

say "unattended: ledger verification (--expect-unattended --expect-onboard)"
if python3 .github/scripts/verify_ledger.py "$LEDGER" --expect-unattended --expect-onboard | tee "$LEDGER_CHECK"; then
  LEDGER_OK=1
else
  LEDGER_OK=0
  fail "verify_ledger --expect-unattended --expect-onboard"
fi

say "unattended: onboarding evidence checks (D110-D117)"
ONBOARD_WAIT=0; ONBOARD_LOCKED_WAIT=0; ONBOARD_NOWIFI_WAIT=0; ONBOARD_ATTEMPT=0; ONBOARD_DONE=0; ONBOARD_WALK_FAIL=0; ONBOARD_CURTAIN_UP=0; ONBOARD_GRANT=0
grep -q "LDAH_ONBOARD_WAIT reason=" "$LOGCAT" && ONBOARD_WAIT=$(grep -c "LDAH_ONBOARD_WAIT reason=" "$LOGCAT")
grep -qE "LDAH_ONBOARD_WAIT reason=(device_locked|screen_off)" "$LOGCAT" && ONBOARD_LOCKED_WAIT=1
grep -q "LDAH_ONBOARD_WAIT reason=no_wifi" "$LOGCAT" && ONBOARD_NOWIFI_WAIT=1
grep -q "LDAH_ONBOARD_ATTEMPT start reason=" "$LOGCAT" && ONBOARD_ATTEMPT=$(grep -c "LDAH_ONBOARD_ATTEMPT start reason=" "$LOGCAT")
grep -q "LDAH_ONBOARD_DONE" "$LOGCAT" && ONBOARD_DONE=1
grep -q "LDAH_ONBOARD_WALK_FAIL" "$LOGCAT" && ONBOARD_WALK_FAIL=$(grep -c "LDAH_ONBOARD_WALK_FAIL" "$LOGCAT")
grep -q "LDAH_ONBOARD_CURTAIN_UP" "$LOGCAT" && ONBOARD_CURTAIN_UP=$(grep -c "LDAH_ONBOARD_CURTAIN_UP" "$LOGCAT")
grep -q "LDAH_ONBOARD_GRANT" "$LOGCAT" && ONBOARD_GRANT=1
echo "onboard_wait=$ONBOARD_WAIT locked_wait=$ONBOARD_LOCKED_WAIT nowifi_wait=$ONBOARD_NOWIFI_WAIT attempts=$ONBOARD_ATTEMPT done=$ONBOARD_DONE walk_fail=${ONBOARD_WALK_FAIL:-0} curtain_up=${ONBOARD_CURTAIN_UP:-0} grant=$ONBOARD_GRANT shell_after_wifi_off=${SHELL_SURVIVED_WIFI_OFF:-0}"
[ "${ONBOARD_WAIT:-0}" -ge 2 ] || fail "fewer than 2 onboard_wait log lines"
[ "$ONBOARD_LOCKED_WAIT" = "1" ] || fail "no onboard_wait with reason device_locked/screen_off in logcat"
[ "$ONBOARD_NOWIFI_WAIT" = "1" ] || fail "no onboard_wait with reason no_wifi in logcat"
[ "${ONBOARD_ATTEMPT:-0}" = "1" ] || fail "expected exactly one onboarding attempt, saw ${ONBOARD_ATTEMPT:-0}"
[ "$ONBOARD_DONE" = "1" ] || fail "onboarding DONE not logged"
[ "${ONBOARD_WALK_FAIL:-0}" = "0" ] || fail "an onboarding walk failed in logcat"
[ "${ONBOARD_CURTAIN_UP:-0}" -ge 1 ] || fail "curtain up not logged"
[ "$ONBOARD_GRANT" = "1" ] || fail "WRITE_SECURE_SETTINGS grant step not logged"

say "unattended: slice 24 evidence (D118-D125)"
HANDOFF_PROMPTED_LINES="$(grep -c "LDAH_HANDOFF_PROMPTED" "$LOGCAT" 2>/dev/null || true)"
HANDOFF_OFFERED_LINES="$(grep -c "LDAH_HANDOFF_OFFERED" "$LOGCAT" 2>/dev/null || true)"
HANDOFF_SHARED_LINES="$(grep -c "LDAH_HANDOFF_SHARED" "$LOGCAT" 2>/dev/null || true)"
FIRST_RUN_CARD_LINES="$(grep -c "LDAH_FIRST_RUN_CARD shown=1" "$FIRST_RUN_LOGCAT" 2>/dev/null || true)"
FIRST_RUN_BOUND_LINES="$(grep -c "LDAH_FIRST_RUN_BOUND" "$FIRST_RUN_LOGCAT" 2>/dev/null || true)"
echo "handoff_prompted_lines=${HANDOFF_PROMPTED_LINES:-0} handoff_offered_lines=${HANDOFF_OFFERED_LINES:-0} handoff_shared_lines=${HANDOFF_SHARED_LINES:-0} first_run_card=${FIRST_RUN_CARD_LINES:-0} first_run_bound=${FIRST_RUN_BOUND_LINES:-0} first_run_card_gone=$CARD_GONE"
[ "${HANDOFF_PROMPTED_LINES:-0}" = "1" ] || fail "expected 1 hand-off prompt after the first successful session (7-day window), saw ${HANDOFF_PROMPTED_LINES:-0}"
[ "${HANDOFF_OFFERED_LINES:-0}" -ge 1 ] || fail "handoff_offered not logged"
[ "${HANDOFF_SHARED_LINES:-0}" -ge 1 ] || fail "handoff_shared not logged when the chooser returned"
[ "${FIRST_RUN_CARD_LINES:-0}" -ge 1 ] || fail "first-run card not logged"
[ "${FIRST_RUN_BOUND_LINES:-0}" -ge 1 ] || fail "first-run card did not disappear on Accessibility bind"

# D127 (Slice 25): provisioning has no ice_servers -> the default one public STUN entry is
# applied on the harness; the audit row carries the entry count and the TURN flag only.
say "unattended: slice 25 ICE config evidence (D127)"
ICE_CONFIG_LINES="$(grep -c "LDAH_ICE_CONFIG entries=1 turn=false" "$LOGCAT" 2>/dev/null || true)"
ICE_CFG_ROWS="$(grep -c '"event_type":"ice_config_applied"' "$LEDGER" 2>/dev/null || true)"
ICE_CFG_TURN_ROWS="$(grep '"event_type":"ice_config_applied"' "$LEDGER" 2>/dev/null | grep -c '"turn":false' || true)"
echo "logcat_ice_config_default_lines=${ICE_CONFIG_LINES:-0} ledger_ice_config_rows=${ICE_CFG_ROWS:-0} ledger_ice_config_turn_false_rows=${ICE_CFG_TURN_ROWS:-0}"
[ "${ICE_CONFIG_LINES:-0}" -ge 1 ] || fail "LDAH_ICE_CONFIG entries=1 turn=false not logged (D127 default STUN)"
[ "${ICE_CFG_ROWS:-0}" -ge 1 ] || fail "ledger has no ice_config_applied row"
[ "${ICE_CFG_TURN_ROWS:-0}" -ge 1 ] || fail "no ice_config_applied row with turn=false"
if grep '"event_type":"ice_config_applied"' "$LEDGER" 2>/dev/null | grep -qE '"credential"|"username"'; then
  fail "ice_config_applied row carries credentials"
fi

say "unattended: evidence checks (logcat and artifacts, no arm code anywhere)"
PRESENCE_START=0; PRESENCE_ACCEPTED=0; SESSION_ACTIVE=0; ESTABLISHED=0; KNOCK_UNKNOWN=0; KNOCK_ACTIVE=0; PRESENCE_IDLE=0; INDICATOR_SKIPPED=0; INDICATOR_UP=0
grep -q "LDAH_PRESENCE_START mode=unattended" "$LOGCAT" && PRESENCE_START=1
grep -q "LDAH_PRESENCE_KNOCK_ACCEPTED" "$LOGCAT" && PRESENCE_ACCEPTED=$(grep -c "LDAH_PRESENCE_KNOCK_ACCEPTED" "$LOGCAT")
grep -q "LDAH_SESSION_ACTIVE" "$LOGCAT" && SESSION_ACTIVE=$(grep -c "LDAH_SESSION_ACTIVE" "$LOGCAT")
grep -q "LDAH_P2P_SESSION_ESTABLISHED candidate_pair=" "$LOGCAT" && ESTABLISHED=$(grep -c "LDAH_P2P_SESSION_ESTABLISHED candidate_pair=" "$LOGCAT")
grep -q "LDAH_PRESENCE_KNOCK_REJECTED reason=unknown_knocker" "$LOGCAT" && KNOCK_UNKNOWN=1
grep -q "LDAH_PRESENCE_KNOCK_REJECTED reason=session_active" "$LOGCAT" && KNOCK_ACTIVE=1
grep -q "LDAH_PRESENCE_STATE state=idle" "$LOGCAT" && PRESENCE_IDLE=$(grep -c "LDAH_PRESENCE_STATE state=idle" "$LOGCAT")
grep -q "LDAH_INDICATOR_SKIPPED reason=unattended" "$LOGCAT" && INDICATOR_SKIPPED=$(grep -c "LDAH_INDICATOR_SKIPPED reason=unattended" "$LOGCAT")
grep -q "LDAH_INDICATOR_UP" "$LOGCAT" && INDICATOR_UP=1
echo "presence_start=$PRESENCE_START knocks_accepted=$PRESENCE_ACCEPTED sessions_active=$SESSION_ACTIVE established=$ESTABLISHED knock_unknown=$KNOCK_UNKNOWN knock_active=$KNOCK_ACTIVE presence_idle=$PRESENCE_IDLE indicator_skipped=$INDICATOR_SKIPPED indicator_up=$INDICATOR_UP"
[ "$PRESENCE_START" = "1" ] || fail "presence service did not start"
[ "${PRESENCE_ACCEPTED:-0}" -ge 2 ] || fail "presence knocks accepted < 2 (first and second session)"
[ "${SESSION_ACTIVE:-0}" -ge 2 ] || fail "session_active rows/logs < 2"
[ "${ESTABLISHED:-0}" -ge 2 ] || fail "unattended sessions established < 2"
[ "$KNOCK_UNKNOWN" = "1" ] || fail "unenrolled knock refusal not observed in logcat"
[ "$KNOCK_ACTIVE" = "1" ] || fail "knock-while-active refusal not observed in logcat"
[ "${PRESENCE_IDLE:-0}" -ge 2 ] || fail "device did not return to presence idle after both sessions"
[ "${INDICATOR_SKIPPED:-0}" -ge 2 ] || fail "indicator policy (D108): overlay skip not observed in unattended mode"
[ "$INDICATOR_UP" = "0" ] || fail "indicator overlay was drawn in unattended mode with indicator=off"

# D109: NO 12-character arm code anywhere (logcat, ledger, artifacts, poll).
ARM_CODE_PATTERN='[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}'
# Strip lowercase UUIDs first: a UUID part such as 6427-4532-4667 has the same shape.
UUID_STRIP='s/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}//g'
ARM_HITS=0
for f in "$LOGCAT" "$LEDGER" "$POLL" "$CONSOLE_ROSTER" "$PEER_LOG" "$SIG_LOG"; do
  [ -f "$f" ] || continue
  n="$(sed -E "$UUID_STRIP" "$f" 2>/dev/null | grep -cE "$ARM_CODE_PATTERN" 2>/dev/null || true)"
  if [ "${n:-0}" != "0" ]; then
    echo "arm-code-shaped text in $f: $n"
    ARM_HITS=$((ARM_HITS + n))
  fi
done
ARM_CODE_WORD="$(grep -c "ARM CODE" "$LOGCAT" 2>/dev/null || true)"
LEDGER_ARM_CODE="$(grep -c "arm_code" "$LEDGER" 2>/dev/null || true)"
echo "arm_code_pattern_hits=$ARM_HITS arm_code_log_text=$ARM_CODE_WORD ledger_arm_code_field=$LEDGER_ARM_CODE"
[ "$ARM_HITS" = "0" ] || fail "a 12-character arm code shaped string was found in the artifacts"
[ "${ARM_CODE_WORD:-0}" = "0" ] || fail "arm code text found in logcat"
[ "${LEDGER_ARM_CODE:-0}" = "0" ] || fail "arm_code field found in the ledger"
ARM_LEAK="$ARM_HITS"

say "unattended: signalling stub checks (presence room frames, kinds only, no leak)"
PRESENCE_FRAMES="$(grep -c '"kind":"presence"' "$SIG_LOG" || true)"
KNOCK_FRAMES="$(grep -c '"kind":"knock"' "$SIG_LOG" || true)"
SIGNAL_LEAK=0
if grep -qiE "sdp|signature|envelope|v=0|arm_code" "$SIG_LOG"; then SIGNAL_LEAK=1; fi
echo "presence_frames=$PRESENCE_FRAMES knock_frames=$KNOCK_FRAMES signal_leak=$SIGNAL_LEAK"
[ "${PRESENCE_FRAMES:-0}" -ge 2 ] || fail "stub did not see presence frames"
[ "${KNOCK_FRAMES:-0}" -ge 2 ] || fail "stub did not see presence knocks"
[ "$SIGNAL_LEAK" = "0" ] || fail "signalling log leaked content (D79)"

say "unattended: reboot truth (D118-D120) - no Wi-Fi: shell_unavailable; Wi-Fi up: restore via TLS + tcpip:5555"
SHELL_BACK="1"; SHELL_BACK_AFTER_BOOT_MS="skipped"; BOOT_ATTEMPTS=0; BOOT_PRESENCE=0
BOOT_UNAVAILABLE=0; BOOT_WIFI_RESTORE_MS="skipped"; BOOT_TCP_PROP="skipped"; BOOT_5555_AT_BOOT="skipped"; BOOT_RESTORED=0
if [ "$REBOOT_CHECK" = "1" ]; then
  # Slice 24 D119/D120: on this emulator image adbd listens on 5555 at boot by itself
  # (getprop service.adb.tcp.port is empty). A real device has no listener after a reboot.
  # To exercise the real-device condition, the persisted durable endpoint is pointed at a
  # closed spare port (5557) for the reboot; the boot restore path must then bring 5555 back
  # over the wireless-debugging TLS path once Wi-Fi is up. Reported explicitly.
  BOOT_STATE="$(mktemp)"
  timeout 30 $ADB shell run-as dev.ldah.harness cat files/onboarding/state.json 2>/dev/null | tr -d '\r' | python3 -c "import json,sys; d=json.load(sys.stdin); d['state']='done'; d['transport']='fixed'; d['transport_port']=5557; d['transport_decided']=True; d['restore_pending']=False; print(json.dumps(d,separators=(',',':')))" > "$BOOT_STATE"
  [ -s "$BOOT_STATE" ] || fail "could not prepare the durable-endpoint state for the reboot check"
  cat "$BOOT_STATE" | timeout 30 $ADB shell "run-as dev.ldah.harness sh -c 'cat > files/onboarding/state.json'" || fail "could not write the boot state"
  echo "state before reboot (durable endpoint set to closed spare port 5557): $(cat "$BOOT_STATE")"
  timeout 30 $ADB shell svc wifi disable || true
  sleep 2
  timeout 30 $ADB logcat -c || true
  timeout 30 $ADB reboot || fail "adb reboot"
  timeout 180 $ADB wait-for-device || fail "emulator did not come back after reboot"
  BOOTED=0
  for _ in $(seq 1 180); do
    if [ "$(timeout 20 $ADB shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then BOOTED=1; break; fi
    sleep 1
  done
  T_BOOT="$(date +%s%3N)"
  echo "reboot: sys.boot_completed=$BOOTED"
  [ "$BOOTED" = "1" ] || fail "device did not finish booting after reboot"
  timeout 30 $ADB reverse "tcp:$PORT" "tcp:$PORT" || true
  BOOT_TCP_PROP="$(timeout 20 $ADB shell getprop service.adb.tcp.port 2>/dev/null | tr -d '\r')"
  timeout 30 $ADB shell ss -lntup > "$BOOT_SS" 2>&1 || true
  BOOT_5555_AT_BOOT=0
  if grep -E "LISTEN" "$BOOT_SS" 2>/dev/null | grep -q ":5555 "; then BOOT_5555_AT_BOOT=1; fi
  echo "after reboot: getprop service.adb.tcp.port='${BOOT_TCP_PROP:-empty}' emulator_default_listener_5555=$BOOT_5555_AT_BOOT (durable endpoint was set to 5557)"
  BOOT_UNAVAILABLE=0
  for _ in $(seq 1 90); do
    if timeout 20 $ADB logcat -d -s LdahOnboard:I 2>/dev/null | grep -q "LDAH_SHELL_UNAVAILABLE reason=reboot_no_wifi"; then BOOT_UNAVAILABLE=1; break; fi
    sleep 1
  done
  echo "boot with Wi-Fi off: shell_unavailable reason=reboot_no_wifi seen=$BOOT_UNAVAILABLE"
  [ "$BOOT_UNAVAILABLE" = "1" ] || fail "shell_unavailable reason=reboot_no_wifi was not audited/logged after reboot without Wi-Fi"
  BOOT_OK_FALSE="$(timeout 20 $ADB logcat -d -s LdahOnboard:I 2>/dev/null | grep -c "LDAH_BOOT_SHELL mode=durable ok=false" || true)"
  echo "boot with Wi-Fi off: durable probes ok=false lines=${BOOT_OK_FALSE:-0}"
  timeout 30 $ADB shell svc wifi enable || fail "svc wifi enable (boot restore)"
  BOOT_RESTORED=0
  for _ in $(seq 1 150); do
    if timeout 20 $ADB logcat -d -s LdahOnboard:I 2>/dev/null | grep -q "LDAH_BOOT_SHELL mode=wifi ok=true"; then BOOT_RESTORED=1; break; fi
    sleep 1
  done
  SHELL_BACK_AFTER_BOOT_MS=$(( $(date +%s%3N) - T_BOOT ))
  echo "boot with Wi-Fi on: restored=$BOOT_RESTORED boot_to_restore_ms=$SHELL_BACK_AFTER_BOOT_MS"
  [ "$BOOT_RESTORED" = "1" ] || fail "the shell was not restored via the Wi-Fi path after reboot"
  # The restore's tcpip:5555 restart drops `adb reverse` tunnels again; re-add the CI one.
  sleep 2
  timeout 30 $ADB reverse "tcp:$PORT" "tcp:$PORT" || true
  for _ in $(seq 1 30); do
    if timeout 10 $ADB shell echo ok >/dev/null 2>&1; then break; fi
    sleep 1
  done
  timeout 30 $ADB logcat -d -s LdahOnboard:I LdahP2p:I LdahOnboarding:I LdahSetup:I LdahHandoff:I > "$BOOT_LOGCAT" 2>/dev/null || true
  BOOT_SHELL_LINE="$(grep -m1 "LDAH_BOOT_SHELL mode=wifi ok=true" "$BOOT_LOGCAT" || true)"
  echo "boot restore line: ${BOOT_SHELL_LINE:-none}"
  BOOT_WIFI_RESTORE_MS="$(echo "$BOOT_SHELL_LINE" | sed -n 's/.*restore_ms=\([0-9]*\).*/\1/p' | tail -1)"
  BOOT_STATE_AFTER="$(timeout 30 $ADB shell run-as dev.ldah.harness cat files/onboarding/state.json 2>/dev/null | tr -d '\r')"
  echo "state after boot restore: $BOOT_STATE_AFTER"
  echo "$BOOT_STATE_AFTER" | grep -q '"transport_port":5555' || fail "state transport_port is not back to 5555 after boot restore"
  BOOT_ATTEMPTS="$(grep -c "LDAH_ONBOARD_ATTEMPT start reason=" "$BOOT_LOGCAT" || true)"
  BOOT_PRESENCE="$(grep -c "LDAH_PRESENCE_START mode=unattended" "$BOOT_LOGCAT" || true)"
  echo "boot: presence_starts=${BOOT_PRESENCE:-0} new_onboard_attempts=${BOOT_ATTEMPTS:-0}"
  [ "${BOOT_ATTEMPTS:-0}" = "0" ] || fail "an onboarding attempt started after reboot although state is DONE"
  {
    echo "boot_tcp_port_prop=${BOOT_TCP_PROP:-empty}"
    echo "emulator_default_listener_5555_at_boot=$BOOT_5555_AT_BOOT"
    echo "boot_without_wifi_unavailable_logged=$BOOT_UNAVAILABLE"
    echo "boot_without_wifi_durable_ok_false=${BOOT_OK_FALSE:-0}"
    echo "boot_wifi_on_restore=$BOOT_RESTORED"
    echo "boot_to_restore_ms=$SHELL_BACK_AFTER_BOOT_MS"
    echo "boot_restore_ms=${BOOT_WIFI_RESTORE_MS:-none}"
    echo "boot_restore_line=${BOOT_SHELL_LINE:-none}"
    echo "boot_new_attempts=${BOOT_ATTEMPTS:-0}"
    echo "boot_presence_starts=${BOOT_PRESENCE:-0}"
  } > "$BOOT_SHELL"
  cat "$BOOT_SHELL"
  echo "shell_back_after_boot_ms=${SHELL_BACK_AFTER_BOOT_MS}" >> "$ONBOARD_TIMINGS"
  echo "shell_back_after_boot=$BOOT_RESTORED" >> "$ONBOARD_TIMINGS"
  echo "boot_new_attempts=${BOOT_ATTEMPTS:-0}" >> "$ONBOARD_TIMINGS"
  echo "boot_presence_starts=${BOOT_PRESENCE:-0}" >> "$ONBOARD_TIMINGS"
  # Final ledger (includes the boot rows: adb_enabled boot, shell_unavailable) and re-verify.
  timeout 30 $ADB shell run-as dev.ldah.harness cat files/audit/ledger.jsonl > "$LEDGER" 2>/dev/null || true
  if python3 .github/scripts/verify_ledger.py "$LEDGER" --expect-unattended --expect-onboard | tee "$LEDGER_CHECK"; then
    LEDGER_OK=1
  else
    LEDGER_OK=0
    fail "verify_ledger --expect-unattended --expect-onboard after reboot"
  fi
  # Final arm-code scan over pre-reboot + boot artifacts and the final ledger.
  ARM_HITS=0
  for f in "$LOGCAT" "$BOOT_LOGCAT" "$LEDGER" "$POLL" "$CONSOLE_ROSTER" "$PEER_LOG" "$SIG_LOG"; do
    [ -f "$f" ] || continue
    n="$(sed -E "$UUID_STRIP" "$f" 2>/dev/null | grep -cE "$ARM_CODE_PATTERN" 2>/dev/null || true)"
    if [ "${n:-0}" != "0" ]; then
      echo "arm-code-shaped text in $f: $n"
      ARM_HITS=$((ARM_HITS + n))
    fi
  done
  ARM_LEAK="$ARM_HITS"
  echo "post-reboot arm_code_pattern_hits=$ARM_LEAK"
  [ "$ARM_LEAK" = "0" ] || fail "a 12-character arm code shaped string was found after reboot"
  grep -q "shell_unavailable" "$LEDGER" || fail "shell_unavailable row missing from the final ledger"
else
  echo "reboot check skipped (LDAH_ONBOARD_REBOOT_CHECK=$REBOOT_CHECK)"
fi

say "unattended: numbers"
PRESENCE_SEEN_MS=""; KNOCK_TO_BOUND_MS=""; FIRST_STATE_MS=""; IDLE_MS=""; SECOND_BOUND_MS=""
[ -f "$CONSOLE_ROSTER" ] && PRESENCE_SEEN_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_ROSTER')).get('presence_seen_ms',''))")"
[ -f "$CONSOLE_ROSTER" ] && KNOCK_TO_BOUND_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_ROSTER')).get('knock_to_bound_ms',''))")"
[ -f "$CONSOLE_ROSTER" ] && FIRST_STATE_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_ROSTER')).get('first_state_get_ms',''))")"
[ -f "$CONSOLE_ROSTER" ] && IDLE_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_ROSTER')).get('idle_after_session_end_ms',''))")"
[ -f "$CONSOLE_ROSTER" ] && SECOND_BOUND_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_ROSTER')).get('second_session_bound_ms',''))")"
APK_DELTA="$(sed -n 's/^apk_delta_bytes=//p' "$APK_SIZE" | head -1)"
echo "RESULT: UNATTENDED onboard trigger_to_attempt_start_ms=${WALK_START_MS:-none} walk_ms=${WALK_MS:-none} curtain_ms=${CURTAIN_MS:-none} trigger_to_done_ms=${DONE_MS:-none} curtain_seen=${CURTAIN_SEEN:-0} curtain_gone=${CURTAIN_GONE:-0} transport=${CHOSEN_TRANSPORT:-none} transport_port=${CHOSEN_PORT:-none} shell_after_wifi_off=${SHELL_SURVIVED_WIFI_OFF:-0} privilege=${PRIV_LINE:-none}"
echo "RESULT: UNATTENDED onboard_reboot shell_back_after_boot_ms=${SHELL_BACK_AFTER_BOOT_MS:-none} boot_restore_ms=${BOOT_WIFI_RESTORE_MS:-none} boot_new_attempts=${BOOT_ATTEMPTS:-0} boot_presence_starts=${BOOT_PRESENCE:-0} boot_tcp_port_prop=${BOOT_TCP_PROP:-empty} emulator_default_listener_5555=${BOOT_5555_AT_BOOT:-skipped} boot_shell_unavailable=${BOOT_UNAVAILABLE:-0} wifi_restore_ok=${BOOT_RESTORED:-0}"
echo "RESULT: UNATTENDED slice25 ice_config_default_lines=${ICE_CONFIG_LINES:-0} ice_config_applied_rows=${ICE_CFG_ROWS:-0} ice_config_turn_false_rows=${ICE_CFG_TURN_ROWS:-0}"
echo "RESULT: UNATTENDED slice24 adb_enabled=${ADB_ENABLED_LINE:-none} already_listening_5555=$(echo "$TRANSPORT_BEFORE_LINE" | sed -n 's/.*already_listening_5555=\([a-z]*\).*/\1/p') tcp_port_before=$(echo "$TRANSPORT_BEFORE_LINE" | sed -n 's/.*service_adb_tcp_port=\([^ ]*\).*/\1/p') tcp_port_after=$(echo "$TRANSPORT_AFTER_LINE" | sed -n 's/.*service_adb_tcp_port=\([^ ]*\).*/\1/p') spare_verified=$(echo "$TRANSPORT_PROOF_LINE" | sed -n 's/.*spare_verified=\([a-z]*\).*/\1/p') back_on_fixed=$(echo "$TRANSPORT_PROOF_LINE" | sed -n 's/.*back_on_fixed=\([a-z]*\).*/\1/p') first_run_card_gone=${CARD_GONE:-0} handoff_prompted=${HANDOFF_PROMPTED_LINES:-0} handoff_offered=${HANDOFF_OFFERED_LINES:-0} handoff_shared=${HANDOFF_SHARED_LINES:-0}"
echo "RESULT: UNATTENDED presence_after_settings_ms=${PRESENCE_AFTER_SETTINGS_MS:--1} presence_after_launch_ms=see_onboard_logs presence_seen_ms=${PRESENCE_SEEN_MS:-none} knock_to_bound_ms=${KNOCK_TO_BOUND_MS:-none} first_state_get_ms=${FIRST_STATE_MS:-none} idle_after_session_end_ms=${IDLE_MS:-none} second_session_bound_ms=${SECOND_BOUND_MS:-none} presence_restore_after_kill_ms=${PRESENCE_RESTORE_MS:-none}"
echo "RESULT: UNATTENDED ledger_rows=$(grep -c . "$LEDGER" 2>/dev/null || echo 0) ledger_chain_ok=${LEDGER_OK:-0} arm_codes=$ARM_LEAK listening_sockets=${LISTEN_BY_HARNESS:-unknown} indicator_skipped=$INDICATOR_SKIPPED"
echo "RESULT: UNATTENDED apk_attended_bytes=$(sed -n 's/^apk_attended_bytes=//p' "$APK_SIZE" | head -1) apk_unattended_bytes=$(sed -n 's/^apk_unattended_bytes=//p' "$APK_SIZE" | head -1) apk_delta_bytes=${APK_DELTA:-unknown}"
echo "RESULT: $ARM_LEAK arm codes across artifacts"

if [ "$RESULT_FAIL" = "0" ] && [ "${ROSTER_OK:-0}" = "1" ] && [ "$LEDGER_OK" = "1" ] && [ "$ARM_LEAK" = "0" ] \
  && [ "${PRESENCE_AFTER_SETTINGS_MS:--1}" != "-1" ] && [ "${PRESENCE_RESTORE_MS:--1}" != "-1" ] \
  && [ "${LISTEN_BY_HARNESS:-unknown}" = "0" ] && [ "$PRESENCE_START" = "1" ] && [ "$ESTABLISHED" -ge 2 ] \
  && [ "${ONBOARD_DONE:-0}" = "1" ] && [ "${ONBOARD_ATTEMPT:-0}" = "1" ] && [ "${SHELL_SURVIVED_WIFI_OFF:-0}" = "1" ] \
  && [ "${CURTAIN_SEEN:-0}" = "1" ] && [ "${CURTAIN_GONE:-0}" = "1" ] && [ "${SHELL_BACK:-0}" = "1" ] \
  && [ "${BOOT_ATTEMPTS:-0}" = "0" ] && [ "${CURTAIN_IN_WAIT:-0}" = "0" ] && [ "${ATTEMPTS_IN_WAIT:-0}" = "0" ] \
  && [ "${CARD_GONE:-0}" = "1" ] && [ "${HANDOFF_SHARED_LOG:-0}" = "1" ] && [ "${HANDOFF_PROMPTED_LINES:-0}" = "1" ] \
  && [ "${ICE_CONFIG_LINES:-0}" -ge 1 ] && [ "${ICE_CFG_ROWS:-0}" -ge 1 ] \
  && [ "${BOOT_UNAVAILABLE:-0}" = "1" ] && [ "${BOOT_RESTORED:-0}" = "1" ] && [ "${SHELL_BACK_AFTER_BOOT_MS:-0}" != "skipped" ]; then
  echo "RESULT: UNATTENDED OK"
  exit 0
fi
echo "RESULT: UNATTENDED FAIL"
exit 1
