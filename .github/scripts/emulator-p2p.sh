#!/usr/bin/env bash
# D83-D90 (Slice 18): P2P control-plane job (p2p-control).
#
# Normal path only (D86): the debug harness is driven through its Settings screen; the
# on-device indicator is the real system overlay and the armed window runs in the real
# foreground service. No debug activity, no debug config file.
#
# Window 1 - Node peer (tools/p2p-peer, @roamhq/wrtc) as the negative-case driver:
#   unenrolled knock (refused, no offer) -> enrolled knock + wrong-key answer
#   (signature_invalid) -> replay of the same answer (replayed_nonce) -> no answer for 30 s
#   (harness rejects expired_nonce) -> 4 more unenrolled knocks: 5 failed knocks close the
#   window early (bye knock_flood, p2p_arm_closed reason knock_flood, harness leaves room).
#
# Window 2 - static console page (web/) in headless Chromium (Playwright pinned) on
#   http://127.0.0.1:8787/ served by the loopback stub with CSP default-src 'self':
#   seat key generated in the page (IndexedDB), enrolled on the harness via the paste field
#   with two distinct approver ids, arm code typed in the page, channel established,
#   state.get ok, app.uninstall denied approval_required, session end closes the window
#   (p2p_arm_closed reason session_ended); the consumed arm code is refused on a re-connect.
#
# The arm code is read from the Settings screen into a host temp file (mode 600), never
# printed, never uploaded; the redaction check scans every artifact, the ledger, logcat and
# the stub log for it. It is never in the repository or the APK.
set -uo pipefail

cd "${GITHUB_WORKSPACE:-.}"
mkdir -p artifacts
POLL=artifacts/p2p-poll.txt
: > "$POLL"
exec > >(tee -a "$POLL") 2>&1

# Slice 21 (CI cycle time): fail fast. When a phase records a failure, stop before the
# next section instead of running every later phase on a broken state. The phase outer
# timeouts (120 s / 90 s) and the 22-minute emulator step cap stay as backstops.
say() {
  if [ "${RESULT_FAIL:-0}" != "0" ]; then
    echo "RESULT: P2P FAIL (stopped after a failed phase)"
    exit 1
  fi
  echo; echo "=== $* ==="
}

APK=app/build/outputs/apk/debug/app-debug.apk
PEER_CFG=artifacts/p2p-peer-config.json
PEER_GEN=artifacts/p2p-peer-gen.txt
PEER_LOG=artifacts/p2p-peer-log.jsonl
PEER_OUT=artifacts/p2p-peer-stdout.txt
SIG_LOG=artifacts/p2p-signal-log.jsonl
SIG_OUT=artifacts/p2p-signal-stdout.txt
LEDGER=artifacts/p2p-ledger.jsonl
LEDGER_CHECK=artifacts/p2p-ledger-check.txt
LOGCAT=artifacts/p2p-logcat.txt
CONSOLE_SEAT=artifacts/p2p-console-seat.json
CONSOLE_SEAT_OUT=artifacts/p2p-console-seat-stdout.txt
CONSOLE_CONNECT=artifacts/p2p-console-connect.json
CONSOLE_CONNECT_OUT=artifacts/p2p-console-connect-stdout.txt
CONSOLE_RECONNECT=artifacts/p2p-console-reconnect.json
CONSOLE_RECONNECT_OUT=artifacts/p2p-console-reconnect-stdout.txt
CONSOLE_EXPIRY=artifacts/p2p-console-expiry.json
CONSOLE_EXPIRY_OUT=artifacts/p2p-console-expiry-stdout.txt
VIDEO_SUMMARY=artifacts/p2p-video.txt
CONSOLE_HEADERS=artifacts/p2p-console-headers.txt
CONSOLE_TRANSFER=artifacts/p2p-console-transfer.txt
PORT=8787
SIGNAL_URL="ws://127.0.0.1:$PORT/signal"
PAGE_URL="http://127.0.0.1:$PORT/"
PROFILE=/tmp/ldah-console-profile
ARM_CODE_FILE=/tmp/ldah-arm-code
ARM_CODES_FILE=/tmp/ldah-arm-codes
STUB_PID=""
RESULT_FAIL=0
UI="timeout 200 python3 .github/scripts/p2p_ui.py"

cleanup() {
  if [ -n "$STUB_PID" ] && kill -0 "$STUB_PID" 2>/dev/null; then
    kill -TERM "$STUB_PID" 2>/dev/null || true
  fi
  rm -f "$ARM_CODE_FILE" "$ARM_CODES_FILE"
}
trap cleanup EXIT

fail() { echo "RESULT: FAIL $*"; RESULT_FAIL=1; }
ui() { $UI "$@" || { fail "ui $*"; return 1; }; }

if [ ! -f "$APK" ]; then
  echo "RESULT: FAIL no APK at $APK"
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

say "p2p: per-run identities (peer seat + rogue key), no key or URL from the repo or APK"
: > "$ARM_CODES_FILE"
chmod 600 "$ARM_CODES_FILE" 2>/dev/null || true
if ! timeout 60 node tools/p2p-peer/gen-config.mjs "$PEER_CFG" "$SIGNAL_URL" > "$PEER_GEN"; then
  echo "RESULT: FAIL gen-config failed"
  exit 1
fi
PEER_SEAT_DISPLAY="$(grep '^PEER_SEAT_DISPLAY=' "$PEER_GEN" | cut -d= -f2-)"
PEER_SEAT_ID="$(grep '^PEER_SEAT_ID=' "$PEER_GEN" | cut -d= -f2-)"
if [ -z "$PEER_SEAT_DISPLAY" ] || [ -z "$PEER_SEAT_ID" ]; then
  echo "RESULT: FAIL gen-config did not print the peer seat identity"
  exit 1
