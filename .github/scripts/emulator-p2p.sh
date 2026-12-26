#!/usr/bin/env bash
# D82 (Slice 17): P2P transport control-plane job (p2p-control). Informational in the same
# sense as the other emulator scripts: it drives the debug harness on the API 35 emulator and
# reports numbers; it does not change the relay jobs.
#
# Runner side: signal stub on 127.0.0.1:8787 (loopback only, logs message kinds only), the
# enrolled peer (tools/p2p-peer, @roamhq/wrtc) acting as the controller seat.
# Emulator side: the debug harness loads files/p2p/config.json (runtime config: signalling
# URL, per-run keys, iceServers []), opens an armed window (15 s) and joins the room.
# Peer: unknown-knocker knock (refused, no SDP) -> enrolled knock -> offer -> answer signed
# with the seat key -> data channel -> verify harness binding -> state.get (ok) ->
# app.uninstall without approvals (denied) -> bye -> harness leaves the room and closes its
# signalling socket. The pulled ledger is verified off-device with --expect-p2p.
set -uo pipefail

cd "${GITHUB_WORKSPACE:-.}"
mkdir -p artifacts
POLL=artifacts/p2p-poll.txt
: > "$POLL"
exec > >(tee -a "$POLL") 2>&1

say() { echo; echo "=== $* ==="; }

APK=app/build/outputs/apk/debug/app-debug.apk
HARNESS_CFG=artifacts/p2p-harness-config.json
PEER_CFG=artifacts/p2p-peer-config.json
PEER_LOG=artifacts/p2p-peer-log.jsonl
PEER_OUT=artifacts/p2p-peer-stdout.txt
SIG_LOG=artifacts/p2p-signal-log.jsonl
SIG_OUT=artifacts/p2p-signal-stdout.txt
LEDGER=artifacts/p2p-ledger.jsonl
LEDGER_CHECK=artifacts/p2p-ledger-check.txt
LOGCAT=artifacts/p2p-logcat.txt
PORT=8787
ARM_MS=20000
STUB_PID=""
RESULT_FAIL=0

