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
timeout 30 $ADB logcat -c

say "unattended: launch the app (process start starts the presence service), read provisioning read-only"
T_LAUNCH="$(date +%s%3N)"
timeout 30 $ADB shell am start -n dev.ldah.harness/.settings.LauncherAlias --es section p2p || fail "am start Settings"
ui wait seat_result "RESULT=idle" 30 || fail "Settings screen did not open"
ui wait p2p_signalling_url_result "RESULT=provisioned" 20 || fail "provisioned settings were not shown read-only"
PROV_LINE="$(ui get p2p_signalling_url_result)"
echo "settings provisioning line: $PROV_LINE"
echo "$PROV_LINE" | grep -q "mode=unattended" || fail "settings does not show mode=unattended"
echo "$PROV_LINE" | grep -q "inventory=$INVENTORY_ID" || fail "settings does not show the provisioned inventory id"
echo "$PROV_LINE" | grep -q "(read-only)" || fail "settings does not mark the provisioning read-only"

say "unattended: presence announced within 30 s of the app start (D105/D109)"
PRESENCE_AFTER_LAUNCH_MS=-1
for _ in $(seq 1 60); do
  if timeout 20 $ADB logcat -d -s LdahP2p:I 2>/dev/null | grep -q "LDAH_PRESENCE_SENT state=idle"; then
    PRESENCE_AFTER_LAUNCH_MS=$(( $(date +%s%3N) - T_LAUNCH ))
    break
  fi
  sleep 0.5
done
echo "presence announced after launch: ${PRESENCE_AFTER_LAUNCH_MS} ms"
if [ "$PRESENCE_AFTER_LAUNCH_MS" -lt 0 ] || [ "$PRESENCE_AFTER_LAUNCH_MS" -gt 30000 ]; then
  fail "presence was not announced within 30 s of the app start (got ${PRESENCE_AFTER_LAUNCH_MS} ms)"
fi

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

say "unattended: collect the ledger and logcat"
sleep 2
timeout 60 $ADB logcat -d -s LdahP2p:I LdahRelease:I scrcpy:I > "$LOGCAT" 2>/dev/null || true
timeout 30 $ADB shell run-as dev.ldah.harness cat files/audit/ledger.jsonl > "$LEDGER" 2>/dev/null || true
echo "ledger rows on device: $(grep -c . "$LEDGER" 2>/dev/null || echo 0)"
echo "--- harness presence/P2P logcat (selected) ---"
grep -E "LDAH_PRESENCE_|LDAH_P2P_|LDAH_SESSION_ACTIVE|LDAH_INDICATOR_" "$LOGCAT" | tail -60 || true

say "unattended: ledger verification (--expect-unattended)"
if python3 .github/scripts/verify_ledger.py "$LEDGER" --expect-unattended | tee "$LEDGER_CHECK"; then
  LEDGER_OK=1
else
  LEDGER_OK=0
  fail "verify_ledger --expect-unattended"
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
ARM_HITS=0
for f in "$LOGCAT" "$LEDGER" "$POLL" "$CONSOLE_ROSTER" "$PEER_LOG" "$SIG_LOG"; do
  [ -f "$f" ] || continue
  n="$(grep -cE "$ARM_CODE_PATTERN" "$f" 2>/dev/null || true)"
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

say "unattended: numbers"
PRESENCE_SEEN_MS=""; KNOCK_TO_BOUND_MS=""; FIRST_STATE_MS=""; IDLE_MS=""; SECOND_BOUND_MS=""
[ -f "$CONSOLE_ROSTER" ] && PRESENCE_SEEN_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_ROSTER')).get('presence_seen_ms',''))")"
[ -f "$CONSOLE_ROSTER" ] && KNOCK_TO_BOUND_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_ROSTER')).get('knock_to_bound_ms',''))")"
[ -f "$CONSOLE_ROSTER" ] && FIRST_STATE_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_ROSTER')).get('first_state_get_ms',''))")"
[ -f "$CONSOLE_ROSTER" ] && IDLE_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_ROSTER')).get('idle_after_session_end_ms',''))")"
[ -f "$CONSOLE_ROSTER" ] && SECOND_BOUND_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_ROSTER')).get('second_session_bound_ms',''))")"
APK_DELTA="$(sed -n 's/^apk_delta_bytes=//p' "$APK_SIZE" | head -1)"
echo "RESULT: UNATTENDED presence_after_launch_ms=${PRESENCE_AFTER_LAUNCH_MS} presence_seen_ms=${PRESENCE_SEEN_MS:-none} knock_to_bound_ms=${KNOCK_TO_BOUND_MS:-none} first_state_get_ms=${FIRST_STATE_MS:-none} idle_after_session_end_ms=${IDLE_MS:-none} second_session_bound_ms=${SECOND_BOUND_MS:-none} presence_restore_after_kill_ms=${PRESENCE_RESTORE_MS:-none}"
echo "RESULT: UNATTENDED ledger_rows=$(grep -c . "$LEDGER" 2>/dev/null || echo 0) ledger_chain_ok=${LEDGER_OK:-0} arm_codes=$ARM_LEAK listening_sockets=${LISTEN_BY_HARNESS:-unknown} indicator_skipped=$INDICATOR_SKIPPED"
echo "RESULT: UNATTENDED apk_attended_bytes=$(sed -n 's/^apk_attended_bytes=//p' "$APK_SIZE" | head -1) apk_unattended_bytes=$(sed -n 's/^apk_unattended_bytes=//p' "$APK_SIZE" | head -1) apk_delta_bytes=${APK_DELTA:-unknown}"
echo "RESULT: $ARM_LEAK arm codes across artifacts"

if [ "$RESULT_FAIL" = "0" ] && [ "${ROSTER_OK:-0}" = "1" ] && [ "$LEDGER_OK" = "1" ] && [ "$ARM_LEAK" = "0" ] \
  && [ "${PRESENCE_AFTER_LAUNCH_MS:--1}" != "-1" ] && [ "${PRESENCE_RESTORE_MS:--1}" != "-1" ] \
  && [ "${LISTEN_BY_HARNESS:-unknown}" = "0" ] && [ "$PRESENCE_START" = "1" ] && [ "$ESTABLISHED" -ge 2 ]; then
  echo "RESULT: UNATTENDED OK"
  exit 0
fi
echo "RESULT: UNATTENDED FAIL"
exit 1