fi
echo "peer seat id: $PEER_SEAT_ID"

say "p2p: start the loopback signalling stub + static console server (CSP default-src 'self')"
: > "$SIG_LOG"
node tools/signal-stub/server.mjs --port "$PORT" --log "$SIG_LOG" --static web > "$SIG_OUT" 2>&1 &
STUB_PID=$!
sleep 1
timeout 10 curl -sSI "$PAGE_URL" -o "$CONSOLE_HEADERS" || true
grep -i '^content-security-policy' "$CONSOLE_HEADERS" || fail "no CSP header on the static page"
grep -qi "^content-security-policy: default-src 'self'" "$CONSOLE_HEADERS" || fail "CSP header is not default-src 'self'"

say "p2p: browser seat key page (headless Chromium, Playwright pinned): generate key in IndexedDB, CSP, export once"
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

say "p2p: install the debug APK, grant overlay + notifications, seed enrollment record, reverse loopback port"
# Every device call is bounded: a wedged emulator must fail the phase, not hang the job.
timeout 180 $ADB install -r "$APK" || fail "adb install"
sleep 2
timeout 30 $ADB shell am force-stop dev.ldah.harness
timeout 30 $ADB shell appops set dev.ldah.harness SYSTEM_ALERT_WINDOW allow
timeout 30 $ADB shell pm grant dev.ldah.harness android.permission.POST_NOTIFICATIONS || true
timeout 30 $ADB reverse "tcp:$PORT" "tcp:$PORT" || fail "adb reverse $PORT"
RECORD='{"enrollment_id":"11111111-1111-4111-8111-111111111111","device_id":"emulator-5554","asset_tag":"LAB-01","device_class":"TEST_TARGET","campaign_id":"campaign-ci","lab_networks":[{"ssid":"LabNet"}],"enrolled_at":"2026-01-01T00:00:00Z"}'
printf '%s' "$RECORD" | timeout 30 $ADB shell "run-as dev.ldah.harness sh -c 'mkdir -p files/enrollment; cat > files/enrollment/record.json'"
timeout 30 $ADB logcat -c

say "p2p: open the harness Settings screen (normal path, P2P section)"
timeout 30 $ADB shell am start -n dev.ldah.harness/.settings.LauncherAlias --es section p2p
sleep 2
# A slow CI emulator can put a "Pixel Launcher isn't responding" dialog over the app.
$UI dismiss || true
# The P2P section scrolls to the seat section at the bottom; the release section stays at the top.
ui wait seat_result "RESULT=idle" 30 || fail "Settings screen did not open"

say "p2p: save the operator-editable signalling URL (validated ws://127.0.0.1 only)"
# The CI emulator can show system ANR dialogs right after boot that steal focus from the
# field; retry the whole set+save sequence instead of failing on the first try.
URL_SAVED=0
for _attempt in 1 2 3 4 5 6; do
  $UI dismiss || true
  if $UI set p2p_signalling_url_input "$SIGNAL_URL"; then
    $UI tap p2p_signalling_url_save || true
    if $UI wait p2p_signalling_url_result "RESULT=saved" 10; then URL_SAVED=1; break; fi
  fi
done
[ "$URL_SAVED" = "1" ] || fail "signalling URL was not saved"

say "p2p: enroll the peer seat and the browser seat (paste public key, two distinct approvers each)"
ui set seat_key_input "$PEER_SEAT_DISPLAY"
ui tap seat_add_request
ui wait seat_result "RESULT=approval_requested"
ui get seat_result | grep -q ' fp=[0-9a-f]\{8\}' || fail "peer seat request has no key fingerprint (D97)"
ui set approver_id_input "approver-a"
ui tap seat_approve_button
ui wait seat_result "RESULT=approved_1_of_2"
ui set approver_id_input "approver-b"
ui tap seat_approve_button
ui wait seat_result "RESULT=seat_enrolled"

if [ -n "$CONSOLE_SEAT_DISPLAY" ]; then
  ui set seat_key_input "$CONSOLE_SEAT_DISPLAY"
  ui tap seat_add_request
  ui wait seat_result "RESULT=approval_requested"
  # D97: the harness and the page show the same short fingerprint; the operator confirms they match.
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
fi
ui get seat_list

say "p2p: window 1 - arm for the peer seat (150 s), read the per-arm code into a host temp file (not printed)"
ui set p2p_arm_seconds_input "150"
ui set p2p_arm_seat_input "$PEER_SEAT_ID"
ui tap p2p_arm_button
ui wait p2p_arm_result "RESULT=armed"
ui armcode "$ARM_CODE_FILE" "$ARM_CODES_FILE"
if [ ! -s "$ARM_CODE_FILE" ]; then
  fail "no arm code captured for window 1"
fi

say "p2p: run the negative-case peer (unknown knocker, wrong key, replay, expired nonce, knock flood)"
timeout 120 node tools/p2p-peer/peer.mjs --config "$PEER_CFG" --log "$PEER_LOG" --arm-code-file "$ARM_CODE_FILE" > "$PEER_OUT" 2>&1
PEER_RC=$?
cat "$PEER_OUT"
echo "peer exit: $PEER_RC"
if [ "$PEER_RC" != "0" ]; then fail "peer exited $PEER_RC"; fi
rm -f "$ARM_CODE_FILE"
ui wait p2p_arm_result "RESULT=window closed" 25 || fail "window 1 did not close after the knock flood"

say "p2p: window 2 - arm for the browser seat, then drive the console page in headless Chromium"
WINDOW_CLOSE_MS=-1
if [ -z "$CONSOLE_SEAT_ID" ]; then
  fail "no browser seat: console seat phase did not run"