cleanup() {
  if [ -n "$STUB_PID" ] && kill -0 "$STUB_PID" 2>/dev/null; then
    kill -TERM "$STUB_PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

fail() { echo "RESULT: FAIL $*"; RESULT_FAIL=1; }

if [ ! -f "$APK" ]; then
  echo "RESULT: FAIL no APK at $APK"
  exit 1
fi

adb wait-for-device
PRIMARY="$(adb devices | awk '/^emulator-[0-9]+[[:space:]]+device/{print $1; exit}')"
if [ -z "$PRIMARY" ]; then
  echo "RESULT: FAIL no emulator serial in adb devices"
  exit 1
fi
echo "primary emulator serial: $PRIMARY"
ADB="adb -s $PRIMARY"

say "p2p: per-run identities and configs (no provider URL, key or token in the repo or APK)"
if ! node tools/p2p-peer/gen-config.mjs "$HARNESS_CFG" "$PEER_CFG" "ws://10.0.2.2:$PORT/signal" "ws://127.0.0.1:$PORT/signal" "$ARM_MS"; then
  echo "RESULT: FAIL gen-config failed"
  exit 1
fi
if [ ! -s "$HARNESS_CFG" ] || [ ! -s "$PEER_CFG" ]; then
  echo "RESULT: FAIL gen-config did not write both configs"
  exit 1
fi
TOKEN="$(python3 -c "import json,sys;print(json.load(open(sys.argv[1]))['signalling_token'])" "$HARNESS_CFG")"
ROOM="$(python3 -c "import json,sys;print(json.load(open(sys.argv[1]))['room'])" "$PEER_CFG")"
echo "room prefix: ${ROOM:0:8} token len: ${#TOKEN}"

say "p2p: start the loopback signalling stub (logs message kinds only)"
: > "$SIG_LOG"
node tools/signal-stub/server.mjs --port "$PORT" --log "$SIG_LOG" --token "$TOKEN" > "$SIG_OUT" 2>&1 &
STUB_PID=$!
sleep 1
head -2 "$SIG_OUT" || true

say "p2p: install the debug APK, seed enrollment + files/p2p/config.json, start the armed window"
$ADB install -r "$APK" || fail "adb install"
sleep 2
$ADB shell am force-stop dev.ldah.harness
sleep 1
RECORD='{"enrollment_id":"11111111-1111-4111-8111-111111111111","device_id":"emulator-5554","asset_tag":"LAB-01","device_class":"TEST_TARGET","campaign_id":"campaign-ci","lab_networks":[{"ssid":"LabNet"}],"enrolled_at":"2026-01-01T00:00:00Z"}'
printf '%s' "$RECORD" | $ADB shell "run-as dev.ldah.harness sh -c 'mkdir -p files/enrollment; cat > files/enrollment/record.json'"
cat "$HARNESS_CFG" | $ADB shell "run-as dev.ldah.harness sh -c 'mkdir -p files/p2p; cat > files/p2p/config.json'"
echo "seeded config bytes: $($ADB shell run-as dev.ldah.harness wc -c files/p2p/config.json 2>&1 | tr -d '\r')"
$ADB logcat -c

# P2pDebugActivity is exported=false (debug manifest), so `am start` needs adb root (CI only).
$ADB root >/dev/null 2>&1 || true
sleep 3
adb wait-for-device
$ADB shell am start -n dev.ldah.harness/.p2p.P2pDebugActivity --el arm_ms "$ARM_MS"
echo "am start exit: $?"
sleep 2
$ADB unroot >/dev/null 2>&1 || true
sleep 3
adb wait-for-device
$ADB logcat -d -s LdahP2p:I 2>/dev/null | tail -8 || true

say "p2p: run the enrolled peer (unknown knocker, handshake, state.get, denied app.uninstall)"
node tools/p2p-peer/peer.mjs --config "$PEER_CFG" --log "$PEER_LOG" > "$PEER_OUT" 2>&1
PEER_RC=$?
cat "$PEER_OUT"
echo "peer exit: $PEER_RC"
if [ "$PEER_RC" != "0" ]; then fail "peer exited $PEER_RC"; fi

say "p2p: wait for the armed window to auto-close, then collect the ledger and logs"
sleep 14
$ADB logcat -d -s LdahP2p:I > "$LOGCAT" 2>/dev/null || true
$ADB shell run-as dev.ldah.harness cat files/audit/ledger.jsonl > "$LEDGER" 2>/dev/null || true
echo "ledger rows on device: $(grep -c . "$LEDGER" 2>/dev/null || echo 0)"
echo "--- harness P2P logcat (selected) ---"
grep -E "LDAH_P2P_|LDAH_INDICATOR_" "$LOGCAT" | tail -30 || true

say "p2p: ledger verification (--expect-p2p)"
if python3 .github/scripts/verify_ledger.py "$LEDGER" --expect-p2p | tee "$LEDGER_CHECK"; then
  LEDGER_OK=1
else
  LEDGER_OK=0
  fail "verify_ledger --expect-p2p"
fi

say "p2p: evidence checks"
ARM_OPENED=0; INDICATOR_UP=0; INDICATOR_DOWN=0; ESTABLISHED=0; BINDING=0; ENDED=0; ARM_CLOSED=0
grep -q "LDAH_P2P_ARM_OPENED budget_ms=$ARM_MS initiator=controller" "$LOGCAT" && ARM_OPENED=1
grep -q "LDAH_INDICATOR_UP bound_to=controller" "$LOGCAT" && INDICATOR_UP=1
grep -q "LDAH_INDICATOR_DOWN bound_to=controller" "$LOGCAT" && INDICATOR_DOWN=1
grep -q "LDAH_P2P_SESSION_ESTABLISHED candidate_pair=" "$LOGCAT" && ESTABLISHED=1
grep -q "LDAH_P2P_BINDING_SENT" "$LOGCAT" && BINDING=1
grep -q "LDAH_P2P_SESSION_ENDED reason=controller_closed" "$LOGCAT" && ENDED=1
grep -q "LDAH_P2P_ARM_CLOSED reason=window_expired" "$LOGCAT" && ARM_CLOSED=1
echo "arm_opened=$ARM_OPENED indicator_up=$INDICATOR_UP indicator_down=$INDICATOR_DOWN established=$ESTABLISHED binding=$BINDING ended=$ENDED arm_closed=$ARM_CLOSED"

SUMMARY_JSON="artifacts/p2p-peer-log-summary.json"
HANDSHAKE_MS="$(python3 -c "import json,sys;print(json.load(open(sys.argv[1])).get('handshake_ms',''))" "$SUMMARY_JSON" 2>/dev/null || true)"
FIRST_ENVELOPE_MS="$(python3 -c "import json,sys;print(json.load(open(sys.argv[1])).get('first_envelope_ms',''))" "$SUMMARY_JSON" 2>/dev/null || true)"
PAIR_TYPE="$(python3 -c "import json,sys;print(json.load(open(sys.argv[1])).get('candidate_pair_type',''))" "$SUMMARY_JSON" 2>/dev/null || true)"
DENIED_ERR="$(python3 -c "import json,sys;d=json.load(open(sys.argv[1]));print(d.get('denied_status',''),d.get('denied_error_code',''))" "$SUMMARY_JSON" 2>/dev/null || true)"

SIGNAL_OPEN_A=0; SIGNAL_OPEN_B=0; SIGNAL_HARNESS_CLOSED=0; SIGNAL_LEAK=0
grep -q '"event":"ws_open","conn":"a"' "$SIG_LOG" && SIGNAL_OPEN_A=1
grep -q '"event":"ws_open","conn":"b"' "$SIG_LOG" && SIGNAL_OPEN_B=1
grep -q '"event":"ws_closed","conn":"a"' "$SIG_LOG" && SIGNAL_HARNESS_CLOSED=1
# D79: the signalling log must contain no SDP, signature, envelope or token text.
if [ -n "$TOKEN" ] && grep -qiE "sdp|signature|envelope|$TOKEN|v=0" "$SIG_LOG"; then SIGNAL_LEAK=1; fi
echo "signal_open_a=$SIGNAL_OPEN_A signal_open_b=$SIGNAL_OPEN_B signal_harness_closed=$SIGNAL_HARNESS_CLOSED signal_leak=$SIGNAL_LEAK"
[ "$SIGNAL_OPEN_A" = "1" ] && [ "$SIGNAL_OPEN_B" = "1" ] && [ "$SIGNAL_HARNESS_CLOSED" = "1" ] || fail "signalling stub did not see both peers or the harness close"
[ "$SIGNAL_LEAK" = "0" ] || fail "signalling log leaked content (D79)"

PEER_OK=0
[ "$PEER_RC" = "0" ] && grep -q '"event":"summary"' "$PEER_LOG" && PEER_OK=1
echo "peer_ok=$PEER_OK"

say "p2p: no provider URL, key or token in the repo or the APK"
PROVIDER_IN_REPO=0
if grep -rnE "(stun|turns?):[a-zA-Z0-9.-]+" app/src relay/src tools/p2p-peer tools/signal-stub 2>/dev/null | grep -v node_modules | grep -v "tools/p2p-peer/package-lock" | grep -q .; then
  PROVIDER_IN_REPO=1
fi
TOKEN_IN_APK=0
if unzip -p "$APK" 2>/dev/null | grep -aq "$TOKEN"; then TOKEN_IN_APK=1; fi
ICE_IN_APK=0
if unzip -p "$APK" 2>/dev/null | strings | grep -qE "(stun|turns?):[a-z0-9.-]+\.[a-z]{2,}"; then ICE_IN_APK=1; fi
APK_BYTES="$(stat -c %s "$APK" 2>/dev/null || echo 0)"
echo "provider_in_repo=$PROVIDER_IN_REPO token_in_apk=$TOKEN_IN_APK ice_url_in_apk=$ICE_IN_APK apk_bytes=$APK_BYTES"
[ "$PROVIDER_IN_REPO" = "0" ] || fail "provider URL pattern in repo sources"
[ "$TOKEN_IN_APK" = "0" ] || fail "run token found in the APK"
[ "$ICE_IN_APK" = "0" ] || fail "ICE provider URL found in the APK"

say "RESULT summary"
echo "RESULT: P2P peer_ok=$PEER_OK ledger_ok=${LEDGER_OK:-0} handshake_ms=${HANDSHAKE_MS:-none} first_envelope_ms=${FIRST_ENVELOPE_MS:-none} candidate_pair_type=${PAIR_TYPE:-none} denied=${DENIED_ERR:-none}"
echo "RESULT: P2P arm_opened=$ARM_OPENED indicator_up=$INDICATOR_UP indicator_down=$INDICATOR_DOWN established=$ESTABLISHED binding=$BINDING session_ended=$ENDED arm_closed_expired=$ARM_CLOSED"
echo "RESULT: P2P signal_open_a=$SIGNAL_OPEN_A signal_open_b=$SIGNAL_OPEN_B harness_socket_closed=$SIGNAL_HARNESS_CLOSED signal_leak=$SIGNAL_LEAK provider_in_repo=$PROVIDER_IN_REPO token_in_apk=$TOKEN_IN_APK apk_bytes=$APK_BYTES"

if [ "$RESULT_FAIL" = "0" ] && [ "$PEER_OK" = "1" ] && [ "${LEDGER_OK:-0}" = "1" ] && [ "$ARM_OPENED" = "1" ] && [ "$INDICATOR_UP" = "1" ] && [ "$INDICATOR_DOWN" = "1" ] && [ "$ESTABLISHED" = "1" ] && [ "$ARM_CLOSED" = "1" ]; then
  echo "RESULT: P2P OK"
  exit 0
fi
echo "RESULT: P2P FAIL"
exit 1