else
ui set p2p_arm_seconds_input "150"
ui set p2p_arm_seat_input "$CONSOLE_SEAT_ID"
ui tap p2p_arm_button
ui wait p2p_arm_result "RESULT=armed"
ui armcode "$ARM_CODE_FILE" "$ARM_CODES_FILE"
if [ ! -s "$ARM_CODE_FILE" ]; then
  fail "no arm code captured for window 2"
else
  T_END_BEFORE="$(date +%s%3N)"
  timeout 120 node tools/p2p-console/console-run.mjs --phase connect --url "$PAGE_URL" --signal "$SIGNAL_URL" \
    --profile "$PROFILE" --arm-code-file "$ARM_CODE_FILE" --out "$CONSOLE_CONNECT" > "$CONSOLE_CONNECT_OUT" 2>&1
  CONNECT_RC=$?
  cat "$CONSOLE_CONNECT_OUT"
  T_END_AFTER="$(date +%s%3N)"
  echo "console connect exit: $CONNECT_RC"
  if [ "$CONNECT_RC" != "0" ]; then fail "console connect phase exited $CONNECT_RC"; fi

  if ui wait p2p_arm_result "RESULT=window closed" 25; then
    T_CLOSE="$(date +%s%3N)"
    WINDOW_CLOSE_MS=$((T_CLOSE - T_END_AFTER))
  else
    WINDOW_CLOSE_MS=-1
    fail "window 2 did not close after session end"
  fi

  say "p2p: consumed arm code refused on re-connect (no offer from the closed window)"
  timeout 90 node tools/p2p-console/console-run.mjs --phase reconnect --url "$PAGE_URL" --signal "$SIGNAL_URL" \
    --profile "$PROFILE" --arm-code-file "$ARM_CODE_FILE" --out "$CONSOLE_RECONNECT" > "$CONSOLE_RECONNECT_OUT" 2>&1
  RECONNECT_RC=$?
  cat "$CONSOLE_RECONNECT_OUT"
  echo "console reconnect exit: $RECONNECT_RC"
  if [ "$RECONNECT_RC" != "0" ]; then fail "console reconnect phase exited $RECONNECT_RC"; fi
  rm -f "$ARM_CODE_FILE"

  say "p2p: window 3 - short arm window (25 s): expiry mid-stream, window.closing push (D93/D97)"
  ui set p2p_arm_seconds_input "25"
  ui set p2p_arm_seat_input "$CONSOLE_SEAT_ID"
  ui tap p2p_arm_button
  ui wait p2p_arm_result "RESULT=armed"
  ui armcode "$ARM_CODE_FILE" "$ARM_CODES_FILE"
  if [ ! -s "$ARM_CODE_FILE" ]; then
    fail "no arm code captured for window 3"
  else
    timeout 120 node tools/p2p-console/console-run.mjs --phase expiry --url "$PAGE_URL" --signal "$SIGNAL_URL" \
      --profile "$PROFILE" --arm-code-file "$ARM_CODE_FILE" --out "$CONSOLE_EXPIRY" > "$CONSOLE_EXPIRY_OUT" 2>&1
    EXPIRY_RC=$?
    cat "$CONSOLE_EXPIRY_OUT"
    echo "console expiry exit: $EXPIRY_RC"
    if [ "$EXPIRY_RC" != "0" ]; then fail "console expiry phase exited $EXPIRY_RC"; fi
    rm -f "$ARM_CODE_FILE"
  fi
fi
fi

say "p2p: collect the ledger and logcat"
sleep 2
timeout 60 $ADB logcat -d -s LdahP2p:I LdahRelease:I scrcpy:I > "$LOGCAT" 2>/dev/null || true
# D92/D96: no scrcpy app_process may be left running after the windows closed.
LEFTOVER_APP_PROCESS="$(timeout 30 $ADB shell 'P=com.genymobile.scrcpy; ps -A -o PID,ARGS 2>/dev/null | grep "$P.Server" | grep -v grep' 2>/dev/null | grep -c . || true)"
LEFTOVER_APP_PROCESS="${LEFTOVER_APP_PROCESS:-0}"
echo "leftover scrcpy app_process: $LEFTOVER_APP_PROCESS"
timeout 30 $ADB shell run-as dev.ldah.harness cat files/audit/ledger.jsonl > "$LEDGER" 2>/dev/null || true
echo "ledger rows on device: $(grep -c . "$LEDGER" 2>/dev/null || echo 0)"
echo "--- harness P2P logcat (selected) ---"
grep -E "LDAH_P2P_" "$LOGCAT" | tail -40 || true

say "p2p: ledger verification (--expect-p2p)"
if python3 .github/scripts/verify_ledger.py "$LEDGER" --expect-p2p | tee "$LEDGER_CHECK"; then
  LEDGER_OK=1
else
  LEDGER_OK=0
  fail "verify_ledger --expect-p2p"
fi

# D83 latency from the harness logcat: session end -> armed window closed (same process, ms).
CLOSE_LAT_MS="$(python3 - "$LOGCAT" <<'PY'
import re, sys

def ts_ms(line):
    m = re.match(r"\d\d-\d\d (\d\d):(\d\d):(\d\d\.\d+)", line)
    if not m:
        return None
    h, mi, s = int(m.group(1)), int(m.group(2)), float(m.group(3))
    return ((h * 60 + mi) * 60 + s) * 1000.0

ended = None
closed = None
for line in open(sys.argv[1], errors="replace"):
    if "LDAH_P2P_SESSION_ENDED reason=controller_closed" in line and "LdahP2p" in line:
        ended = ts_ms(line)
    if "LDAH_P2P_ARM_CLOSED reason=session_ended" in line and ended is not None:
        closed = ts_ms(line)
if ended is not None and closed is not None and closed >= ended:
    print(int(round(closed - ended)))
PY
)"
UI_CLOSE_MS="${WINDOW_CLOSE_MS:-}"
if [ -n "$CLOSE_LAT_MS" ]; then WINDOW_CLOSE_MS="$CLOSE_LAT_MS"; fi
echo "session end -> window closed (logcat): ${CLOSE_LAT_MS:-none} ms; UI observed: ${UI_CLOSE_MS:-none} ms"

say "p2p: evidence checks (logcat)"
ARM_OPENED=0; ARM_OFF_SESSION=0; ARM_OFF_FLOOD=0; ESTABLISHED=0; KNOCK_FLOOD=0; SESSION_ENDED=0; PAIR_LINE=""
grep -q "LDAH_P2P_RUNTIME state=ARMED" "$LOGCAT" && ARM_OPENED=$(grep -c "LDAH_P2P_RUNTIME state=ARMED" "$LOGCAT")
[ "$ARM_OPENED" -ge 2 ] && ARM_OPENED=1 || ARM_OPENED=0
grep -q "LDAH_P2P_RUNTIME state=OFF reason=session_ended" "$LOGCAT" && ARM_OFF_SESSION=1
grep -q "LDAH_P2P_RUNTIME state=OFF reason=knock_flood" "$LOGCAT" && ARM_OFF_FLOOD=1
grep -q "LDAH_P2P_SESSION_ESTABLISHED candidate_pair=" "$LOGCAT" && ESTABLISHED=1
grep -q "LDAH_P2P_KNOCK_FLOOD" "$LOGCAT" && KNOCK_FLOOD=1
grep -q "LDAH_P2P_SESSION_ENDED reason=controller_closed" "$LOGCAT" && SESSION_ENDED=1
PAIR_LINE="$(grep "LDAH_P2P_CANDIDATE_PAIR" "$LOGCAT" | tail -1 || true)"
echo "arm_opened_2x=$ARM_OPENED arm_off_session=$ARM_OFF_SESSION arm_off_flood=$ARM_OFF_FLOOD established=$ESTABLISHED knock_flood=$KNOCK_FLOOD session_ended=$SESSION_ENDED"
echo "candidate pair line: ${PAIR_LINE:-none}"
[ "$ARM_OPENED" = "1" ] || fail "two armed windows not observed"
[ "$ARM_OFF_SESSION" = "1" ] || fail "window close reason session_ended not observed"
[ "$ARM_OFF_FLOOD" = "1" ] || fail "window close reason knock_flood not observed"
[ "$ESTABLISHED" = "1" ] || fail "P2P session not established"
[ "$KNOCK_FLOOD" = "1" ] || fail "knock flood not observed"
[ "$SESSION_ENDED" = "1" ] || fail "session end not observed"

say "p2p: video evidence (D91-D96: canvas pixels, 10 s sample, input round trip, window.closing push)"
python3 - "$CONSOLE_CONNECT" "$CONSOLE_EXPIRY" "$LOGCAT" "$LEDGER" "$LEFTOVER_APP_PROCESS" > "$VIDEO_SUMMARY" <<'PY'
import datetime, json, re, sys

connect_path, expiry_path, logcat, ledger, leftover = sys.argv[1:6]


def load(path):
    try:
        return json.load(open(path))
    except Exception:
        return {}


c = load(connect_path)
e = load(expiry_path)
leftover = int(leftover or 0)

# Window.closing push latency: harness log line (device clock, UTC on the CI emulator) vs the
# page's receipt epoch time (host clock). Try whole-hour offsets and take the smallest gap.
push_ms = -1
try:
    page_epoch = int(e.get("window_closing_at_epoch_ms"))
    sent = None
    for line in open(logcat, errors="replace"):
        if "LDAH_P2P_WINDOW_CLOSING_SENT reason=window_expired" in line:
            m = re.match(r"(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d\.\d+)", line)
            if m:
                mo, da, hh, mi, ss = int(m.group(1)), int(m.group(2)), int(m.group(3)), int(m.group(4)), float(m.group(5))
                year = datetime.datetime.now(datetime.timezone.utc).year
                sec = int(ss)
                usec = int(round((ss - sec) * 1e6))
                sent = datetime.datetime(year, mo, da, hh, mi, sec, usec, tzinfo=datetime.timezone.utc)
    if sent is not None:
        base = int(sent.timestamp() * 1000)
        best = None
        for off_h in range(-12, 13):
            d = page_epoch - (base + off_h * 3600 * 1000)
            if best is None or abs(d) < abs(best):
                best = d
        push_ms = best
except Exception:
    push_ms = -1

avg = int(c.get("avg_bitrate_bps", 0) or 0)
mb_per_hour = round(avg * 3600 / 8 / 1e6, 1) if avg > 0 else 0
hours_20gb = round(20000 / mb_per_hour, 1) if mb_per_hour > 0 else 0

started = stopped = 0
stop_reasons = []
max_frames = 0
campaign_rows = 0
try:
    for line in open(ledger, errors="replace"):
        line = line.strip()
        if not line:
            continue
        r = json.loads(line)
        et = r.get("event_type")
        a = r.get("after_state") or {}
        if et == "video_stream_started":
            started += 1
        elif et == "video_stream_stopped":
            stopped += 1
            stop_reasons.append(str(a.get("stop_reason")))
            max_frames = max(max_frames, int(a.get("frames_sent") or 0))
        elif et in ("hold_campaign", "resume_campaign") and r.get("transport") == "p2p":
            campaign_rows += 1
except Exception:
    pass

bind_first = int(c.get("bind_to_first_frame_ms", -1))
frames_10s = int(c.get("frames_10s", -1))
dropped_10s = int(c.get("dropped_10s", -1))
non_uniform = 1 if c.get("canvas_non_uniform") else 0
device_changed = 1 if c.get("device_state_changed") else 0
frames_after_end = int(c.get("frames_after_end", -1))
exp_reason = str(e.get("window_closing_reason") or "none")
exp_page = str(e.get("page_state") or "none")
exp_after_close = int(e.get("frames_after_close", -1))
exp_after_decode = int(e.get("frames_decoded_after_close", -1))
exp_notice = str(e.get("notice") or "")

# D99: connection diagnostics panel on the page.
diag_pair = str(c.get("diagnostics_pair_type") or "none")
diag_path = str(c.get("diagnostics_path") or "none")
diag_conn = str(c.get("diagnostics_conn_state") or "")
diag_dom_path = str(c.get("diagnostics_dom_path") or "")
diag_bytes_tx = int(c.get("diagnostics_bytes_sent") or 0)
diag_bytes_rx = int(c.get("diagnostics_bytes_received") or 0)
try:
    diag_rtt = int(c.get("diagnostics_rtt_ms"))
except Exception:
    diag_rtt = -1
try:
    diag_arm_left = int(c.get("diagnostics_arm_seconds_left"))
except Exception:
    diag_arm_left = 0
try:
    tap_rtt = int(c.get("tap_round_trip_ms"))
except Exception:
    tap_rtt = -1
try:
    exp_arm_left = int(e.get("diagnostics_arm_seconds_left"))
except Exception:
    exp_arm_left = -1

video_ok = (
    bind_first >= 0
    and frames_10s >= 3
    and non_uniform == 1
    and device_changed == 1
    and frames_after_end == 0
    and exp_reason == "window_expired"
    and exp_page == "window_expired"
    and exp_after_close == 0
    and exp_after_decode == 0
    and "expired" in exp_notice.lower()
    and "re-arm" in exp_notice.lower()
    # Small negative values are clock skew between the browser Date.now epoch and the device
    # logcat clock (the page can see the closing frame a few ms before the device timestamp).
    and -500 <= push_ms <= 2000
    and leftover == 0
    and started >= 2
    and stopped >= 2
    and "session_ended" in stop_reasons
    and "window_expired" in stop_reasons
    and campaign_rows >= 2
    and max_frames >= 3
    and diag_pair in ("host", "srflx", "prflx", "relay")
    and diag_path in ("DIRECT", "RELAYED")
    and diag_path == ("RELAYED" if diag_pair == "relay" else "DIRECT")
    and diag_conn == "bound"
    and diag_dom_path == diag_path
    and diag_bytes_rx > 0
    and diag_rtt >= 0
    and diag_arm_left > 0
    and tap_rtt >= 0
    and exp_arm_left == 0
)

print(f"CAPTURE_SOURCE={c.get('capture_source', 'none')}")
print(f"OS_INDICATOR={1 if c.get('overlay_os_indicator') else 0}")
print(f"VIDEO_WIDTH={c.get('video_width', 0)}")
print(f"VIDEO_HEIGHT={c.get('video_height', 0)}")
print(f"CODEC_STRING={c.get('codec_string', 'none')}")
print(f"BIND_TO_FIRST_FRAME_MS={bind_first}")
print(f"FRAMES_10S={frames_10s}")
print(f"FPS_10S={c.get('fps_10s', 'none')}")
print(f"AVG_BITRATE_BPS={avg}")
print(f"DROPPED_10S={dropped_10s}")
print(f"DECODER_QUEUE_DEPTH={c.get('decoder_queue_depth', 'none')}")
print(f"CANVAS_NON_UNIFORM={non_uniform}")
print(f"CANVAS_RANGE={c.get('canvas_range', 0)}")
print(f"CANVAS_VARIANCE={c.get('canvas_variance', 0)}")
print(f"DEVICE_STATE_CHANGED={device_changed}")
print(f"DEVICE_STATE_BEFORE={c.get('device_state_before', '')}")
print(f"DEVICE_STATE_AFTER={c.get('device_state_after', '')}")
print(f"FRAMES_AFTER_END={frames_after_end}")
print(f"WINDOW_CLOSING_REASON={exp_reason}")
print(f"WINDOW_CLOSING_PUSH_MS={push_ms}")
print(f"EXPIRY_FRAMES_AT_CLOSE={e.get('frames_decoded_at_close', -1)}")
print(f"EXPIRY_FRAMES_AFTER_CLOSE={exp_after_close}")
print(f"EXPIRY_PAGE_STATE={exp_page}")
print(f"LEFTOVER_APP_PROCESS={leftover}")
print(f"VIDEO_STARTED_ROWS={started}")
print(f"VIDEO_STOPPED_ROWS={stopped}")
print(f"VIDEO_STOP_REASONS={','.join(stop_reasons)}")
print(f"VIDEO_MAX_FRAMES_SENT={max_frames}")
print(f"CAMPAIGN_ROWS={campaign_rows}")
print(f"MB_PER_HOUR={mb_per_hour}")
print(f"HOURS_IN_20GB={hours_20gb}")
print(f"DIAG_CONN_STATE={diag_conn}")
print(f"DIAG_PAIR_TYPE={diag_pair}")
print(f"DIAG_PATH={diag_path}")
print(f"DIAG_DOM_PATH={diag_dom_path}")
print(f"DIAG_BYTES_SENT={diag_bytes_tx}")
print(f"DIAG_BYTES_RECEIVED={diag_bytes_rx}")
print(f"DIAG_RTT_MS={diag_rtt}")
print(f"DIAG_ARM_SECONDS_LEFT={diag_arm_left}")
print(f"TAP_ROUND_TRIP_MS={tap_rtt}")
print(f"EXPIRY_ARM_SECONDS_LEFT={exp_arm_left}")
print(f"VIDEO_OK={1 if video_ok else 0}")
PY
cat "$VIDEO_SUMMARY"
vget() { sed -n "s/^$1=//p" "$VIDEO_SUMMARY" | head -1; }
V_BIND="$(vget BIND_TO_FIRST_FRAME_MS)"
V_FRAMES_10S="$(vget FRAMES_10S)"
V_AVG_BPS="$(vget AVG_BITRATE_BPS)"
V_DROPPED="$(vget DROPPED_10S)"
V_NON_UNIFORM="$(vget CANVAS_NON_UNIFORM)"
V_DEVICE_CHANGED="$(vget DEVICE_STATE_CHANGED)"
V_FRAMES_AFTER_END="$(vget FRAMES_AFTER_END)"
V_PUSH_MS="$(vget WINDOW_CLOSING_PUSH_MS)"
V_EXP_AFTER="$(vget EXPIRY_FRAMES_AFTER_CLOSE)"
V_EXP_STATE="$(vget EXPIRY_PAGE_STATE)"
V_STOP_REASONS="$(vget VIDEO_STOP_REASONS)"
V_MAX_FRAMES="$(vget VIDEO_MAX_FRAMES_SENT)"
V_CAMPAIGN_ROWS="$(vget CAMPAIGN_ROWS)"
V_MB_HOUR="$(vget MB_PER_HOUR)"
V_HOURS_20GB="$(vget HOURS_IN_20GB)"
V_DIAG_PATH="$(vget DIAG_PATH)"
V_DIAG_PAIR="$(vget DIAG_PAIR_TYPE)"
V_DIAG_RTT="$(vget DIAG_RTT_MS)"
V_DIAG_ARM="$(vget DIAG_ARM_SECONDS_LEFT)"
V_TAP_RTT="$(vget TAP_ROUND_TRIP_MS)"
V_OK="$(vget VIDEO_OK)"
echo "video evidence: bind_to_first_frame_ms=$V_BIND frames_10s=$V_FRAMES_10S avg_bitrate_bps=$V_AVG_BPS dropped=$V_DROPPED canvas_non_uniform=$V_NON_UNIFORM device_changed=$V_DEVICE_CHANGED frames_after_end=$V_FRAMES_AFTER_END window_closing_push_ms=$V_PUSH_MS expiry_frames_after_close=$V_EXP_AFTER expiry_page_state=$V_EXP_STATE leftover_app_process=$LEFTOVER_APP_PROCESS"
echo "diagnostics evidence: path=$V_DIAG_PATH pair_type=$V_DIAG_PAIR rtt_ms=$V_DIAG_RTT arm_seconds_left=$V_DIAG_ARM tap_round_trip_ms=$V_TAP_RTT"
[ "$V_OK" = "1" ] || fail "video evidence (D91-D97): see p2p-video.txt"
[ "$LEFTOVER_APP_PROCESS" = "0" ] || fail "scrcpy app_process left running"
[ "$V_NON_UNIFORM" = "1" ] || fail "canvas pixels uniform (no picture)"
[ "$V_DEVICE_CHANGED" = "1" ] || fail "device state did not change after the canvas tap"
[ "$V_FRAMES_AFTER_END" = "0" ] || fail "frames decoded after session end"
[ "$V_EXP_AFTER" = "0" ] || fail "frames after window close"

say "p2p: signalling stub checks (message kinds only, both peers, harness left room twice)"
SIGNAL_OPEN_B=0; SIGNAL_CLOSED_A=0; STATIC_HITS=0; SIGNAL_LEAK=0
[ "$(grep -c '"event":"ws_open","conn":"a"' "$SIG_LOG" || true)" -ge 2 ] || fail "stub did not see two harness connections"
grep -q '"event":"ws_open","conn":"b"' "$SIG_LOG" && SIGNAL_OPEN_B=1
SIGNAL_CLOSED_A="$(grep -c '"event":"ws_closed","conn":"a"' "$SIG_LOG" || true)"
STATIC_HITS="$(grep -c '"event":"static"' "$SIG_LOG" || true)"
if grep -qiE "sdp|signature|envelope|v=0|arm_code" "$SIG_LOG"; then SIGNAL_LEAK=1; fi
echo "signal_peer_b=$SIGNAL_OPEN_B harness_socket_closed=$SIGNAL_CLOSED_A static_hits=$STATIC_HITS signal_leak=$SIGNAL_LEAK"
[ "$SIGNAL_OPEN_B" = "1" ] || fail "stub did not see the peer/browser connection"
[ "$SIGNAL_CLOSED_A" -ge 2 ] || fail "harness socket was not closed on both windows"
[ "$SIGNAL_LEAK" = "0" ] || fail "signalling log leaked content (D79)"

say "p2p: numbers (arm code entry -> channel, first state.get, session end -> window close, page transfer)"
PEER_SUMMARY="${PEER_LOG%.jsonl}-summary.json"
ARM_ENTRY_TO_CHANNEL_MS=""
ARM_ENTRY_TO_FIRST_STATE_MS=""
FIRST_STATE_MS=""
SESSION_END_MS=""
PAIR_TYPE=""
[ -f "$CONSOLE_CONNECT" ] && ARM_ENTRY_TO_CHANNEL_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_CONNECT')).get('arm_code_entry_to_channel_ms',''))")"
[ -f "$CONSOLE_CONNECT" ] && ARM_ENTRY_TO_FIRST_STATE_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_CONNECT')).get('arm_code_entry_to_first_state_get_ms',''))")"
[ -f "$CONSOLE_CONNECT" ] && FIRST_STATE_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_CONNECT')).get('first_state_get_ms',''))")"
[ -f "$CONSOLE_CONNECT" ] && SESSION_END_MS="$(python3 -c "import json;print(json.load(open('$CONSOLE_CONNECT')).get('session_end_wall_ms',''))")"
PAIR_TYPE="$(grep -o '"candidate_pair_type":"[a-z]*"' "$LEDGER" | head -1 | cut -d'"' -f4)"
CHROMIUM_VERSION="$(python3 -c "import json;print(json.load(open('$CONSOLE_SEAT')).get('chromium_version',''))" 2>/dev/null || echo unknown)"
CSP_HEADER="$(grep -i '^content-security-policy' "$CONSOLE_HEADERS" | tr -d '\r' | head -1)"
PAGE_TRANSFER_BYTES="$(python3 - "$SIG_LOG" <<'PY'
import json, sys
total = 0; seen = set()
for line in open(sys.argv[1]):
    try:
        e = json.loads(line)
    except Exception:
        continue
    if e.get("event") == "static":
        path = e.get("path", "?")
        # One page load = the first request for each file (the console page loads once per phase).
        if path not in seen:
            seen.add(path)
            total += int(e.get("bytes", 0))
print(total)
PY
)"
{
  echo "chromium_version=$CHROMIUM_VERSION"
  echo "page_url=$PAGE_URL"
  echo "csp_header=$CSP_HEADER"
  echo "csp_meta=default-src 'self'"
  echo "page_total_transfer_bytes=$PAGE_TRANSFER_BYTES"
  echo "page_files=$(python3 - "$SIG_LOG" <<'PY'
import json, sys
files = {}
for line in open(sys.argv[1]):
    try:
        e = json.loads(line)
    except Exception:
        continue
    if e.get("event") == "static":
        path = e.get("path", "?")
        if path not in files:
            files[path] = int(e.get("bytes", 0))
print(",".join(f"{k}:{v}" for k, v in sorted(files.items())))
PY
)"
} > "$CONSOLE_TRANSFER"
cat "$CONSOLE_TRANSFER"

PEER_OK=0
[ "$PEER_RC" = "0" ] && grep -q '"event":"summary"' "$PEER_LOG" && PEER_OK=1
echo "peer_ok=$PEER_OK"
[ "$PEER_OK" = "1" ] || fail "peer negative summary missing"

# Slice 25 (D127): one public STUN entry is the default ICE configuration. No TURN URL is
# hard-coded anywhere; the only STUN URL allowed in sources or the APK is the default.
ALLOWED_ICE="stun:stun.cloudflare.com:3478"
say "p2p: D127 ICE config policy (default public STUN only; no TURN URL; no other STUN host in sources or APK)"
BAD_ICE_URLS="$(grep -rhoE --exclude-dir=node_modules --exclude=package-lock.json "(stuns?|turns?):[a-zA-Z0-9.-]+(:[0-9]+)?([?#][^\"'[:space:]]*)?" app/src/main relay/src tools/p2p-peer tools/signal-stub web tools/live-check 2>/dev/null | sort -u | grep -vE "^${ALLOWED_ICE}([?#].*)?$" || true)"
PROVIDER_IN_REPO=0
[ -z "$BAD_ICE_URLS" ] || PROVIDER_IN_REPO=1
ICE_IN_APK=0
BAD_ICE_APK="$(unzip -p "$APK" 2>/dev/null | strings | grep -oE "(stuns?|turns?):[a-z0-9.-]+(:[0-9]+)?([?#][a-z0-9=&._-]*)?" | sort -u | grep -vE "^${ALLOWED_ICE}([?#].*)?$" || true)"
[ -z "$BAD_ICE_APK" ] || ICE_IN_APK=1
DEFAULT_STUN_IN_APK=0
# D127: grep -c (not grep -q): under pipefail an early grep exit sends SIGPIPE to unzip/strings.
STUN_HITS="$(unzip -p "$APK" 2>/dev/null | strings | grep -c "${ALLOWED_ICE}" || true)"
if [ "${STUN_HITS:-0}" -ge 1 ]; then DEFAULT_STUN_IN_APK=1; fi
APK_BYTES="$(stat -c %s "$APK" 2>/dev/null || echo 0)"
echo "provider_in_repo=$PROVIDER_IN_REPO ice_url_in_apk=$ICE_IN_APK default_stun_in_apk=$DEFAULT_STUN_IN_APK bad_ice_urls=$(echo "$BAD_ICE_URLS" | tr '\n' ',' | sed 's/,$//') apk_bytes=$APK_BYTES"
[ "$PROVIDER_IN_REPO" = "0" ] || fail "ICE URL in repo sources other than the default public STUN: $(echo "$BAD_ICE_URLS" | tr '\n' ' ')"
[ "$ICE_IN_APK" = "0" ] || fail "ICE URL in the APK other than the default public STUN: $(echo "$BAD_ICE_APK" | tr '\n' ' ')"
[ "$DEFAULT_STUN_IN_APK" = "1" ] || fail "default public STUN URL not found in the APK"

say "p2p: arm code redaction check (arm codes never in artifacts, ledger, logcat, signal log, repo or APK)"
ARM_LEAK="$(python3 - "$ARM_CODES_FILE" "$LEDGER" "$LOGCAT" "$SIG_LOG" artifacts <<'PY'
import os, sys
codes_file, ledger, logcat, siglog, adir = sys.argv[1:6]
codes = []
if os.path.isfile(codes_file):
    for line in open(codes_file):
        c = line.strip()
        if c:
            codes.append(c)
if not codes:
    print("no-codes-captured")
    sys.exit(0)
needles = []
for c in codes:
    plain = c.replace("-", "").lower()
    needles += [c.lower(), plain]
hits = []
def scan(name, text):
    low = text.lower()
    for n in needles:
        if n in low:
            hits.append(name)
            return
for path in (ledger, logcat, siglog):
    if os.path.isfile(path):
        scan(path, open(path, errors="replace").read())
if os.path.isdir(adir):
    for name in sorted(os.listdir(adir)):
        full = os.path.join(adir, name)
        if os.path.isfile(full) and full != ledger:
            scan(full, open(full, errors="replace").read())
print(len(hits))
PY
)"
echo "arm_codes_captured=$(grep -c . "$ARM_CODES_FILE" 2>/dev/null || echo 0) arm_code_leaks=$ARM_LEAK"
[ "$ARM_LEAK" = "0" ] || fail "arm code leaked into artifacts/logs ($ARM_LEAK files)"
if [ -f "$LEDGER" ]; then
  ARM_SUBSTR_IN_REPO=0
  for c in $(cat "$ARM_CODES_FILE" 2>/dev/null); do
    if grep -rIl -e "$c" -e "$(echo "$c" | tr -d '-' | tr 'A-Z' 'a-z')" app relay web tools/p2p-peer tools/signal-stub .github 2>/dev/null | grep -v node_modules | grep -q .; then
      ARM_SUBSTR_IN_REPO=1
    fi
  done
  echo "arm_code_in_repo_or_apk=$ARM_SUBSTR_IN_REPO"
  [ "$ARM_SUBSTR_IN_REPO" = "0" ] || fail "arm code value found in repository sources"
fi

say "RESULT summary"
echo "RESULT: P2P peer_ok=$PEER_OK ledger_ok=${LEDGER_OK:-0} negatives=unknown_knocker,wrong_key,replay,expired_nonce,knock_flood"
echo "RESULT: P2P arm_code_entry_to_channel_ms=${ARM_ENTRY_TO_CHANNEL_MS:-none} arm_code_entry_to_first_state_get_ms=${ARM_ENTRY_TO_FIRST_STATE_MS:-none} first_state_get_ms=${FIRST_STATE_MS:-none} session_end_to_window_closed_ms=${WINDOW_CLOSE_MS:-none}"
echo "RESULT: P2P candidate_pair_type=${PAIR_TYPE:-none} candidate_pair_line=${PAIR_LINE:-none}"
echo "RESULT: P2P chromium_version=${CHROMIUM_VERSION:-none} csp_header=${CSP_HEADER:-none} page_transfer_bytes=${PAGE_TRANSFER_BYTES:-0}"
echo "RESULT: P2P ledger_rows=$(grep -c . "$LEDGER" 2>/dev/null || echo 0) ledger_chain_ok=${LEDGER_OK:-0} apk_bytes=$APK_BYTES provider_in_repo=$PROVIDER_IN_REPO ice_url_in_apk=$ICE_IN_APK"
echo "RESULT: $ARM_LEAK arm codes across artifacts"
echo "RESULT: P2P arm_opened_2x=$ARM_OPENED arm_off_session=$ARM_OFF_SESSION arm_off_flood=$ARM_OFF_FLOOD established=$ESTABLISHED knock_flood=$KNOCK_FLOOD session_ended=$SESSION_ENDED"
echo "RESULT: VIDEO bind_to_first_frame_ms=${V_BIND:-none} frames_10s=${V_FRAMES_10S:-none} avg_bitrate_bps=${V_AVG_BPS:-none} dropped_10s=${V_DROPPED:-none} canvas_non_uniform=${V_NON_UNIFORM:-none} device_state_changed=${V_DEVICE_CHANGED:-none} frames_after_close=${V_FRAMES_AFTER_END:-none}"
echo "RESULT: VIDEO window_closing_push_ms=${V_PUSH_MS:-none} window_closing_reason=$(vget WINDOW_CLOSING_REASON) expiry_page_state=${V_EXP_STATE:-none} leftover_app_process=${LEFTOVER_APP_PROCESS:-none} video_started=$(vget VIDEO_STARTED_ROWS) video_stopped=$(vget VIDEO_STOPPED_ROWS) stop_reasons=${V_STOP_REASONS:-none} max_frames_sent=${V_MAX_FRAMES:-none}"
echo "RESULT: BUDGET mb_per_hour=${V_MB_HOUR:-none} hours_in_20gb=${V_HOURS_20GB:-none}"
echo "RESULT: DIAG path=${V_DIAG_PATH:-none} pair_type=${V_DIAG_PAIR:-none} rtt_ms=${V_DIAG_RTT:-none} arm_seconds_left=${V_DIAG_ARM:-none} tap_round_trip_ms=${V_TAP_RTT:-none}"
echo "RESULT: CAMPAIGN over_p2p_rows=${V_CAMPAIGN_ROWS:-none} hold=$(python3 -c "import json;print(json.load(open('$CONSOLE_CONNECT')).get('campaign_hold_status','none'))" 2>/dev/null || echo none) resume=$(python3 -c "import json;print(json.load(open('$CONSOLE_CONNECT')).get('campaign_resume_status','none'))" 2>/dev/null || echo none)"

if [ "$RESULT_FAIL" = "0" ] && [ "$PEER_OK" = "1" ] && [ "${LEDGER_OK:-0}" = "1" ] && [ "$ARM_OPENED" = "1" ] && [ "$ARM_OFF_SESSION" = "1" ] && [ "$ARM_OFF_FLOOD" = "1" ] && [ "$ESTABLISHED" = "1" ] && [ "$KNOCK_FLOOD" = "1" ] && [ "$SESSION_ENDED" = "1" ] && [ "$ARM_LEAK" = "0" ] && [ "${WINDOW_CLOSE_MS:--1}" != "-1" ] && [ "${V_OK:-0}" = "1" ] && [ "${LEFTOVER_APP_PROCESS:-0}" = "0" ]; then
  echo "RESULT: P2P OK"
  exit 0
fi
echo "RESULT: P2P FAIL"
exit 1
