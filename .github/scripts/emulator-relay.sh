#!/usr/bin/env bash
# D55 Slice 8: relay + signed channel + ADB tunnel on the CI emulator (informational, like
# the rest of the emulator job).
#
# Runner side: self-signed relay certificate (per CI run), relay node with an Ed25519 command
# key, one local TCP tunnel listener per registered device.
# Emulator side: the harness connects with SPKI pinning, registers, opens the tunnel and
# pipes bytes to the device's own adb port 5555.
# Runner side: adb connect 127.0.0.1:<tunnel_port>, adb -s ... shell id -> uid=2000(shell),
# then adb disconnect; both sides log the close; the pulled ledger and the relay tunnel log
# are verified off-device (hash chain + tunnel events).
set -uo pipefail

cd "${GITHUB_WORKSPACE:-.}"
mkdir -p artifacts
ART="$PWD/artifacts"
POLL=artifacts/relay-poll.txt
: > "$POLL"
exec > >(tee -a "$POLL") 2>&1
# Slice 21 (CI cycle time): every adb and curl call is bounded so a wedged emulator or
# loopback server fails fast (adb: 30 s, curl: 5 s connect + 200 s total for app.install).
adb() { timeout "${ADB_TIMEOUT:-30}" command adb "$@"; }
curl() { command curl --connect-timeout 5 --max-time "${CURL_MAX_TIME:-200}" "$@"; }

RELAY_STDOUT=artifacts/relay-stdout.txt
RELAY_LOG=artifacts/relay-log.jsonl
CERT=artifacts/relay-cert.pem
KEY=artifacts/relay-key.pem
RELAY_PORT=8443
DEVICE_PORT=5555
RELAY_PID=""
WSSW_PID=""
WSSW_DIR="${GITHUB_WORKSPACE:-.}/ws-scrcpy-web"
WSSW_DATA="$PWD/artifacts/wssw-data"
WSSW_DEPS="$WSSW_DIR/dependencies"
WSSW_ADB="$WSSW_DEPS/adb/adb"
WSSW_HTTP=8123
WSSW_HTTPS=8444
WSSW_ADB_SERVER_PORT=5038
WSSW_DEVLIST_OK=0
WSSW_CAPTURE_OK=0
WSSW_PS_OK=0
INPUT_CMD_ID=""
INPUT_ROUNDTRIP_MS=""
UI_CHANGED=0
DENIED_OK=0
DENIED_DEV_ID=""
# D60: shell fallback (Accessibility disabled, Kadb shell UID 2000).
SHELL_CMD_ID=""
SHELL_OK=0
SHELL_IMPL=""
# D61: controller page run.
CTL_OK=0
CTL_SESSION_ID=""
CTL_TUNNEL_PORT=""
CTL_DRIVER_FILE=artifacts/controller-driver.txt
# D63: Slice 12 device state and app management.
STATE_OK=0
APPS_OK=0
STATE_CMD_ID=""
APPS_CMD_ID=""
FS_OK=0
CLEAR_OK=0
GRANT_OK=0
REVOKE_OK=0
FS_CMD_ID=""
CLEAR_CMD_ID=""
GRANT_CMD_ID=""
REVOKE_CMD_ID=""
TOOL_PKG=""
TOOL_DENIED_OK=0
# D62: device disconnect session + backgrounded-drop repro.
DISC_SESSION_ID=""
BG_DISC_BEFORE=""
BG_DISC_AFTER=""
# D66: per-seat tokens from the relay seat registry (never printed).
SEATS=artifacts/seats.json
OP_TOKEN=""
APPROVER_B_TOKEN=""
APPROVER_C_TOKEN=""
SEAT_A_ID=""
SEAT_B_ID=""
SEAT_C_ID=""
# D66: two-admin approval flow for the destructive app.uninstall.
UNINSTALL_PKG=""
APPROVAL_ID=""
SELF_APPROVAL_OK=0
APPROVAL_ONE_OK=0
STILL_INSTALLED_OK=0
APPROVAL_FLOW_OK=0
UNINSTALL_GONE_OK=0
UNINSTALL_RESTORE_OK=0
SEAT_REVOKE_OK=0
UNAPPROVED_OK=0
# D68: campaign lifecycle and D13 release flow.
RELEASE_APPROVAL_ID=""
HOLD_OK=0
HOLD_SESSION_ENDED_OK=0
HOLD_DENIED_OK=0
RESUME_OK=0
RESUME_SESSION_OK=0
HOLD_SESSION_ID=""
RELEASE_APPROVAL_B_OK=0
RELEASE_APPROVAL_C_OK=0
RELEASE_CODE_SHOWN_OK=0
RELEASE_WRONG_OK=0
RELEASE_STILL_ENROLLED_OK=0
RELEASE_DONE_OK=0
RELEASE_UNENROLLED_OK=0
RELEASE_DENIED_OK=0
RELEASE_EFFECTS_OK=0
# D69: campaign.ends_at automatic end run (second relay run, deadline in the past).
ENDS_ENROLLED_OK=0
ENDS_DENIED_OK=0
ENDS_TUNNEL_OK=0
ENDS_ROW_OK=0
ENDS_LEDGER_OK=0
# D70: APK install/update and offline queue replay.
APK_ID=""
APK_SHA=""
INSTALLED_VERSION=""
INSTALL_OK=0
INSTALL_CMD_ID=""
INSTALL_SHA_MISMATCH_OK=0
INSTALL_SHA_CMD_ID=""
QUEUE_OK=0
QUEUE_REPLAY_OK=0
QUEUE_CMD_ID=""
# D71: persistence layer (privileges, keep-alive, self-heal, guards, display mode, disarm).
PRIV_OK=0
PRIV_ADMIN_OK=0
PRIV_GRANT_OK=0
PRIV_UNINSTALL_BLOCKED_OK=0
PRIV_UNINSTALL_OK=0
KEEPALIVE_OK=0
KEEPALIVE_FGS_OK=0
KEEPALIVE_WHITELIST_OK=0
KEEPALIVE_BUCKET_OK=0
SELFHEAL_OK=0
GUARD_BLOCK_OK=0
GUARD_NEVER_OK=0
GUARD_EXPIRED_OK=0
GUARD_EXHAUSTED_OK=0
DISPLAY_OK=0
DISARM_OK=0
DISARM_FGS_OK=0
DISARM_SELFHEAL_STOPPED_OK=0
DISARM_GUARD_OK=0
DISARM_ENROLLED_OK=0
D71_READY=0
D71_LEDGER_OK=0

say() { echo; echo "=== $* ==="; }

cleanup() {
  if [ -n "$WSSW_PID" ] && kill -0 "$WSSW_PID" 2>/dev/null; then
    kill -TERM "$WSSW_PID" 2>/dev/null || true
    for _ in $(seq 1 20); do
      kill -0 "$WSSW_PID" 2>/dev/null || break
      sleep 0.25
    done
  fi
  if [ -n "$RELAY_PID" ] && kill -0 "$RELAY_PID" 2>/dev/null; then
    kill -TERM "$RELAY_PID" 2>/dev/null || true
    for _ in $(seq 1 20); do
      kill -0 "$RELAY_PID" 2>/dev/null || break
      sleep 0.25
    done
  fi
  if [ -n "${ENDS_PID:-}" ] && kill -0 "$ENDS_PID" 2>/dev/null; then
    kill -TERM "$ENDS_PID" 2>/dev/null || true
  fi
}
trap cleanup EXIT

adb wait-for-device
PRIMARY="$(adb devices | awk '/^emulator-[0-9]+[[:space:]]+device/{print $1; exit}')"
if [ -z "$PRIMARY" ]; then
  echo "RESULT: FAIL no emulator serial in adb devices"
  exit 1
fi
echo "primary emulator serial: $PRIMARY"
ADB="adb -s $PRIMARY"

# D102 (Slice 20): dismiss a system "isn't responding" dialog before UI steps (same ANR
# retry the p2p driver has). Best effort: never fails the run.
dismiss_anr() {
  python3 .github/scripts/anr_dismiss.py "$PRIMARY" 2>/dev/null | grep -q dismissed && echo "dismissed a system ANR dialog" || true
}

say "relay: build check and self-signed certificate for this run (D55 B)"
if [ ! -f relay/dist/main.js ]; then
  echo "relay/dist/main.js is missing; the workflow builds the relay before the emulator step"
  echo "RESULT: FAIL relay not built"
  exit 1
fi
rm -f "$RELAY_STDOUT" "$RELAY_LOG" "$CERT" "$KEY"
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
  -keyout "$KEY" -out "$CERT" -days 2 -subj "/CN=ldah-relay-ci" \
  -addext "subjectAltName=IP:10.0.2.2,IP:127.0.0.1,DNS:localhost" >/dev/null 2>&1
if [ ! -s "$CERT" ] || [ ! -s "$KEY" ]; then
  echo "RESULT: FAIL could not generate the relay certificate"
  exit 1
fi
SPKI_PIN="$(openssl x509 -in "$CERT" -pubkey -noout | openssl pkey -pubin -outform der 2>/dev/null | openssl dgst -sha256 -hex | awk '{print $NF}')"
echo "certificate SPKI SHA-256 pin: $SPKI_PIN"
if ! [[ "$SPKI_PIN" =~ ^[0-9a-f]{64}$ ]]; then
  echo "RESULT: FAIL bad SPKI pin"
  exit 1
fi

say "D66: seat registry bootstrap (requester seat A, approver seats B and C; tokens printed once, never shown)"
rm -f "$SEATS"
SEAT_A_JSON="$(node relay/dist/seats.js --seats "$SEATS" create --name "Requester A" --operator-id op-a --role operator)"
SEAT_B_JSON="$(node relay/dist/seats.js --seats "$SEATS" create --name "Approver B" --operator-id op-b --role approver)"
SEAT_C_JSON="$(node relay/dist/seats.js --seats "$SEATS" create --name "Approver C" --operator-id op-c --role approver)"
OP_TOKEN="$(printf '%s' "$SEAT_A_JSON" | python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])' 2>/dev/null || true)"
APPROVER_B_TOKEN="$(printf '%s' "$SEAT_B_JSON" | python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])' 2>/dev/null || true)"
APPROVER_C_TOKEN="$(printf '%s' "$SEAT_C_JSON" | python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])' 2>/dev/null || true)"
SEAT_A_ID="$(printf '%s' "$SEAT_A_JSON" | python3 -c 'import json,sys; print(json.load(sys.stdin)["seat_id"])' 2>/dev/null || true)"
SEAT_B_ID="$(printf '%s' "$SEAT_B_JSON" | python3 -c 'import json,sys; print(json.load(sys.stdin)["seat_id"])' 2>/dev/null || true)"
SEAT_C_ID="$(printf '%s' "$SEAT_C_JSON" | python3 -c 'import json,sys; print(json.load(sys.stdin)["seat_id"])' 2>/dev/null || true)"
echo "seat registry: $(node relay/dist/seats.js --seats "$SEATS" list 2>/dev/null || true)"
if [ -z "$OP_TOKEN" ] || [ -z "$APPROVER_B_TOKEN" ] || [ -z "$APPROVER_C_TOKEN" ]; then
  echo "RESULT: FAIL could not create the three seats"
  exit 1
fi

say "relay: start wss relay on 127.0.0.1:$RELAY_PORT (Ed25519 key generated per process)"
node relay/dist/main.js --host 127.0.0.1 --port "$RELAY_PORT" --cert "$CERT" --key "$KEY" \
  --log "$RELAY_LOG" --key-id relay-ci-1 --device-port "$DEVICE_PORT" \
  --seats "$SEATS" --test-hooks --command-timeout-ms 15000 \
  --install-timeout-ms 180000 --queue-ttl-ms 300000 \
  --public-url "https://10.0.2.2:$RELAY_PORT" --apk-dir artifacts/apks \
  --wssw-origin "https://127.0.0.1:$WSSW_HTTPS" \
  --adb-bin "$WSSW_ADB" --adb-server-port "$WSSW_ADB_SERVER_PORT" > "$RELAY_STDOUT" 2>&1 &
RELAY_PID=$!
for _ in $(seq 1 40); do
  grep -q "^RELAY_READY " "$RELAY_STDOUT" 2>/dev/null && break
  kill -0 "$RELAY_PID" 2>/dev/null || break
  sleep 0.25
done
if ! grep -q "^RELAY_READY " "$RELAY_STDOUT" 2>/dev/null; then
  echo "relay did not become ready:"
  cat "$RELAY_STDOUT" 2>/dev/null || true
  echo "RESULT: FAIL relay did not start"
  exit 1
fi
RELAY_PUBKEY="$(awk '/^RELAY_PUBKEY /{print $2; exit}' "$RELAY_STDOUT")"
RELAY_PIN_FROM_RELAY="$(awk '/^RELAY_SPKI_PIN /{print $2; exit}' "$RELAY_STDOUT")"
echo "relay ready pid=$RELAY_PID pubkey_len=${#RELAY_PUBKEY} pin_matches_cert=$([ "$RELAY_PIN_FROM_RELAY" = "$SPKI_PIN" ] && echo yes || echo no)"
if [ -z "$RELAY_PUBKEY" ] || [ "$RELAY_PIN_FROM_RELAY" != "$SPKI_PIN" ]; then
  echo "RESULT: FAIL relay key or pin output mismatch"
  exit 1
fi

say "device: seed debug relay config (files/relay/config.json), then start the relay debug entry (D55 B)"
# The record arrives while the app is dead: force-stop first, seed, then start (D53).
$ADB shell am force-stop dev.ldah.harness
sleep 1
CONFIG='{"endpoint":"wss://10.0.2.2:'"$RELAY_PORT"'","spki_sha256":"'"$SPKI_PIN"'","relay_public_key":"'"$RELAY_PUBKEY"'","device_port":'"$DEVICE_PORT"',"heartbeat_ms":3000,"signing_key_id":"relay-ci-1"}'
printf '%s' "$CONFIG" | $ADB shell "run-as dev.ldah.harness sh -c 'mkdir -p files/relay; cat > files/relay/config.json'"
echo "config.json: $($ADB shell run-as dev.ldah.harness cat files/relay/config.json 2>&1 | tr -d '\r')"
echo "enrollment record: $($ADB shell run-as dev.ldah.harness cat files/enrollment/record.json 2>&1 | tr -d '\r')"
$ADB logcat -c

# The debug activity is exported=false, so `am start` needs adb root (CI only, D46/D49).
# adb root/unroot restarts adbd. service.adb.tcp.port=5555 makes the device's adbd listen on
# 127.0.0.1:5555 in the guest (D21 product path dials that port; CI sets it by shell only).
say "device: make the guest adbd listen on 127.0.0.1:$DEVICE_PORT as the shell user (CI only)"
$ADB root >/dev/null 2>&1 || true
sleep 3
adb wait-for-device
$ADB shell setprop service.adb.tcp.port "$DEVICE_PORT" >/dev/null 2>&1 || true
sleep 2
adb wait-for-device
$ADB shell am start -n dev.ldah.harness/.relay.RelayDebugActivity
echo "am start exit: $?"
sleep 2
echo "guardrails + relay startup logcat:"
$ADB logcat -d -s LdahGuardrails:I LdahRelay:I 2>/dev/null | tail -20 || true
$ADB unroot >/dev/null 2>&1 || true
sleep 4
adb wait-for-device
echo "adb shell id: $($ADB shell id | tr -d '\r')"
echo "service.adb.tcp.port: $($ADB shell getprop service.adb.tcp.port | tr -d '\r')"
echo "guest port 5555 listeners: $($ADB shell 'cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | grep -ci ":15B3 "' | tr -d '\r')"

say "wait up to 60s for the harness to register and the relay to open a tunnel listener"
TUNNEL_PORT=""
for _ in $(seq 1 120); do
  if grep -q "^RELAY_DEVICE_REGISTERED " "$RELAY_STDOUT" 2>/dev/null && grep -q "^RELAY_TUNNEL_PORT " "$RELAY_STDOUT" 2>/dev/null; then
    TUNNEL_PORT="$(awk '/^RELAY_TUNNEL_PORT /{for(i=1;i<=NF;i++) if ($i ~ /^port=/) {sub("port=","",$i); print $i}}' "$RELAY_STDOUT" | tail -1)"
    break
  fi
  sleep 0.5
done
echo "--- relay stdout so far ---"
cat "$RELAY_STDOUT" 2>/dev/null || true
echo "--- harness relay logcat ---"
$ADB logcat -d -s LdahRelay:I 2>/dev/null | tail -20 || true
if [ -z "$TUNNEL_PORT" ]; then
  echo "--- diagnostics: harness process, crash log, relay logcat ---"
  echo "pidof dev.ldah.harness: $($ADB shell pidof dev.ldah.harness 2>/dev/null | tr -d '\r')"
  $ADB logcat -d -s LdahGuardrails:I LdahRelay:I LdahOnboarding:I 2>/dev/null | tail -40 || true
  $ADB logcat -d 2>/dev/null | grep -iE "dev.ldah.harness|FATAL EXCEPTION|AndroidRuntime" | tail -40 || true
  $ADB logcat -d -b crash 2>/dev/null | tail -30 || true
  echo "RESULT: FAIL harness did not register or the relay opened no tunnel listener"
  exit 1
fi
echo "relay tunnel endpoint: 127.0.0.1:$TUNNEL_PORT"

say "adb connect 127.0.0.1:$TUNNEL_PORT -> signed tunnel.open -> harness dials 127.0.0.1:$DEVICE_PORT (D55 C)"
adb connect "127.0.0.1:$TUNNEL_PORT" || true
ID_OUT=""
for attempt in $(seq 1 20); do
  ID_OUT="$(adb -s "127.0.0.1:$TUNNEL_PORT" shell id 2>&1 | tr -d '\r' || true)"
  case "$ID_OUT" in
    *"uid=2000(shell)"*) break ;;
  esac
  case "$ID_OUT" in
    *"uid="*) ;;
    *)
      # adb did not finish the handshake through the tunnel yet: reconnect and retry.
      adb disconnect "127.0.0.1:$TUNNEL_PORT" >/dev/null 2>&1 || true
      adb connect "127.0.0.1:$TUNNEL_PORT" || true
      ;;
  esac
  sleep 1
done
echo "adb -s 127.0.0.1:$TUNNEL_PORT shell id: $ID_OUT"
echo "adb devices:"; adb devices || true

say "adb disconnect -> tunnel closes on both sides"
adb disconnect "127.0.0.1:$TUNNEL_PORT" >/dev/null 2>&1 || true
for _ in $(seq 1 20); do
  if grep -q "^RELAY_TUNNEL_CLOSED " "$RELAY_STDOUT" 2>/dev/null; then break; fi
  sleep 0.5
done

say "harness relay logcat after the tunnel closed"
for _ in $(seq 1 20); do
  if $ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -q "LDAH_TUNNEL_CLOSED"; then break; fi
  sleep 0.75
done
$ADB logcat -d -s LdahRelay:I 2>/dev/null | tail -40 || true

say "pull the audit ledger off-device (D52 B) and verify chain + tunnel events off-device (D55 acceptance)"
$ADB shell run-as dev.ldah.harness cat files/audit/ledger.jsonl > artifacts/relay-ledger.jsonl 2>/dev/null || true
VERIFIED=0
if [ -s artifacts/relay-ledger.jsonl ] && python3 .github/scripts/verify_ledger.py artifacts/relay-ledger.jsonl --expect-tunnel --relay-log "$RELAY_LOG"; then
  VERIFIED=1
else
  echo "(ledger file missing, unreadable, or verification failed)"
fi

say "Slice 9 (D57): ws-scrcpy-web behind the relay tunnel"
WSSW_DIR="${GITHUB_WORKSPACE:-.}/ws-scrcpy-web"
WSSW_DATA="$PWD/artifacts/wssw-data"
WSSW_DEPS="$WSSW_DIR/dependencies"
WSSW_ADB="$WSSW_DEPS/adb/adb"
WSSW_HTTP=8123
WSSW_HTTPS=8444
WSSW_ADB_SERVER_PORT=5038
WSSW_SERIAL="127.0.0.1:$TUNNEL_PORT"
if [ ! -f "$WSSW_DIR/dist/index.js" ] || [ ! -x "$WSSW_ADB" ]; then
  echo "ws-scrcpy-web build or its bundled adb is missing; the workflow build step must produce both"
else
  rm -rf "$WSSW_DATA"
  mkdir -p "$WSSW_DATA/tls" "$WSSW_DATA/control"
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
    -keyout "$WSSW_DATA/tls/key.pem" -out "$WSSW_DATA/tls/cert.pem" -days 2 \
    -subj "/CN=ldah-wssw-ci" -addext "subjectAltName=IP:127.0.0.1,DNS:localhost" >/dev/null 2>&1
  # D21 reduced profile: HTTPS, login on. D61: frame-ancestors resolves to the relay origin
  # (the controller page is served by the relay at https://127.0.0.1:8443).
  printf '%s' '{"webPort":8123,"httpsPort":8444,"firstRunComplete":true,"installMode":"user","frameAncestors":["https://127.0.0.1:8443"]}' > "$WSSW_DATA/config.json"
  : > "$WSSW_DATA/control/system-install-declined"

  ( cd "$WSSW_DIR" && exec env DATA_ROOT="$WSSW_DATA" DEPS_PATH="$WSSW_DEPS" \
      WS_SCRCPY_CONFIG="$WSSW_DATA/config.json" WS_SCRCPY_WEB_PORT="$WSSW_HTTP" \
      WS_SCRCPY_NO_BROWSER=1 WS_SCRCPY_SKIP_BOOT_LATEST=1 \
      ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" \
      node dist/index.js > "$ART/wssw-stdout.txt" 2>&1 ) &
  WSSW_PID=$!
  for _ in $(seq 1 60); do
    if curl -s -o /dev/null "http://127.0.0.1:$WSSW_HTTP/"; then break; fi
    sleep 0.5
  done
  echo "ws-scrcpy-web pid=$WSSW_PID http=$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$WSSW_HTTP/" || true)"
  echo "ws-scrcpy-web listening: $(ss -ltn 2>/dev/null | grep -E ":$WSSW_HTTP |:$WSSW_HTTPS " | awk '{print $4}' | tr '\n' ' ')"

  say "ws-scrcpy-web: HTTPS, login on (first-user lockdown, D21)"
  curl -sk -c artifacts/wssw-cookies.txt -o /dev/null "https://127.0.0.1:$WSSW_HTTPS/"
  echo "lockdown: $(curl -sk -b artifacts/wssw-cookies.txt -c artifacts/wssw-cookies.txt -H 'content-type: application/json' -X POST "https://127.0.0.1:$WSSW_HTTPS/api/users" -d '{"adminUsername":"ldah-admin","adminPassword":"ldah-ci-pass-1","username":"ldah-operator","role":"admin","password":"ldah-ci-pass-2"}' || true)"
  echo "login: $(curl -sk -b artifacts/wssw-cookies.txt -c artifacts/wssw-cookies.txt -H 'content-type: application/json' -X POST "https://127.0.0.1:$WSSW_HTTPS/api/auth/login" -d '{"username":"ldah-admin","password":"ldah-ci-pass-1"}' || true)"
  echo "frame-ancestors: $(curl -sk -b artifacts/wssw-cookies.txt -D - -o /dev/null "https://127.0.0.1:$WSSW_HTTPS/" | grep -i '^content-security-policy' | tr -d '\r' || true)"
  echo "capabilities: $(curl -sk -b artifacts/wssw-cookies.txt "https://127.0.0.1:$WSSW_HTTPS/api/capabilities" || true)"
  echo "scan refused: $(curl -sk -b artifacts/wssw-cookies.txt -X POST -H 'content-type: application/json' -d '{}' "https://127.0.0.1:$WSSW_HTTPS/api/devices/scan" || true)"

  say "ws-scrcpy-web: its bundled adb (server port $WSSW_ADB_SERVER_PORT) connects to the relay tunnel endpoint $WSSW_SERIAL"
  ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" connect "$WSSW_SERIAL" || true
  ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" devices || true

  say "ws-scrcpy-web: confirm the device list sees the tunnel endpoint (D57 step 3)"
  TOKEN="$(awk '$6=="ws_scrcpy_token"{print $7}' artifacts/wssw-cookies.txt)"
  SID="$(awk '$6=="wsscrcpy_sid"{print $7}' artifacts/wssw-cookies.txt)"
  if WSSW_DIR="$WSSW_DIR" WS_URL="https://127.0.0.1:$WSSW_HTTPS" ORIGIN="https://127.0.0.1:$WSSW_HTTPS" \
      COOKIE="ws_scrcpy_token=$TOKEN; wsscrcpy_sid=$SID" DEVICE="$WSSW_SERIAL" TIMEOUT_MS=45000 \
      node tools/ws-scrcpy-web/device-list.mjs | tee artifacts/wssw-devicelist.txt; then
    WSSW_DEVLIST_OK=1
  fi

  say "ws-scrcpy-web: open the embed page, wait for decoded frames, screenshot, ps check (D57 steps 3-5)"
  if WSSW_DIR="$WSSW_DIR" BASE_URL="https://127.0.0.1:$WSSW_HTTPS" LDAH_USER="ldah-admin" LDAH_PASS="ldah-ci-pass-1" \
      DEVICE="$WSSW_SERIAL" SHOT="artifacts/ws-scrcpy-frame.png" FRAME_TIMEOUT_MS=120000 \
      ADB_BIN="$WSSW_ADB" ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" \
      node tools/ws-scrcpy-web/capture.mjs | tee artifacts/wssw-capture.txt; then
    WSSW_CAPTURE_OK=1
  fi
  if grep -q '"scrcpyServer":{"user":"shell"' artifacts/wssw-capture.txt 2>/dev/null; then WSSW_PS_OK=1; fi
  echo "artifact: artifacts/ws-scrcpy-frame.png ($(stat -c%s artifacts/ws-scrcpy-frame.png 2>/dev/null || echo 0) bytes)"
  echo "--- ws-scrcpy-web log tail after stream ---"
  tail -25 "$WSSW_DATA/logs/ws-scrcpy-web.log" 2>/dev/null | tee artifacts/wssw-log.txt || true

  say "ws-scrcpy-web: adb disconnect -> second tunnel pair closes in the ledger (D57 step 6)"
  ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" disconnect "$WSSW_SERIAL" >/dev/null 2>&1 || true
  for _ in $(seq 1 40); do
    if [ "$(grep -c '^RELAY_TUNNEL_CLOSED ' "$RELAY_STDOUT" 2>/dev/null)" -ge 2 ] && \
       [ "$(grep -c 'LDAH_TUNNEL_CLOSED' <($ADB logcat -d -s LdahRelay:I 2>/dev/null) 2>/dev/null)" -ge 2 ]; then break; fi
    sleep 0.5
  done
  sleep 1
  echo "--- harness relay logcat after the stream tunnel closed ---"
  $ADB logcat -d -s LdahRelay:I 2>/dev/null | tail -25 || true
  $ADB logcat -d -s LdahRelay:I 2>/dev/null > artifacts/relay-logcat.txt || true
  $ADB shell run-as dev.ldah.harness cat files/audit/ledger.jsonl > artifacts/relay-ledger.jsonl 2>/dev/null || true
  VERIFIED=0
  if [ -s artifacts/relay-ledger.jsonl ] && python3 .github/scripts/verify_ledger.py artifacts/relay-ledger.jsonl --expect-tunnel --relay-log "$RELAY_LOG"; then
    VERIFIED=1
  else
    echo "(ledger after the ws-scrcpy-web tunnel is missing, unreadable, or failed verification)"
  fi
  kill -TERM "$WSSW_PID" 2>/dev/null || true
  for _ in $(seq 1 20); do
    kill -0 "$WSSW_PID" 2>/dev/null || break
    sleep 0.25
  done
  WSSW_PID=""
fi

say "Slice 10 (D59): operator command channel and input tap"
DEVICE_ID="$(awk '/^RELAY_DEVICE_REGISTERED /{for(i=1;i<=NF;i++) if ($i ~ /^device_id=/) {sub("device_id=","",$i); d=$i}} END{print d}' "$RELAY_STDOUT" 2>/dev/null)"
echo "relay registered device_id: $DEVICE_ID"
# The input path needs the Accessibility service bound again after the force-stop in Slice 8.
$ADB shell settings put secure enabled_accessibility_services dev.ldah.harness/.persistence.HarnessAccessibilityService >/dev/null 2>&1 || true
$ADB shell settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
for _ in $(seq 1 20); do
  if $ADB logcat -d -s LdahAccessibility:I 2>/dev/null | grep -q "LDAH_A11Y_CONNECTED"; then break; fi
  sleep 0.5
done
if ! $ADB logcat -d -s LdahAccessibility:I 2>/dev/null | grep -q "LDAH_A11Y_CONNECTED"; then
  # Toggle the setting once to force a rebind.
  $ADB shell settings put secure accessibility_enabled 0 >/dev/null 2>&1 || true
  sleep 1
  $ADB shell settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
  sleep 3
fi
echo "harness accessibility logcat: $($ADB logcat -d -s LdahAccessibility:I 2>/dev/null | tail -3 | tr '\n' ' ')"
# Known element first, coordinates never hard-coded: read the bounds centre from a uiautomator dump.
# The target is the debug activity button LDAH_TAP_TARGET with the counter label TAPS=<n>;
# the harness stays in the foreground, so the relay channel is never backgrounded.
sleep 1
dismiss_anr
$ADB shell uiautomator dump /sdcard/ldah-ui-before.xml >/dev/null 2>&1 || true
$ADB shell cat /sdcard/ldah-ui-before.xml > artifacts/input-before.xml 2>/dev/null || true
TARGET="$(python3 tools/relay/ui.py pick artifacts/input-before.xml LDAH_TAP_TARGET 2>/dev/null || true)"
echo "tap target from uiautomator dump: $TARGET"
X="$(printf '%s' "$TARGET" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("x",""))' 2>/dev/null || true)"
Y="$(printf '%s' "$TARGET" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("y",""))' 2>/dev/null || true)"
if [ -n "$X" ] && [ -n "$Y" ] && [ -n "$DEVICE_ID" ]; then
  BODY="{\"family\":\"input\",\"action\":\"tap\",\"args\":{\"x\":$X,\"y\":$Y}}"
  RESP=""
  # Retry if the harness channel is briefly reconnecting (409 device_not_registered).
  for _ in $(seq 1 20); do
    T0="$(date +%s%N)"
    RESP="$(curl -sk -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/json' -X POST -d "$BODY" \
      "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/commands" || true)"
    T1="$(date +%s%N)"
    case "$RESP" in *device_not_registered*) sleep 0.5 ;; *) break ;; esac
  done
  INPUT_ROUNDTRIP_MS="$(( (T1 - T0) / 1000000 ))"
  echo "operator POST input tap response: $RESP"
  echo "round-trip latency (relay POST -> result): ${INPUT_ROUNDTRIP_MS} ms"
  printf '%s' "$RESP" > artifacts/input-command.json
  INPUT_CMD_ID="$(printf '%s' "$RESP" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("command_id",""))' 2>/dev/null || true)"
  sleep 2
  $ADB shell uiautomator dump /sdcard/ldah-ui-after.xml >/dev/null 2>&1 || true
  $ADB shell cat /sdcard/ldah-ui-after.xml > artifacts/input-after.xml 2>/dev/null || true
  DIFF="$(python3 tools/relay/ui.py diff artifacts/input-before.xml artifacts/input-after.xml 2>/dev/null || true)"
  echo "screen diff after tap: $DIFF"
  echo "tap counter after tap: $(grep -o 'text="TAPS=[0-9]*"' artifacts/input-after.xml 2>/dev/null | head -1)"
  if grep -q 'text="TAPS=1"' artifacts/input-after.xml 2>/dev/null; then UI_CHANGED=1; fi
  echo "--- harness relay logcat after the input command ---"
  $ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -E "LDAH_COMMAND_FINISHED|LDAH_COMMAND_REJECTED|LDAH_HEARTBEAT|LDAH_RELAY_DISCONNECTED" | tail -10 || true
else
  echo "no tap target found in the uiautomator dump (or no registered device_id)"
fi
echo "--- harness relay logcat after the input command ---"
$ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -E "LDAH_COMMAND_FINISHED|LDAH_COMMAND_REJECTED|LDAH_SCRCPY" | tail -10 || true

say "D60: heartbeat / channel drop diagnostics (process state + surrounding logcat)"
HEARTBEAT_FILE=artifacts/relay-heartbeat.txt
proc_state() {
  $ADB shell dumpsys activity processes 2>/dev/null | tr -d '\r' | grep -A16 -m1 'dev.ldah.harness' | grep -iE 'ProcessRecord|oom:|state=|curProc' | head -6 | tr '\n' ' ' | sed 's/  */ /g' | cut -c1-700
}
{
  echo "== process state after the input command =="
  echo "process_state: $(proc_state)"
  echo "== LdahRelay connect/disconnect/heartbeat lines =="
  $ADB logcat -d -v time -s LdahRelay:I 2>/dev/null | grep -E 'LDAH_RELAY_(CONNECTED|DISCONNECTED|RECONNECT|REGISTERED)|LDAH_HEARTBEAT' | tail -30 || true
  echo "== full logcat around any LDAH_RELAY_DISCONNECTED =="
  $ADB logcat -d -v time 2>/dev/null | grep -B6 -A6 'LDAH_RELAY_DISCONNECTED' | tail -60 || true
  echo "disconnect_count=$($ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -c 'LDAH_RELAY_DISCONNECTED' || true)"
} > "$HEARTBEAT_FILE" 2>&1 || true
cat "$HEARTBEAT_FILE" 2>/dev/null || true

say "D60: shell fallback with Accessibility disabled (input through the Kadb shell, UID 2000)"
$ADB shell settings put secure accessibility_enabled 0 >/dev/null 2>&1 || true
$ADB shell settings delete secure enabled_accessibility_services >/dev/null 2>&1 || true
sleep 3
echo "accessibility after disable: $($ADB shell dumpsys accessibility 2>/dev/null | tr -d '\r' | grep -E 'Bound services|dev.ldah.harness' | head -5 | tr '\n' ' ' | cut -c1-300)"
if [ -n "${X:-}" ] && [ -n "${Y:-}" ] && [ -n "$DEVICE_ID" ]; then
  SHELL_BODY="{\"family\":\"input\",\"action\":\"tap\",\"args\":{\"x\":$X,\"y\":$Y}}"
  SHELL_RESP=""
  for _ in $(seq 1 20); do
    SHELL_RESP="$(curl -sk -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/json' -X POST -d "$SHELL_BODY" \
      "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/commands" || true)"
    case "$SHELL_RESP" in *device_not_registered*) sleep 0.5 ;; *) break ;; esac
  done
  echo "operator POST input tap (Accessibility disabled) response: $SHELL_RESP"
  printf '%s' "$SHELL_RESP" > artifacts/shell-command.json
  SHELL_CMD_ID="$(printf '%s' "$SHELL_RESP" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("command_id",""))' 2>/dev/null || true)"
  SHELL_IMPL="$(printf '%s' "$SHELL_RESP" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("implementation","") or "")' 2>/dev/null || true)"
  sleep 2
  $ADB shell uiautomator dump /sdcard/ldah-ui-shell-after.xml >/dev/null 2>&1 || true
  $ADB shell cat /sdcard/ldah-ui-shell-after.xml > artifacts/input-shell-after.xml 2>/dev/null || true
  echo "tap counter after shell-fallback tap: $(grep -o 'text="TAPS=[0-9]*"' artifacts/input-shell-after.xml 2>/dev/null | head -1)"
  echo "--- harness relay logcat after the shell-fallback command ---"
  $ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -E 'LDAH_COMMAND_FINISHED|LDAH_SHELL_INPUT' | tail -6 || true
  if [ "$SHELL_IMPL" = "shell" ] && grep -q 'text="TAPS=2"' artifacts/input-shell-after.xml 2>/dev/null; then SHELL_OK=1; fi
fi
# Re-enable Accessibility for the later stages.
$ADB shell settings put secure enabled_accessibility_services dev.ldah.harness/.persistence.HarnessAccessibilityService >/dev/null 2>&1 || true
$ADB shell settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
sleep 3
echo "accessibility after re-enable: $($ADB shell dumpsys accessibility 2>/dev/null | tr -d '\r' | grep -E 'Bound services|dev.ldah.harness' | head -5 | tr '\n' ' ' | cut -c1-300)"

say "Slice 10 (D59): denied case - device in UNENROLLED state (no enrollment record)"
$ADB shell run-as dev.ldah.harness cat files/enrollment/record.json > artifacts/enrollment-record.json 2>/dev/null || true
$ADB shell am force-stop dev.ldah.harness
$ADB shell run-as dev.ldah.harness rm -f files/enrollment/record.json
sleep 1
$ADB root >/dev/null 2>&1 || true
sleep 3
adb wait-for-device
$ADB shell am start -n dev.ldah.harness/.relay.RelayDebugActivity >/dev/null 2>&1 || true
sleep 2
$ADB unroot >/dev/null 2>&1 || true
sleep 4
adb wait-for-device
for _ in $(seq 1 40); do
  LAST_REG="$(awk '/^RELAY_DEVICE_REGISTERED /{for(i=1;i<=NF;i++) if ($i ~ /^device_id=/) {sub("device_id=","",$i); d=$i}} END{print d}' "$RELAY_STDOUT" 2>/dev/null)"
  if [ -n "$LAST_REG" ] && [ "$LAST_REG" != "$DEVICE_ID" ] && grep -q "^RELAY_TUNNEL_PORT device_id=$LAST_REG " "$RELAY_STDOUT" 2>/dev/null; then
    DENIED_DEV_ID="$LAST_REG"
    break
  fi
  sleep 0.5
done
echo "UNENROLLED device_id: $DENIED_DEV_ID"
echo "guardrails logcat: $($ADB logcat -d -s LdahGuardrails:I 2>/dev/null | tail -2 | tr '\n' ' ')"
if [ -n "$DENIED_DEV_ID" ]; then
  TX="${X:-540}"
  TY="${Y:-960}"
  DENY_BODY="{\"family\":\"input\",\"action\":\"tap\",\"args\":{\"x\":$TX,\"y\":$TY}}"
  D0="$(date +%s%N)"
  DENY_RESP="$(curl -sk -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/json' -X POST -d "$DENY_BODY" \
    "https://127.0.0.1:$RELAY_PORT/v1/devices/$DENIED_DEV_ID/commands" || true)"
  D1="$(date +%s%N)"
  echo "denied POST input tap response: $DENY_RESP"
  echo "denied round-trip latency (relay POST -> result): $(( (D1 - D0) / 1000000 )) ms"
  # The relay prints canonical JSON (keys sorted: error_code before status), so test separately.
  case "$DENY_RESP" in
    *'"status":"denied"'*) case "$DENY_RESP" in *'"error_code":"scope_denied"'*) DENIED_OK=1 ;; esac ;;
  esac
  # D63: state/app/perm families are denied on an UNENROLLED device too.
  TOOL_DENY_RESP="$(curl -sk -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/json' -X POST \
    -d '{"family":"state","action":"get","args":{}}' \
    "https://127.0.0.1:$RELAY_PORT/v1/devices/$DENIED_DEV_ID/commands" || true)"
  echo "denied POST state get response: $TOOL_DENY_RESP"
  case "$TOOL_DENY_RESP" in
    *'"status":"denied"'*) case "$TOOL_DENY_RESP" in *'"error_code":"scope_denied"'*) TOOL_DENIED_OK=1 ;; esac ;;
  esac
fi
sleep 1
$ADB shell run-as dev.ldah.harness cat files/audit/ledger.jsonl > artifacts/relay-ledger.jsonl 2>/dev/null || true
$ADB logcat -d -s LdahRelay:I 2>/dev/null > artifacts/relay-logcat.txt || true
VERIFIED=0
if [ -s artifacts/relay-ledger.jsonl ]; then
  VERIFY_ARGS=(artifacts/relay-ledger.jsonl --expect-tunnel --relay-log "$RELAY_LOG" --expect-denied)
  [ "$TOOL_DENIED_OK" = "1" ] && VERIFY_ARGS+=(--expect-tool-denied)
  [ -n "$INPUT_CMD_ID" ] && VERIFY_ARGS+=(--expect-command "$INPUT_CMD_ID")
  [ -n "$SHELL_CMD_ID" ] && VERIFY_ARGS+=(--expect-shell-command "$SHELL_CMD_ID")
  if python3 .github/scripts/verify_ledger.py "${VERIFY_ARGS[@]}"; then
    VERIFIED=1
  else
    echo "(ledger after the input commands is missing, unreadable, or failed verification)"
  fi
else
  echo "(ledger after the input commands is missing or unreadable)"
fi

say "Slice 11 (D61): controller page v0 + sessions - restore enrollment, restart harness"
$ADB shell am force-stop dev.ldah.harness
$ADB shell "run-as dev.ldah.harness sh -c 'mkdir -p files/enrollment; cat > files/enrollment/record.json'" < artifacts/enrollment-record.json
echo "enrollment record restored: $($ADB shell run-as dev.ldah.harness cat files/enrollment/record.json 2>&1 | tr -d '\r' | cut -c1-160)"
$ADB shell settings put secure enabled_accessibility_services dev.ldah.harness/.persistence.HarnessAccessibilityService >/dev/null 2>&1 || true
$ADB shell settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
# D58 diagnostics from the stream stage: keep them before logcat is cleared.
$ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -E 'LDAH_SCRCPY_POLL' > artifacts/relay-scrcpy-poll.txt || true
# Earlier logcat (tunnel closes, input commands) is kept for the final result checks.
$ADB logcat -d -s LdahRelay:I 2>/dev/null > artifacts/relay-logcat-early.txt || true
$ADB logcat -c
$ADB root >/dev/null 2>&1 || true
sleep 3
adb wait-for-device
# Snapshot the relay stdout before the app restarts so the new registration is found in the tail.
BEFORE_LINES="$(wc -l < "$RELAY_STDOUT")"
$ADB shell am start -n dev.ldah.harness/.relay.RelayDebugActivity >/dev/null 2>&1 || true
sleep 2
$ADB unroot >/dev/null 2>&1 || true
sleep 4
adb wait-for-device
echo "adb shell id: $($ADB shell id | tr -d '\r')"
for _ in $(seq 1 80); do
  if tail -n +$((BEFORE_LINES + 1)) "$RELAY_STDOUT" | grep -q "^RELAY_DEVICE_REGISTERED device_id=$DEVICE_ID " && \
     tail -n +$((BEFORE_LINES + 1)) "$RELAY_STDOUT" | grep -q "^RELAY_TUNNEL_PORT device_id=$DEVICE_ID "; then break; fi
  sleep 0.5
done
echo "--- relay stdout after the enrolled restart ---"
tail -n +$((BEFORE_LINES + 1)) "$RELAY_STDOUT" 2>/dev/null | head -20 || true
CTL_TUNNEL_PORT="$(tail -n +$((BEFORE_LINES + 1)) "$RELAY_STDOUT" | awk '/^RELAY_TUNNEL_PORT /{for(i=1;i<=NF;i++) if ($i ~ /^port=/) {sub("port=","",$i); p=$i}} END{print p}')"
echo "controller run: relay registered $DEVICE_ID, tunnel endpoint 127.0.0.1:$CTL_TUNNEL_PORT"
if [ -n "$CTL_TUNNEL_PORT" ] && [ -f "$WSSW_DIR/dist/index.js" ]; then
  say "Slice 11: ws-scrcpy-web with frame-ancestors = relay origin (https://127.0.0.1:$RELAY_PORT)"
  rm -rf "$WSSW_DATA"
  mkdir -p "$WSSW_DATA/tls" "$WSSW_DATA/control"
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
    -keyout "$WSSW_DATA/tls/key.pem" -out "$WSSW_DATA/tls/cert.pem" -days 2 \
    -subj "/CN=ldah-wssw-ci" -addext "subjectAltName=IP:127.0.0.1,DNS:localhost" >/dev/null 2>&1
  printf '%s' '{"webPort":8123,"httpsPort":8444,"firstRunComplete":true,"installMode":"user","frameAncestors":["https://127.0.0.1:8443"]}' > "$WSSW_DATA/config.json"
  : > "$WSSW_DATA/control/system-install-declined"
  ( cd "$WSSW_DIR" && exec env DATA_ROOT="$WSSW_DATA" DEPS_PATH="$WSSW_DEPS" \
      WS_SCRCPY_CONFIG="$WSSW_DATA/config.json" WS_SCRCPY_WEB_PORT="$WSSW_HTTP" \
      WS_SCRCPY_NO_BROWSER=1 WS_SCRCPY_SKIP_BOOT_LATEST=1 \
      ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" \
      node dist/index.js > "$ART/wssw11-stdout.txt" 2>&1 ) &
  WSSW_PID=$!
  for _ in $(seq 1 60); do
    if curl -s -o /dev/null "http://127.0.0.1:$WSSW_HTTP/"; then break; fi
    sleep 0.5
  done
  curl -sk -c artifacts/wssw11-cookies.txt -o /dev/null "https://127.0.0.1:$WSSW_HTTPS/"
  echo "lockdown: $(curl -sk -b artifacts/wssw11-cookies.txt -c artifacts/wssw11-cookies.txt -H 'content-type: application/json' -X POST "https://127.0.0.1:$WSSW_HTTPS/api/users" -d '{"adminUsername":"ldah-admin","adminPassword":"ldah-ci-pass-1","username":"ldah-operator","role":"admin","password":"ldah-ci-pass-2"}' || true)"
  echo "login: $(curl -sk -b artifacts/wssw11-cookies.txt -c artifacts/wssw11-cookies.txt -H 'content-type: application/json' -X POST "https://127.0.0.1:$WSSW_HTTPS/api/auth/login" -d '{"username":"ldah-admin","password":"ldah-ci-pass-1"}' || true)"
  echo "frame-ancestors: $(curl -sk -b artifacts/wssw11-cookies.txt -D - -o /dev/null "https://127.0.0.1:$WSSW_HTTPS/" | grep -i '^content-security-policy' | tr -d '\r' || true)"
  say "Slice 11: bundled adb connects to the relay tunnel endpoint 127.0.0.1:$CTL_TUNNEL_PORT"
  OPENED_BEFORE="$(grep -c '^RELAY_TUNNEL_OPENED ' "$RELAY_STDOUT" 2>/dev/null || true)"
  ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" connect "127.0.0.1:$CTL_TUNNEL_PORT" || true
  for _ in $(seq 1 40); do
    if [ "$(grep -c '^RELAY_TUNNEL_OPENED ' "$RELAY_STDOUT" 2>/dev/null || echo 0)" -gt "${OPENED_BEFORE:-0}" ]; then break; fi
    sleep 0.5
  done
  echo "relay tunnel opened for the controller stream: $(grep '^RELAY_TUNNEL_OPENED ' "$RELAY_STDOUT" | tail -1)"
  sleep 1
  dismiss_anr
  $ADB shell uiautomator dump /sdcard/ldah-ctl-before.xml >/dev/null 2>&1 || true
  $ADB shell cat /sdcard/ldah-ctl-before.xml > artifacts/controller-before.xml 2>/dev/null || true
  CTL_TARGET="$(python3 tools/relay/ui.py pick artifacts/controller-before.xml LDAH_TAP_TARGET 2>/dev/null || true)"
  echo "controller tap target from uiautomator dump: $CTL_TARGET"
  CTL_X="$(printf '%s' "$CTL_TARGET" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("x",""))' 2>/dev/null || true)"
  CTL_Y="$(printf '%s' "$CTL_TARGET" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("y",""))' 2>/dev/null || true)"
  if [ -n "$CTL_X" ] && [ -n "$CTL_Y" ]; then
    # D66: disposable system package for the destructive app.uninstall (uninstalled for user 0, then restored).
    for p in com.android.calculator2 com.android.deskclock com.android.calendar com.android.gallery3d com.android.camera2; do
      if $ADB shell pm list packages 2>/dev/null | tr -d '\r' | grep -qx "package:$p"; then UNINSTALL_PKG="$p"; break; fi
    done
    echo "D66 disposable uninstall package: ${UNINSTALL_PKG:-none}"
    say "Slice 11: Playwright drives the controller page (list, stream frames, overlay tap, session end, Tools panel, uninstall approval request)"
    if WSSW_DIR="$WSSW_DIR" WSSW_URL="https://127.0.0.1:$WSSW_HTTPS" LDAH_USER="ldah-admin" LDAH_PASS="ldah-ci-pass-1" \
        RELAY_URL="https://127.0.0.1:$RELAY_PORT" OP_TOKEN="$OP_TOKEN" DEVICE_ID="$DEVICE_ID" \
        TAP_X="$CTL_X" TAP_Y="$CTL_Y" HOST_ADB="adb" HOST_SERIAL="$PRIMARY" \
        SHOT="artifacts/controller-page.png" SHOT_END="artifacts/controller-end.png" AFTER_XML="artifacts/controller-after.xml" \
        UNINSTALL_PKG="$UNINSTALL_PKG" \
        FRAME_TIMEOUT_MS=120000 node tools/relay/controller.mjs > "$CTL_DRIVER_FILE" 2>&1; then
      CTL_OK=1
    fi
    cat "$CTL_DRIVER_FILE" 2>/dev/null || true
    sed -n 's/^LDAH_CONTROLLER_DRIVER //p' "$CTL_DRIVER_FILE" 2>/dev/null | tail -1 > artifacts/controller-driver.json || true
  else
    echo "no controller tap target found in the uiautomator dump"
  fi
  CTL_SESSION_ID="$(sed -n 's/^LDAH_CONTROLLER_DRIVER //p' "$CTL_DRIVER_FILE" 2>/dev/null | tail -1 | python3 -c 'import json,sys; print(json.load(sys.stdin).get("sessionId") or "")' 2>/dev/null || true)"
  echo "controller session_id: $CTL_SESSION_ID"
  # D66: approval request opened from the Tools panel Uninstall button (202 pending).
  APPROVAL_ID="$(python3 -c 'import json; print(json.load(open("artifacts/controller-driver.json")).get("approvalId") or "")' 2>/dev/null || true)"
  echo "controller approval request id: ${APPROVAL_ID:-none}"
  # D68: release request opened from the controller "Request release" button.
  RELEASE_APPROVAL_ID="$(python3 -c 'import json; print(json.load(open("artifacts/controller-driver.json")).get("releaseApprovalId") or "")' 2>/dev/null || true)"
  echo "controller release request id: ${RELEASE_APPROVAL_ID:-none}"
  say "Slice 11: bundled adb disconnect -> controller-stream tunnel closes; ledger pull"
  CLOSED_BEFORE="$(grep -c '^RELAY_TUNNEL_CLOSED ' "$RELAY_STDOUT" 2>/dev/null || true)"
  ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" disconnect "127.0.0.1:$CTL_TUNNEL_PORT" >/dev/null 2>&1 || true
  for _ in $(seq 1 40); do
    if [ "$(grep -c '^RELAY_TUNNEL_CLOSED ' "$RELAY_STDOUT" 2>/dev/null || echo 0)" -gt "${CLOSED_BEFORE:-0}" ]; then break; fi
    sleep 0.5
  done
  sleep 2
  if [ -n "$WSSW_PID" ] && kill -0 "$WSSW_PID" 2>/dev/null; then
    kill -TERM "$WSSW_PID" 2>/dev/null || true
    for _ in $(seq 1 20); do kill -0 "$WSSW_PID" 2>/dev/null || break; sleep 0.25; done
  fi
  WSSW_PID=""
fi
say "Slice 12 (D63): device state and app management through the operator API"
post_tool() {
  curl -sk -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/json' -X POST -d "$1" \
    "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/commands" || true
}
tool_ok() {
  printf '%s' "$1" | python3 -c 'import json,sys; r=json.load(sys.stdin); assert r.get("status")=="ok", r' 2>/dev/null
}
tool_cmd_id() {
  printf '%s' "$1" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("command_id",""))' 2>/dev/null || true
}
STATE_RESP="$(post_tool '{"family":"state","action":"get","args":{}}')"
echo "state.get response: $STATE_RESP"
printf '%s' "$STATE_RESP" > artifacts/state-command.json
STATE_CMD_ID="$(tool_cmd_id "$STATE_RESP")"
if printf '%s' "$STATE_RESP" | python3 -c '
import json,sys
r=json.load(sys.stdin)
d=r.get("data") or {}
assert r.get("status")=="ok", r.get("status")
assert isinstance(d.get("battery_percent"), int), d
assert isinstance(d.get("storage_free_kb"), int), d
assert isinstance(d.get("foreground_pkg"), str) and d["foreground_pkg"], d
print("state.get ok: battery=%s storage_free_kb=%s foreground=%s" % (d.get("battery_percent"), d.get("storage_free_kb"), d.get("foreground_pkg")))
' > artifacts/state-summary.txt 2>&1; then STATE_OK=1; fi
cat artifacts/state-summary.txt 2>/dev/null || true
APPS_RESP="$(post_tool '{"family":"app","action":"list","args":{}}')"
printf '%s' "$APPS_RESP" > artifacts/apps-command.json
echo "app.list response bytes: ${#APPS_RESP}"
APPS_CMD_ID="$(tool_cmd_id "$APPS_RESP")"
if printf '%s' "$APPS_RESP" | python3 -c '
import json,sys
r=json.load(sys.stdin)
pkgs=(r.get("data") or {}).get("packages") or []
names=[p.get("package") for p in pkgs]
assert r.get("status")=="ok", r.get("status")
assert "dev.ldah.harness" in names, names[:5]
h=next(p for p in pkgs if p.get("package")=="dev.ldah.harness")
print("app.list ok: count=%d harness=%s" % (len(pkgs), json.dumps(h)))
' > artifacts/apps-summary.txt 2>&1; then APPS_OK=1; fi
cat artifacts/apps-summary.txt 2>/dev/null || true
TOOL_PKG=""
for p in com.android.camera2 com.google.android.GoogleCamera com.android.gallery3d com.android.deskclock com.android.calculator2; do
  if $ADB shell pm list packages 2>/dev/null | tr -d '\r' | grep -qx "package:$p"; then
    [ -z "$TOOL_PKG" ] && TOOL_PKG="$p"
    if $ADB shell dumpsys package "$p" 2>/dev/null | tr -d '\r' | grep -q 'android.permission.CAMERA'; then TOOL_PKG="$p"; break; fi
  fi
done
echo "disposable test package: ${TOOL_PKG:-none}"
if [ -n "$TOOL_PKG" ]; then
  FS_RESP="$(post_tool "{\"family\":\"app\",\"action\":\"action\",\"args\":{\"package\":\"$TOOL_PKG\",\"action\":\"force-stop\"}}")"
  echo "force-stop response: $FS_RESP"
  printf '%s' "$FS_RESP" > artifacts/tool-force-stop.json
  FS_CMD_ID="$(tool_cmd_id "$FS_RESP")"
  sleep 1
  FS_STOPPED="$($ADB shell dumpsys package "$TOOL_PKG" 2>/dev/null | tr -d '\r' | grep -m1 -o 'stopped=[a-z]*' || true)"
  echo "dumpsys package after force-stop: $FS_STOPPED"
  if tool_ok "$FS_RESP" && printf '%s' "$FS_STOPPED" | grep -q 'stopped=true'; then FS_OK=1; fi

  CLEAR_RESP="$(post_tool "{\"family\":\"app\",\"action\":\"action\",\"args\":{\"package\":\"$TOOL_PKG\",\"action\":\"clear-data\"}}")"
  echo "clear-data response: $CLEAR_RESP"
  printf '%s' "$CLEAR_RESP" > artifacts/tool-clear-data.json
  CLEAR_CMD_ID="$(tool_cmd_id "$CLEAR_RESP")"
  sleep 1
  CLEAR_STOPPED="$($ADB shell dumpsys package "$TOOL_PKG" 2>/dev/null | tr -d '\r' | grep -m1 -o 'stopped=[a-z]*' || true)"
  echo "dumpsys package after clear-data: $CLEAR_STOPPED"
  if tool_ok "$CLEAR_RESP" && printf '%s' "$CLEAR_STOPPED" | grep -q 'stopped=true'; then CLEAR_OK=1; fi

  GRANT_RESP="$(post_tool "{\"family\":\"perm\",\"action\":\"action\",\"args\":{\"package\":\"$TOOL_PKG\",\"permission\":\"android.permission.CAMERA\",\"action\":\"grant\"}}")"
  echo "grant CAMERA response: $GRANT_RESP"
  printf '%s' "$GRANT_RESP" > artifacts/tool-grant.json
  GRANT_CMD_ID="$(tool_cmd_id "$GRANT_RESP")"
  sleep 1
  GRANT_LINE="$($ADB shell dumpsys package "$TOOL_PKG" 2>/dev/null | tr -d '\r' | grep -E 'android.permission.CAMERA: granted=' | head -1 || true)"
  echo "dumpsys package CAMERA after grant: $GRANT_LINE"
  if tool_ok "$GRANT_RESP" && printf '%s' "$GRANT_LINE" | grep -q 'granted=true'; then GRANT_OK=1; fi

  REVOKE_RESP="$(post_tool "{\"family\":\"perm\",\"action\":\"action\",\"args\":{\"package\":\"$TOOL_PKG\",\"permission\":\"android.permission.CAMERA\",\"action\":\"revoke\"}}")"
  echo "revoke CAMERA response: $REVOKE_RESP"
  printf '%s' "$REVOKE_RESP" > artifacts/tool-revoke.json
  REVOKE_CMD_ID="$(tool_cmd_id "$REVOKE_RESP")"
  sleep 1
  REVOKE_LINE="$($ADB shell dumpsys package "$TOOL_PKG" 2>/dev/null | tr -d '\r' | grep -E 'android.permission.CAMERA: granted=' | head -1 || true)"
  echo "dumpsys package CAMERA after revoke: $REVOKE_LINE"
  if tool_ok "$REVOKE_RESP" && printf '%s' "$REVOKE_LINE" | grep -q 'granted=false'; then REVOKE_OK=1; fi
fi

say "D66 (Slice 13): two-admin approval for the destructive app.uninstall (${UNINSTALL_PKG:-none})"
approval_decision() { # token approval_id decision body_path -> prints the HTTP status code
  curl -sk -o "$4" -w '%{http_code}' -H "Authorization: Bearer $1" -H 'content-type: application/json' \
    -X POST -d "{\"decision\":\"$3\"}" \
    "https://127.0.0.1:$RELAY_PORT/v1/approvals/$2/decisions" || true
}
if [ -n "$UNINSTALL_PKG" ]; then
  if [ -z "$APPROVAL_ID" ]; then
    echo "driver returned no approval id; opening the approval request by API"
    REQ_CODE="$(curl -sk -o artifacts/tool-uninstall.json -w '%{http_code}' -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/json' -X POST \
      -d "{\"family\":\"app\",\"action\":\"uninstall\",\"args\":{\"package\":\"$UNINSTALL_PKG\"}}" \
      "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/commands" || true)"
    echo "app.uninstall request http=$REQ_CODE body=$(cat artifacts/tool-uninstall.json 2>/dev/null || true)"
    APPROVAL_ID="$(python3 -c 'import json; print(json.load(open("artifacts/tool-uninstall.json")).get("approval_id",""))' 2>/dev/null || true)"
  fi
  echo "approval request id: ${APPROVAL_ID:-none}"
  curl -sk -H "Authorization: Bearer $OP_TOKEN" "https://127.0.0.1:$RELAY_PORT/v1/approvals" -o artifacts/approvals-pending.json || true
  echo "pending approvals: $(cat artifacts/approvals-pending.json 2>/dev/null || true)"
  if [ -n "$APPROVAL_ID" ]; then
    # Requester's own seat may not approve: 403 self_approval_forbidden.
    SELF_CODE="$(approval_decision "$OP_TOKEN" "$APPROVAL_ID" granted artifacts/approval-self.json)"
    echo "seat A self-approval http=$SELF_CODE body=$(cat artifacts/approval-self.json 2>/dev/null || true)"
    if [ "$SELF_CODE" = "403" ] && grep -q '"error":"self_approval_forbidden"' artifacts/approval-self.json 2>/dev/null; then SELF_APPROVAL_OK=1; fi
    # Approver B grants: request stays pending (1 of 2); package still installed.
    B_CODE="$(approval_decision "$APPROVER_B_TOKEN" "$APPROVAL_ID" granted artifacts/approval-b.json)"
    echo "seat B approval http=$B_CODE body=$(cat artifacts/approval-b.json 2>/dev/null || true)"
    if [ "$B_CODE" = "200" ] && grep -q '"status":"pending"' artifacts/approval-b.json 2>/dev/null; then APPROVAL_ONE_OK=1; fi
    sleep 1
    if $ADB shell pm list packages 2>/dev/null | tr -d '\r' | grep -qx "package:$UNINSTALL_PKG"; then STILL_INSTALLED_OK=1; fi
    echo "package still installed after one approval: $STILL_INSTALLED_OK"
    # Approver C grants: second approval -> relay signs app.uninstall with two approval_refs.
    C_CODE="$(approval_decision "$APPROVER_C_TOKEN" "$APPROVAL_ID" granted artifacts/approval-c.json)"
    echo "seat C approval http=$C_CODE body=$(cat artifacts/approval-c.json 2>/dev/null || true)"
    if grep -q '"status":"granted"' artifacts/approval-c.json 2>/dev/null && grep -q '"command_status":"ok"' artifacts/approval-c.json 2>/dev/null; then APPROVAL_FLOW_OK=1; fi
    sleep 2
    if ! $ADB shell pm list packages 2>/dev/null | tr -d '\r' | grep -qx "package:$UNINSTALL_PKG"; then UNINSTALL_GONE_OK=1; fi
    echo "package gone from pm list packages: $UNINSTALL_GONE_OK"
    echo "--- harness relay logcat after the approved uninstall ---"
    $ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -E 'LDAH_APPROVAL|LDAH_COMMAND_FINISHED' | tail -12 || true
    # Restore the disposable system package so later stages are unaffected.
    $ADB shell cmd package install-existing "$UNINSTALL_PKG" >/dev/null 2>&1 || true
    sleep 2
    if $ADB shell pm list packages 2>/dev/null | tr -d '\r' | grep -qx "package:$UNINSTALL_PKG"; then UNINSTALL_RESTORE_OK=1; fi
    echo "package restored with cmd package install-existing: $UNINSTALL_RESTORE_OK"
    # D66 A (revoke moved after D68 release so approver B can still approve the release):
  fi
  # D66 C negative: a signed app.uninstall without two approval_refs is rejected by the harness.
  if [ -n "$DEVICE_ID" ]; then
    UNRESP="$(curl -sk -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/json' -X POST \
      -d "{\"package\":\"$UNINSTALL_PKG\"}" \
      "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/_test/unapproved-uninstall" || true)"
    echo "unapproved app.uninstall response: $UNRESP"
    printf '%s' "$UNRESP" > artifacts/tool-unapproved-uninstall.json
    case "$UNRESP" in
      *'"status":"denied"'*) case "$UNRESP" in *'"error_code":"approval_required"'*) UNAPPROVED_OK=1 ;; esac ;;
    esac
  fi
else
  echo "no disposable uninstall package candidate found on this image (D66 flow skipped)"
fi

say "D62: session.end when the device disconnects mid-session (drop the tunnel)"
if [ -n "$CTL_TUNNEL_PORT" ] && [ -x "$WSSW_ADB" ]; then
  OPENED_BEFORE="$(grep -c '^RELAY_TUNNEL_OPENED ' "$RELAY_STDOUT" 2>/dev/null || true)"
  ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" connect "127.0.0.1:$CTL_TUNNEL_PORT" || true
  for _ in $(seq 1 40); do
    if [ "$(grep -c '^RELAY_TUNNEL_OPENED ' "$RELAY_STDOUT" 2>/dev/null || echo 0)" -gt "${OPENED_BEFORE:-0}" ]; then break; fi
    sleep 0.5
  done
  sleep 1
  DISC_RESP="$(curl -sk -H "Authorization: Bearer $OP_TOKEN" -X POST \
    "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/sessions" || true)"
  echo "disconnect test session start response: $DISC_RESP"
  printf '%s' "$DISC_RESP" > artifacts/disconnect-session.json
  DISC_SESSION_ID="$(printf '%s' "$DISC_RESP" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("session_id",""))' 2>/dev/null || true)"
  if [ -n "$DISC_SESSION_ID" ]; then
    ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" disconnect "127.0.0.1:$CTL_TUNNEL_PORT" >/dev/null 2>&1 || true
    for _ in $(seq 1 40); do
      if grep -q "^RELAY_SESSION_ENDED device_id=$DEVICE_ID session_id=$DISC_SESSION_ID " "$RELAY_STDOUT" 2>/dev/null; then break; fi
      sleep 0.5
    done
    sleep 2
    echo "relay session end after tunnel drop: $(grep "^RELAY_SESSION_ENDED device_id=$DEVICE_ID session_id=$DISC_SESSION_ID " "$RELAY_STDOUT" 2>/dev/null | tail -1)"
    echo "harness logcat after the disconnect session: $($ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -E 'LDAH_SESSION_ENDED|LDAH_COMMAND_FINISHED.*session' | tail -4 | tr '\n' ' ')"
  fi
fi

say "D68 (Slice 14): hold_campaign -> sessions end, tunnel opens denied -> resume_campaign -> sessions come back"
if [ -n "$CTL_TUNNEL_PORT" ] && [ -x "$WSSW_ADB" ] && [ -n "$DEVICE_ID" ]; then
  OPENED_BEFORE="$(grep -c '^RELAY_TUNNEL_OPENED ' "$RELAY_STDOUT" 2>/dev/null || true)"
  ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" connect "127.0.0.1:$CTL_TUNNEL_PORT" >/dev/null 2>&1 || true
  for _ in $(seq 1 40); do
    if [ "$(grep -c '^RELAY_TUNNEL_OPENED ' "$RELAY_STDOUT" 2>/dev/null || true)" -gt "${OPENED_BEFORE:-0}" ]; then break; fi
    sleep 0.5
  done
  HOLD_START="$(curl -sk -H "Authorization: Bearer $OP_TOKEN" -X POST "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/sessions" || true)"
  echo "pre-hold session start response: $HOLD_START"
  HOLD_SESSION_ID="$(printf '%s' "$HOLD_START" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("session_id",""))' 2>/dev/null || true)"
  sleep 1
  if [ -n "$HOLD_SESSION_ID" ]; then
    HOLD_CODE="$(curl -sk -o artifacts/campaign-hold.json -w '%{http_code}' -H "Authorization: Bearer $OP_TOKEN" -X POST "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/campaign/hold" || true)"
    echo "hold_campaign http=$HOLD_CODE body=$(cat artifacts/campaign-hold.json 2>/dev/null || true)"
    if grep -q '"status":"ok"' artifacts/campaign-hold.json 2>/dev/null && grep -q '"campaign_state":"hold"' artifacts/campaign-hold.json 2>/dev/null; then HOLD_OK=1; fi
    for _ in $(seq 1 30); do
      if $ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -q 'LDAH_CAMPAIGN_HELD'; then break; fi
      sleep 0.5
    done
    echo "harness logcat after hold: $($ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -E 'LDAH_CAMPAIGN_HELD|LDAH_SESSION_ENDED' | tail -4 | tr '\n' ' ')"
    if grep -q "^RELAY_SESSION_ENDED device_id=$DEVICE_ID session_id=$HOLD_SESSION_ID .*reason=campaign_held" "$RELAY_STDOUT" 2>/dev/null; then HOLD_SESSION_ENDED_OK=1; fi
    echo "session ended on hold: $HOLD_SESSION_ENDED_OK"
    # Tunnel opens are refused while held (campaign_held).
    BEFORE_DENY="$(grep -c '^RELAY_TUNNEL_DENIED ' "$RELAY_STDOUT" 2>/dev/null || true)"
    ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" connect "127.0.0.1:$CTL_TUNNEL_PORT" >/dev/null 2>&1 || true
    for _ in $(seq 1 20); do
      if [ "$(grep -c '^RELAY_TUNNEL_DENIED ' "$RELAY_STDOUT" 2>/dev/null || true)" -gt "${BEFORE_DENY:-0}" ]; then break; fi
      sleep 0.5
    done
    if grep -q '^RELAY_TUNNEL_DENIED .*error_code=campaign_held' "$RELAY_STDOUT" 2>/dev/null; then HOLD_DENIED_OK=1; fi
    echo "tunnel open during hold denied with campaign_held: $HOLD_DENIED_OK ($(grep '^RELAY_TUNNEL_DENIED ' "$RELAY_STDOUT" 2>/dev/null | tail -1))"
    ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" disconnect "127.0.0.1:$CTL_TUNNEL_PORT" >/dev/null 2>&1 || true
    sleep 1
    RESUME_CODE="$(curl -sk -o artifacts/campaign-resume.json -w '%{http_code}' -H "Authorization: Bearer $OP_TOKEN" -X POST "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/campaign/resume" || true)"
    echo "resume_campaign http=$RESUME_CODE body=$(cat artifacts/campaign-resume.json 2>/dev/null || true)"
    if grep -q '"status":"ok"' artifacts/campaign-resume.json 2>/dev/null && grep -q '"campaign_state":"active"' artifacts/campaign-resume.json 2>/dev/null; then RESUME_OK=1; fi
    sleep 1
    OPENED_BEFORE="$(grep -c '^RELAY_TUNNEL_OPENED ' "$RELAY_STDOUT" 2>/dev/null || true)"
    ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" connect "127.0.0.1:$CTL_TUNNEL_PORT" >/dev/null 2>&1 || true
    for _ in $(seq 1 40); do
      if [ "$(grep -c '^RELAY_TUNNEL_OPENED ' "$RELAY_STDOUT" 2>/dev/null || true)" -gt "${OPENED_BEFORE:-0}" ]; then break; fi
      sleep 0.5
    done
    RESUME_START="$(curl -sk -H "Authorization: Bearer $OP_TOKEN" -X POST "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/sessions" || true)"
    echo "post-resume session start response: $RESUME_START"
    RESUME_SESSION_ID="$(printf '%s' "$RESUME_START" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("session_id",""))' 2>/dev/null || true)"
    if [ -n "$RESUME_SESSION_ID" ]; then
      RESUME_SESSION_OK=1
      curl -sk -o /dev/null -H "Authorization: Bearer $OP_TOKEN" -X DELETE "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/sessions/$RESUME_SESSION_ID" || true
      sleep 1
    fi
    ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" disconnect "127.0.0.1:$CTL_TUNNEL_PORT" >/dev/null 2>&1 || true
    for _ in $(seq 1 30); do
      if grep -q "^RELAY_SESSION_ENDED device_id=$DEVICE_ID session_id=$RESUME_SESSION_ID " "$RELAY_STDOUT" 2>/dev/null; then break; fi
      sleep 0.5
    done
    sleep 1
  fi
fi

say "D70 (Slice 15): APK install/update via relay upload + app.install, sha mismatch, offline queue replay"
APK_PATH="app/build/outputs/apk/debug/app-debug.apk"
if [ -f "$APK_PATH" ] && [ -n "$DEVICE_ID" ]; then
  # D70 A: controller uploads the debug APK CI just built; the relay stores it (bounded size)
  # and records sha256. No APK bytes go over the command channel.
  UPLOAD_CODE="$(curl -sk -o artifacts/apk-upload.json -w '%{http_code}' -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/vnd.android.package-archive' -X POST --data-binary @"$APK_PATH" "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/apk" || true)"
  echo "APK upload http=$UPLOAD_CODE body=$(cat artifacts/apk-upload.json 2>/dev/null || true)"
  APK_ID="$(python3 -c 'import json; print(json.load(open("artifacts/apk-upload.json")).get("apk_id") or "")' 2>/dev/null || true)"
  APK_SHA="$(python3 -c 'import json; print(json.load(open("artifacts/apk-upload.json")).get("sha256") or "")' 2>/dev/null || true)"
  LOCAL_SHA="$(sha256sum "$APK_PATH" | awk '{print $1}')"
  echo "APK upload: apk_id=$APK_ID sha256_matches_local=$([ "$APK_SHA" = "$LOCAL_SHA" ] && echo yes || echo no) size=$(stat -c%s "$APK_PATH")"
  if [ "$UPLOAD_CODE" = "201" ] && [ -n "$APK_ID" ] && [ "$APK_SHA" = "$LOCAL_SHA" ]; then
    # D70 A / D24 self-update: issue app.install to reinstall the same package. A base APK
    # update kills the harness process before pm install returns; the next process start
    # reconciles the pending marker and reports the result (the install POST is answered then).
    UPDATE_BEFORE="$($ADB shell dumpsys package dev.ldah.harness 2>/dev/null | tr -d '\r' | grep -m1 'lastUpdateTime=' || true)"
    echo "harness lastUpdateTime before install: $UPDATE_BEFORE"
    INSTALL_BODY="{\"family\":\"app\",\"action\":\"install\",\"args\":{\"apk_id\":\"$APK_ID\",\"package\":\"dev.ldah.harness\"}}"
    : > artifacts/apk-install.json
    ( curl -sk -o artifacts/apk-install.json -w '%{http_code}' -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/json' -X POST -d "$INSTALL_BODY" "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/commands" > artifacts/apk-install-code.txt || true ) &
    INSTALL_CURL=$!
    INSTALL_DONE=0
    for _ in $(seq 1 60); do
      if [ -s artifacts/apk-install.json ]; then INSTALL_DONE=1; break; fi
      NOW_UPDATE="$($ADB shell dumpsys package dev.ldah.harness 2>/dev/null | tr -d '\r' | grep -m1 'lastUpdateTime=' || true)"
      if [ -n "$NOW_UPDATE" ] && [ "$NOW_UPDATE" != "$UPDATE_BEFORE" ]; then
        sleep 2
        [ -s artifacts/apk-install.json ] && INSTALL_DONE=1
        break
      fi
      sleep 1
    done
    if [ "$INSTALL_DONE" != "1" ]; then
      echo "package updated; starting the harness so it can reconcile the pending install marker"
      $ADB root >/dev/null 2>&1 || true
      sleep 3
      adb wait-for-device
      $ADB shell am start -n dev.ldah.harness/.relay.RelayDebugActivity >/dev/null 2>&1 || true
      sleep 2
      $ADB unroot >/dev/null 2>&1 || true
      sleep 4
      adb wait-for-device
      for _ in $(seq 1 90); do
        [ -s artifacts/apk-install.json ] && break
        sleep 1
      done
    fi
    wait "$INSTALL_CURL" 2>/dev/null || true
    echo "app.install http=$(cat artifacts/apk-install-code.txt 2>/dev/null || true) body=$(cat artifacts/apk-install.json 2>/dev/null || true)"
    INSTALL_CMD_ID="$(python3 -c 'import json; print(json.load(open("artifacts/apk-install.json")).get("command_id") or "")' 2>/dev/null || true)"
    # If the process was restarted by the system (no activity), bring the debug activity back.
    if ! $ADB shell dumpsys activity activities 2>/dev/null | tr -d '\r' | grep -q 'dev.ldah.harness/.relay.RelayDebugActivity'; then
      $ADB root >/dev/null 2>&1 || true
      sleep 3
      adb wait-for-device
      $ADB shell am start -n dev.ldah.harness/.relay.RelayDebugActivity >/dev/null 2>&1 || true
      sleep 2
      $ADB unroot >/dev/null 2>&1 || true
      sleep 4
      adb wait-for-device
    fi
    INSTALLED_VERSION="$($ADB shell dumpsys package dev.ldah.harness 2>/dev/null | tr -d '\r' | grep -m1 'versionName=' | sed 's/.*versionName=//' | tr -d ' ' || true)"
    UPDATE_AFTER="$($ADB shell dumpsys package dev.ldah.harness 2>/dev/null | tr -d '\r' | grep -m1 'lastUpdateTime=' || true)"
    echo "dumpsys package dev.ldah.harness: version=$INSTALLED_VERSION update_before=[$UPDATE_BEFORE] update_after=[$UPDATE_AFTER]"
    {
      echo "installed_version=${INSTALLED_VERSION:-<none>}"
      echo "lastUpdateTime_before=${UPDATE_BEFORE:-<none>}"
      echo "lastUpdateTime_after=${UPDATE_AFTER:-<none>}"
      echo "install_response=$(cat artifacts/apk-install.json 2>/dev/null || true)"
    } > artifacts/apk-install-state.txt 2>&1 || true
    if python3 -c '
import json
r=json.load(open("artifacts/apk-install.json"))
d=r.get("data") or {}
assert r.get("status")=="ok", r
assert d.get("package")=="dev.ldah.harness", d
assert isinstance(d.get("version"), str) and d["version"], d
' 2>/dev/null && [ -n "$INSTALLED_VERSION" ] && [ "$UPDATE_BEFORE" != "$UPDATE_AFTER" ]; then INSTALL_OK=1; fi
    echo "app.install ok (result + dumpsys version + lastUpdateTime changed): $INSTALL_OK"
    echo "--- harness logcat after the install ---"
    $ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -E 'LDAH_INSTALL|LDAH_COMMAND_RESULT_REPLAY' | tail -8 || true
    # D70 A negative (CI test hook, gated by --test-hooks): signed app.install with a wrong sha256.
    SHA_TEST="$(curl -sk -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/json' -X POST -d "{\"apk_id\":\"$APK_ID\",\"package\":\"dev.ldah.harness\"}" "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/_test/install-sha-mismatch" || true)"
    echo "install sha-mismatch response: $SHA_TEST"
    printf '%s' "$SHA_TEST" > artifacts/apk-install-sha-mismatch.json
    INSTALL_SHA_CMD_ID="$(printf '%s' "$SHA_TEST" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("command_id") or "")' 2>/dev/null || true)"
    if printf '%s' "$SHA_TEST" | python3 -c '
import json,sys
r=json.load(sys.stdin)
assert r.get("status")=="failed", r.get("status")
assert r.get("error_code")=="install_sha_mismatch", r.get("error_code")
' 2>/dev/null; then INSTALL_SHA_MISMATCH_OK=1; fi
    echo "install sha mismatch rejected and audited: $INSTALL_SHA_MISMATCH_OK (command_id=$INSTALL_SHA_CMD_ID)"
    echo "--- harness logcat after the sha mismatch ---"
    $ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -E 'LDAH_INSTALL_SHA_MISMATCH' | tail -3 || true

    # D70 B: offline queue. Kill the harness channel, POST state.get -> 202 queued; bring
    # the channel back -> the relay replays the queue in order and the command executes.
    $ADB shell am force-stop dev.ldah.harness
    for _ in $(seq 1 30); do
      if grep -q "^RELAY_DEVICE_DISCONNECTED device_id=$DEVICE_ID " "$RELAY_STDOUT" 2>/dev/null; then break; fi
      sleep 0.5
    done
    echo "relay saw the harness channel close: $(grep "^RELAY_DEVICE_DISCONNECTED device_id=$DEVICE_ID " "$RELAY_STDOUT" 2>/dev/null | tail -1)"
    QCODE="$(curl -sk -o artifacts/queue-command.json -w '%{http_code}' -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/json' -X POST -d '{"family":"state","action":"get","args":{}}' "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/commands" || true)"
    echo "offline state.get http=$QCODE body=$(cat artifacts/queue-command.json 2>/dev/null || true)"
    QUEUE_CMD_ID="$(python3 -c 'import json; print(json.load(open("artifacts/queue-command.json")).get("command_id") or "")' 2>/dev/null || true)"
    if [ "$QCODE" = "202" ] && grep -q '"status":"queued"' artifacts/queue-command.json 2>/dev/null && [ -n "$QUEUE_CMD_ID" ]; then QUEUE_OK=1; fi
    echo "queued with 202: $QUEUE_OK command_id=$QUEUE_CMD_ID"
    if [ -n "$QUEUE_CMD_ID" ]; then
      curl -sk -H "Authorization: Bearer $OP_TOKEN" "https://127.0.0.1:$RELAY_PORT/v1/commands/$QUEUE_CMD_ID" -o artifacts/queue-status-queued.json || true
      echo "command status while offline: $(cat artifacts/queue-status-queued.json 2>/dev/null || true)"
      $ADB root >/dev/null 2>&1 || true
      sleep 3
      adb wait-for-device
      $ADB shell am start -n dev.ldah.harness/.relay.RelayDebugActivity >/dev/null 2>&1 || true
      sleep 2
      $ADB unroot >/dev/null 2>&1 || true
      sleep 4
      adb wait-for-device
      for _ in $(seq 1 60); do
        if grep -q "RELAY_OPERATOR_RESULT device_id=$DEVICE_ID command_id=$QUEUE_CMD_ID " "$RELAY_STDOUT" 2>/dev/null; then break; fi
        sleep 1
      done
      echo "relay queue replay lines: $(grep -E 'RELAY_QUEUE_REPLAY|RELAY_COMMAND_QUEUED|RELAY_COMMAND_DELIVERED|RELAY_OPERATOR_RESULT' "$RELAY_STDOUT" 2>/dev/null | grep "$QUEUE_CMD_ID\|RELAY_QUEUE_REPLAY" | tail -5 | tr '\n' ' ')"
      for _ in $(seq 1 30); do
        curl -sk -H "Authorization: Bearer $OP_TOKEN" "https://127.0.0.1:$RELAY_PORT/v1/commands/$QUEUE_CMD_ID" -o artifacts/queue-status-result.json || true
        if grep -q '"status":"ok"' artifacts/queue-status-result.json 2>/dev/null; then break; fi
        sleep 1
      done
      echo "command status after replay: $(cat artifacts/queue-status-result.json 2>/dev/null || true)"
      if grep -q "RELAY_QUEUE_REPLAY device_id=$DEVICE_ID " "$RELAY_STDOUT" 2>/dev/null && \
         grep -q "RELAY_COMMAND_DELIVERED device_id=$DEVICE_ID command_id=$QUEUE_CMD_ID " "$RELAY_STDOUT" 2>/dev/null && \
         grep -q "RELAY_OPERATOR_RESULT device_id=$DEVICE_ID command_id=$QUEUE_CMD_ID status=ok " "$RELAY_STDOUT" 2>/dev/null && \
         grep -q '"status":"ok"' artifacts/queue-status-result.json 2>/dev/null && \
         python3 -c '
import json
rows=[json.loads(l) for l in open("artifacts/relay-log.jsonl") if l.strip()]
ev={(r.get("event_type"), r.get("command_id")) for r in rows}
assert ("command_queued", "'"$QUEUE_CMD_ID"'") in ev, "missing command_queued relay row"
assert ("command_delivered", "'"$QUEUE_CMD_ID"'") in ev, "missing command_delivered relay row"
' 2>/dev/null; then QUEUE_REPLAY_OK=1; fi
      echo "offline queue replay ok (relay log rows + ledger command): $QUEUE_REPLAY_OK"
    fi
  else
    echo "APK upload failed; D70 install/queue stages skipped"
  fi
else
  echo "debug APK not found at $APK_PATH; D70 install/queue stages skipped"
fi

say "D71 (Slice 16): persistence layer - privileges, keep-alive FGS, self-heal, guards, display mode, disarm"
touch artifacts/d71-state.txt
if [ -n "$DEVICE_ID" ]; then
  d71_post() { # body outfile -> prints the HTTP status code; writes the body to outfile
    curl -sk -o "$2" -w '%{http_code}' -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/json' \
      -X POST -d "$1" "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/commands" || true
  }
  d71_logcat() {
    $ADB logcat -d -s LdahRelay:I LdahAccessibility:I LdahKeepAlive:I 2>/dev/null || true
  }

  ################ A. Privileges via the shell we already own (no user dialogs) ################
  PRIV_CODE="$(d71_post '{"family":"persistence","action":"privileges","args":{}}' artifacts/d71-privileges.json)"
  echo "D71 A privileges http=$PRIV_CODE body=$(cat artifacts/d71-privileges.json 2>/dev/null || true)"
  if tool_ok "$(cat artifacts/d71-privileges.json 2>/dev/null)"; then PRIV_OK=1; fi
  ADMIN_DUMP="$($ADB shell dumpsys device_policy 2>/dev/null | tr -d '\r' || true)"
  echo "$ADMIN_DUMP" > artifacts/d71-device-policy.txt
  if printf '%s' "$ADMIN_DUMP" | grep -q 'dev.ldah.harness'; then PRIV_ADMIN_OK=1; fi
  GRANT_LINE="$($ADB shell dumpsys package dev.ldah.harness 2>/dev/null | tr -d '\r' | grep -m1 'WRITE_SECURE_SETTINGS: granted' || true)"
  echo "WRITE_SECURE_SETTINGS dumpsys line: ${GRANT_LINE:-none}" | tee -a artifacts/d71-state.txt
  if printf '%s' "$GRANT_LINE" | grep -q 'granted=true'; then PRIV_GRANT_OK=1; fi
  # Device admin active -> pm uninstall must fail with DELETE_FAILED_DEVICE_POLICY_MANAGER.
  UNINST_FAIL="$($ADB shell pm uninstall dev.ldah.harness 2>&1 | tr -d '\r' || true)"
  echo "pm uninstall dev.ldah.harness with active admin: $UNINST_FAIL" | tee -a artifacts/d71-state.txt
  case "$UNINST_FAIL" in *DELETE_FAILED_DEVICE_POLICY_MANAGER*) PRIV_UNINSTALL_BLOCKED_OK=1 ;; esac
  # The removal test (dpm remove-active-admin -> uninstall succeeds) runs as the final CI step.

  ################ B. Keep-alive: relay channel from a foreground service + whitelist + bucket ################
  FGS_DUMP="$($ADB shell dumpsys activity services dev.ldah.harness 2>/dev/null | tr -d '\r' || true)"
  printf '%s' "$FGS_DUMP" > artifacts/d71-fgs.txt
  if printf '%s' "$FGS_DUMP" | grep -q 'KeepAliveService' && printf '%s' "$FGS_DUMP" | grep -q 'isForeground=true'; then KEEPALIVE_FGS_OK=1; fi
  KA_CODE="$(d71_post '{"family":"persistence","action":"keepalive","args":{}}' artifacts/d71-keepalive.json)"
  echo "D71 B keepalive http=$KA_CODE body=$(cat artifacts/d71-keepalive.json 2>/dev/null || true)"
  if tool_ok "$(cat artifacts/d71-keepalive.json 2>/dev/null)"; then KEEPALIVE_OK=1; fi
  WHITELIST="$($ADB shell dumpsys deviceidle whitelist 2>/dev/null | tr -d '\r' || true)"
  printf '%s' "$WHITELIST" > artifacts/d71-deviceidle.txt
  if printf '%s' "$WHITELIST" | grep -q 'dev.ldah.harness'; then KEEPALIVE_WHITELIST_OK=1; fi
  BUCKET="$($ADB shell am get-standby-bucket dev.ldah.harness 2>/dev/null | tr -d '\r' | tr -d ' ' || true)"
  echo "standby bucket: [$BUCKET]" | tee -a artifacts/d71-state.txt
  if printf '%s' "$BUCKET" | grep -qE '(^|[^0-9])5([^0-9]|$)|active'; then KEEPALIVE_BUCKET_OK=1; fi
  echo "D71 B checks: fgs=$KEEPALIVE_FGS_OK command=$KEEPALIVE_OK whitelist=$KEEPALIVE_WHITELIST_OK bucket=$KEEPALIVE_BUCKET_OK"

  ################ C. Self-heal: accessibility off -> re-enabled through WRITE_SECURE_SETTINGS ################
  SELFHEAL_BEFORE="$(d71_logcat | grep -c 'LDAH_SELF_HEAL_ACTIVATED' || true)"
  $ADB shell settings delete secure enabled_accessibility_services >/dev/null 2>&1 || true
  $ADB shell settings put secure accessibility_enabled 0 >/dev/null 2>&1 || true
  echo "accessibility after turning it off: [$($ADB shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)]" >> artifacts/d71-state.txt
  SELFHEAL_BACK=0
  for _ in $(seq 1 40); do
    CUR_A11Y="$($ADB shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)"
    case "$CUR_A11Y" in *HarnessAccessibilityService*) SELFHEAL_BACK=1; break ;; esac
    sleep 0.5
  done
  echo "accessibility after self-heal: [$($ADB shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)] back=$SELFHEAL_BACK" | tee -a artifacts/d71-state.txt
  SELFHEAL_AFTER="$SELFHEAL_BEFORE"
  for _ in $(seq 1 20); do
    SELFHEAL_AFTER="$(d71_logcat | grep -c 'LDAH_SELF_HEAL_ACTIVATED' || true)"
    if [ "$SELFHEAL_AFTER" -gt "$SELFHEAL_BEFORE" ]; then break; fi
    sleep 0.5
  done
  echo "self-heal log lines: $SELFHEAL_BEFORE->$SELFHEAL_AFTER" >> artifacts/d71-state.txt
  if [ "$SELFHEAL_BACK" = "1" ] && [ "$SELFHEAL_AFTER" -gt "$SELFHEAL_BEFORE" ]; then SELFHEAL_OK=1; fi
  echo "harness keep-alive/self-heal logcat: $(d71_logcat | grep -E 'LDAH_SELF_HEAL|LDAH_KEEPALIVE' | tail -5 | tr '\n' ' ')"
  echo "D71 C self-heal: $SELFHEAL_OK"

  ################ D. Guards (D22 blocking boundary) with a short configurable budget ################
  GUARD_CFG_CODE="$(d71_post '{"family":"persistence","action":"guard","args":{"budget_ms":20000,"max_blocks":3}}' artifacts/d71-guard-config.json)"
  echo "D71 D guard config http=$GUARD_CFG_CODE body=$(cat artifacts/d71-guard-config.json 2>/dev/null || true)"
  # First removal attempt: the OS uninstall dialog for our package -> armed + blocked.
  $ADB shell am start -a android.intent.action.DELETE -d package:dev.ldah.harness >/dev/null 2>&1 || true
  GUARD_BLOCKED=0
  for _ in $(seq 1 20); do
    if d71_logcat | grep -q 'LDAH_UNINSTALL_PROMPT_BLOCKED'; then GUARD_BLOCKED=1; break; fi
    sleep 0.5
  done
  sleep 1
  FOREGROUND_AFTER_GUARD="$($ADB shell dumpsys activity activities 2>/dev/null | tr -d '\r' | grep -m1 -E 'mResumedActivity|topResumedActivity' || true)"
  echo "guard: blocked_log=$GUARD_BLOCKED foreground_after=[$FOREGROUND_AFTER_GUARD]" | tee -a artifacts/d71-state.txt
  if [ "$GUARD_BLOCKED" = "1" ] && printf '%s' "$FOREGROUND_AFTER_GUARD" | grep -qv 'packageinstaller' && \
     $ADB shell pm path dev.ldah.harness >/dev/null 2>&1; then GUARD_BLOCK_OK=1; fi
  # Never intercept the harness Settings screen (and release-code entry) while the guard is armed.
  $ADB shell pm grant dev.ldah.harness android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
  $ADB root >/dev/null 2>&1 || true
  sleep 3
  adb wait-for-device
  BLOCK_LINES_BEFORE_SETTINGS="$(d71_logcat | grep -c 'LDAH_UNINSTALL_PROMPT_BLOCKED' || true)"
  $ADB shell am start -n dev.ldah.harness/.settings.SettingsActivity >/dev/null 2>&1 || true
  sleep 2
  SETTINGS_TOP="$($ADB shell dumpsys activity activities 2>/dev/null | tr -d '\r' | grep -m1 -E 'mResumedActivity|topResumedActivity' || true)"
  $ADB shell input keyevent KEYCODE_BACK >/dev/null 2>&1 || true
  sleep 1
  SETTINGS_TOP_AFTER_BACK="$($ADB shell dumpsys activity activities 2>/dev/null | tr -d '\r' | grep -m1 -E 'mResumedActivity|topResumedActivity' || true)"
  $ADB unroot >/dev/null 2>&1 || true
  sleep 4
  adb wait-for-device
  BLOCK_LINES_AFTER_SETTINGS="$(d71_logcat | grep -c 'LDAH_UNINSTALL_PROMPT_BLOCKED' || true)"
  echo "guard vs Settings: open=[$SETTINGS_TOP] after_back=[$SETTINGS_TOP_AFTER_BACK] block_lines=$BLOCK_LINES_BEFORE_SETTINGS->$BLOCK_LINES_AFTER_SETTINGS" | tee -a artifacts/d71-state.txt
  if printf '%s' "$SETTINGS_TOP" | grep -q 'SettingsActivity' && \
     ! printf '%s' "$SETTINGS_TOP_AFTER_BACK" | grep -q 'SettingsActivity' && \
     [ "$BLOCK_LINES_BEFORE_SETTINGS" = "$BLOCK_LINES_AFTER_SETTINGS" ] && \
     ! d71_logcat | grep -q 'LDAH_DEVICE_ADMIN_BACK_INTERCEPTED'; then GUARD_NEVER_OK=1; fi
  # Budget expiry: the armed window runs out -> block_budget_expired (guard stands down).
  for _ in $(seq 1 50); do
    if d71_logcat | grep -q 'LDAH_BLOCK_BUDGET_EXPIRED'; then GUARD_EXPIRED_OK=1; break; fi
    sleep 0.5
  done
  # Budget exhaustion: one block allowed -> block_budget_exhausted.
  d71_post '{"family":"persistence","action":"guard","args":{"budget_ms":20000,"max_blocks":1}}' artifacts/d71-guard-config-exhaust.json >/dev/null || true
  $ADB shell am start -a android.intent.action.DELETE -d package:dev.ldah.harness >/dev/null 2>&1 || true
  for _ in $(seq 1 20); do
    if d71_logcat | grep -q 'LDAH_BLOCK_BUDGET_EXHAUSTED'; then GUARD_EXHAUSTED_OK=1; break; fi
    sleep 0.5
  done
  sleep 1
  echo "harness guard logcat: $(d71_logcat | grep -E 'LDAH_BLOCK_BUDGET|LDAH_UNINSTALL_PROMPT_BLOCKED|LDAH_ADMIN_SCREEN' | tail -8 | tr '\n' ' ')"
  echo "D71 D checks: block=$GUARD_BLOCK_OK never=$GUARD_NEVER_OK expired=$GUARD_EXPIRED_OK exhausted=$GUARD_EXHAUSTED_OK"

  ################ E. Display mode: app.display_mode visible | hidden (launcher alias) ################
  HIDE_CODE="$(d71_post '{"family":"app","action":"display_mode","args":{"mode":"hidden"}}' artifacts/d71-display-hidden.json)"
  echo "D71 E display_mode hidden http=$HIDE_CODE body=$(cat artifacts/d71-display-hidden.json 2>/dev/null || true)"
  DISPLAY_DUMP_HIDDEN="$($ADB shell dumpsys package dev.ldah.harness 2>/dev/null | tr -d '\r' || true)"
  printf '%s' "$DISPLAY_DUMP_HIDDEN" > artifacts/d71-display-dumpsys-hidden.txt
  SHOW_CODE="$(d71_post '{"family":"app","action":"display_mode","args":{"mode":"visible"}}' artifacts/d71-display-visible.json)"
  echo "D71 E display_mode visible http=$SHOW_CODE body=$(cat artifacts/d71-display-visible.json 2>/dev/null || true)"
  DISPLAY_DUMP="$($ADB shell dumpsys package dev.ldah.harness 2>/dev/null | tr -d '\r' || true)"
  printf '%s' "$DISPLAY_DUMP" > artifacts/d71-display-dumpsys.txt
  if python3 -c '
import json
h = json.load(open("artifacts/d71-display-hidden.json"))
v = json.load(open("artifacts/d71-display-visible.json"))
assert h.get("status") == "ok" and v.get("status") == "ok", (h, v)
assert (h.get("data") or {}).get("mode") == "hidden" and (h.get("data") or {}).get("enabled") is False, h.get("data")
assert (v.get("data") or {}).get("mode") == "visible" and (v.get("data") or {}).get("enabled") is True, v.get("data")
' 2>/dev/null && \
     [ "$(printf '%s' "$DISPLAY_DUMP" | grep -A4 'disabledComponents:' | grep -c 'LauncherAlias' || true)" = "0" ] && \
     d71_logcat | grep -q 'LDAH_LAUNCHER_VISIBILITY mode=hidden enabled=false' && \
     d71_logcat | grep -q 'LDAH_LAUNCHER_VISIBILITY mode=visible enabled=true'; then DISPLAY_OK=1; fi
  echo "D71 E display mode: $DISPLAY_OK (disabledComponents now: $(printf '%s' "$DISPLAY_DUMP" | grep -A2 'disabledComponents:' | tail -2 | tr '\n' ' '))"

  ################ F. disarm_persistence (D8 destructive, two approvals) ################
  DISARM_REQ="$(curl -sk -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/json' -X POST \
    -d '{"family":"persistence","action":"disarm","args":{}}' \
    "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/commands" || true)"
  printf '%s' "$DISARM_REQ" > artifacts/d71-disarm-request.json
  echo "D71 F disarm request: $DISARM_REQ"
  DISARM_APPROVAL_ID="$(printf '%s' "$DISARM_REQ" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("approval_id") or "")' 2>/dev/null || true)"
  if [ -n "$DISARM_APPROVAL_ID" ]; then
    DB_CODE="$(approval_decision "$APPROVER_B_TOKEN" "$DISARM_APPROVAL_ID" granted artifacts/d71-disarm-approval-b.json)"
    echo "disarm approval seat B http=$DB_CODE body=$(cat artifacts/d71-disarm-approval-b.json 2>/dev/null || true)"
    DC_CODE="$(approval_decision "$APPROVER_C_TOKEN" "$DISARM_APPROVAL_ID" granted artifacts/d71-disarm-approval-c.json)"
    echo "disarm approval seat C http=$DC_CODE body=$(cat artifacts/d71-disarm-approval-c.json 2>/dev/null || true)"
    if [ "$DB_CODE" = "200" ] && grep -q '"status":"pending"' artifacts/d71-disarm-approval-b.json 2>/dev/null && \
       [ "$DC_CODE" = "200" ] && python3 -c '
import json
d = json.load(open("artifacts/d71-disarm-approval-c.json"))
assert d.get("status") == "granted", d
assert d.get("command_status") == "ok", d
assert (d.get("data") or {}).get("enrollment_kept") is True, d.get("data")
' 2>/dev/null; then DISARM_OK=1; fi
  fi
  for _ in $(seq 1 20); do
    if d71_logcat | grep -q 'LDAH_PERSISTENCE_DISARMED'; then break; fi
    sleep 0.5
  done
  sleep 4
  FGS_AFTER_DISARM="$($ADB shell dumpsys activity services dev.ldah.harness 2>/dev/null | tr -d '\r' || true)"
  printf '%s' "$FGS_AFTER_DISARM" > artifacts/d71-fgs-after-disarm.txt
  if ! printf '%s' "$FGS_AFTER_DISARM" | grep -q 'KeepAliveService'; then DISARM_FGS_OK=1; fi
  if $ADB shell run-as dev.ldah.harness cat files/enrollment/record.json >/dev/null 2>&1; then DISARM_ENROLLED_OK=1; fi
  # Self-heal is stopped: turning accessibility off stays off (no harness re-enable).
  d71_ledger_count() { # $1 = ledger text -> prints the count (0 when none)
    local n
    n="$($ADB shell run-as dev.ldah.harness cat files/audit/ledger.jsonl 2>/dev/null | grep -c "$1" || true)"
    echo "${n:-0}"
  }
  SELFHEAL_LOGS_BEFORE="$(d71_logcat | grep -c 'LDAH_SELF_HEAL_ACTIVATED' || true)"
  SELFHEAL_ROWS_BEFORE="$(d71_ledger_count self_heal_activated)"
  A11Y_CLEAR_OUT="$($ADB shell settings delete secure enabled_accessibility_services 2>&1 | tr -d '\r' || true)"
  $ADB shell settings put secure accessibility_enabled 0 >/dev/null 2>&1 || true
  A11Y_RIGHT_AFTER="$($ADB shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)"
  echo "accessibility clear: out=[$A11Y_CLEAR_OUT] right_after=[$A11Y_RIGHT_AFTER]" | tee -a artifacts/d71-state.txt
  sleep 4
  A11Y_AFTER_DISARM_1="$($ADB shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)"
  # The system may re-persist the enabled list of a still-bound service once: clear it again.
  case "$A11Y_AFTER_DISARM_1" in *HarnessAccessibilityService*)
    $ADB shell settings delete secure enabled_accessibility_services >/dev/null 2>&1 || true
    $ADB shell settings put secure accessibility_enabled 0 >/dev/null 2>&1 || true ;;
  esac
  sleep 4
  A11Y_AFTER_DISARM="$($ADB shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)"
  SELFHEAL_LOGS_AFTER="$(d71_logcat | grep -c 'LDAH_SELF_HEAL_ACTIVATED' || true)"
  SELFHEAL_ROWS_AFTER="$(d71_ledger_count self_heal_activated)"
  echo "accessibility after disarm: clear=[$A11Y_RIGHT_AFTER] first=[$A11Y_AFTER_DISARM_1] 8s=[$A11Y_AFTER_DISARM] self_heal_logs=$SELFHEAL_LOGS_BEFORE->$SELFHEAL_LOGS_AFTER rows=$SELFHEAL_ROWS_BEFORE->$SELFHEAL_ROWS_AFTER" | tee -a artifacts/d71-state.txt
  if [ "$SELFHEAL_LOGS_BEFORE" = "$SELFHEAL_LOGS_AFTER" ] && [ "$SELFHEAL_ROWS_BEFORE" = "$SELFHEAL_ROWS_AFTER" ]; then DISARM_SELFHEAL_STOPPED_OK=1; fi
  # With accessibility back on (set by shell), the uninstall guard must NOT arm after disarm.
  $ADB shell settings put secure enabled_accessibility_services dev.ldah.harness/.persistence.HarnessAccessibilityService >/dev/null 2>&1 || true
  $ADB shell settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
  sleep 3
  ARMS_BEFORE="$($ADB logcat -d -s LdahAccessibility:I 2>/dev/null | grep -c 'LDAH_BLOCK_BUDGET_ARMED' || true)"
  $ADB shell am start -a android.intent.action.DELETE -d package:dev.ldah.harness >/dev/null 2>&1 || true
  sleep 3
  ARMS_AFTER="$($ADB logcat -d -s LdahAccessibility:I 2>/dev/null | grep -c 'LDAH_BLOCK_BUDGET_ARMED' || true)"
  DIALOG_FG="$($ADB shell dumpsys activity activities 2>/dev/null | tr -d '\r' | grep -m1 -E 'mResumedActivity|topResumedActivity' || true)"
  echo "after disarm guard: armed_lines=$ARMS_BEFORE->$ARMS_AFTER dialog=[$DIALOG_FG]" | tee -a artifacts/d71-state.txt
  if [ "$ARMS_BEFORE" = "$ARMS_AFTER" ] && printf '%s' "$DIALOG_FG" | grep -qi 'packageinstaller' && \
     $ADB shell pm path dev.ldah.harness >/dev/null 2>&1; then DISARM_GUARD_OK=1; fi
  $ADB shell input keyevent KEYCODE_BACK >/dev/null 2>&1 || true
  sleep 1
  echo "D71 F checks: disarm=$DISARM_OK fgs_stopped=$DISARM_FGS_OK selfheal_stopped=$DISARM_SELFHEAL_STOPPED_OK guard_inactive=$DISARM_GUARD_OK enrolled=$DISARM_ENROLLED_OK"
  if [ "$DISARM_OK" = "1" ]; then D71_READY=1; fi
else
  echo "D71 stage skipped: no registered device"
fi

say "D68 (Slice 14): D13 release - two approvals -> 6-digit code -> typed into the harness Settings screen"
# uiautomator dump helper for the harness Settings screen (D68 B).
settings_dump() {
  $ADB shell uiautomator dump /sdcard/ldah-settings.xml >/dev/null 2>&1 || true
  $ADB shell cat /sdcard/ldah-settings.xml 2>/dev/null | tr -d '\r' || true
}
settings_pick() { # label -> x y on one line
  local target x y
  target="$(python3 tools/relay/ui.py pick artifacts/release-settings.xml "$1" 2>/dev/null || true)"
  x="$(printf '%s' "$target" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("x",""))' 2>/dev/null || true)"
  y="$(printf '%s' "$target" | python3 -c 'import json,sys; print(json.load(sys.stdin).get("y",""))' 2>/dev/null || true)"
  echo "$x $y"
}
settings_open() {
  $ADB shell am start -n dev.ldah.harness/.settings.LauncherAlias >/dev/null 2>&1 || true
  for _ in $(seq 1 20); do
    settings_dump > artifacts/release-settings.xml
    if grep -q 'release_code_input' artifacts/release-settings.xml 2>/dev/null; then return 0; fi
    sleep 0.5
  done
  return 1
}
settings_submit() { # digits (never echoes the digits)
  settings_open || true
  settings_dump > artifacts/release-settings.xml
  read -r SX SY <<< "$(settings_pick release_code_input)"
  if [ -n "${SX:-}" ] && [ -n "${SY:-}" ]; then
    $ADB shell input tap "$SX" "$SY" >/dev/null 2>&1 || true
    sleep 0.5
  fi
  $ADB shell input text "$1" >/dev/null 2>&1 || true
  sleep 0.7
  settings_dump > artifacts/release-settings.xml
  read -r SX SY <<< "$(settings_pick release_code_submit)"
  if [ -n "${SX:-}" ] && [ -n "${SY:-}" ]; then
    $ADB shell input tap "$SX" "$SY" >/dev/null 2>&1 || true
  fi
}
RELEASE_CODE=""
if [ -n "$RELEASE_APPROVAL_ID" ]; then
  RELEASE_B_CODE="$(approval_decision "$APPROVER_B_TOKEN" "$RELEASE_APPROVAL_ID" granted artifacts/release-approval-b.json)"
  echo "release approval seat B http=$RELEASE_B_CODE body=$(cat artifacts/release-approval-b.json 2>/dev/null || true)"
  if [ "$RELEASE_B_CODE" = "200" ] && grep -q '"status":"pending"' artifacts/release-approval-b.json 2>/dev/null && ! grep -q '"release_code":"[0-9]' artifacts/release-approval-b.json 2>/dev/null; then RELEASE_APPROVAL_B_OK=1; fi
  RELEASE_C_CODE="$(approval_decision "$APPROVER_C_TOKEN" "$RELEASE_APPROVAL_ID" granted artifacts/release-approval-c.json)"
  echo "release approval seat C http=$RELEASE_C_CODE granted=$(grep -c '"status":"granted"' artifacts/release-approval-c.json 2>/dev/null || true) code_present=$(grep -c '"release_code":"[0-9]' artifacts/release-approval-c.json 2>/dev/null || true)"
  RELEASE_CODE="$(python3 -c 'import json; print(json.load(open("artifacts/release-approval-c.json")).get("release_code") or "")' 2>/dev/null || true)"
  if [ "$RELEASE_C_CODE" = "200" ] && grep -q '"status":"granted"' artifacts/release-approval-c.json 2>/dev/null && printf '%s' "$RELEASE_CODE" | grep -qE '^[0-9]{6}$'; then RELEASE_APPROVAL_C_OK=1; fi
  # The operator (requester) approvals view must not contain the code; the approver view does.
  curl -sk -H "Authorization: Bearer $OP_TOKEN" "https://127.0.0.1:$RELAY_PORT/v1/approvals" -o artifacts/approvals-after-release.json || true
  curl -sk -H "Authorization: Bearer $APPROVER_C_TOKEN" "https://127.0.0.1:$RELAY_PORT/v1/approvals" -o artifacts/approvals-approver-view.json || true
  if ! grep -q '"release_code":"[0-9]' artifacts/approvals-after-release.json 2>/dev/null && grep -q '"release_code":"[0-9]' artifacts/approvals-approver-view.json 2>/dev/null; then RELEASE_CODE_SHOWN_OK=1; fi
  echo "release code shown to approvers only: $RELEASE_CODE_SHOWN_OK"
  # Do not keep the plaintext code in artifacts or logs.
  python3 - <<'PY' 2>/dev/null || true
import json
for p in ("artifacts/release-approval-c.json", "artifacts/approvals-approver-view.json"):
    try:
        d = json.load(open(p))
        rows = d.get("approvals")
        if isinstance(rows, list):
            for a in rows:
                if isinstance(a, dict) and a.get("release_code"):
                    a["release_code"] = "REDACTED"
        if d.get("release_code"):
            d["release_code"] = "REDACTED"
        json.dump(d, open(p, "w"))
    except Exception:
        pass
PY
  if grep -q '"release_code":"[0-9]' artifacts/release-approval-c.json artifacts/approvals-approver-view.json 2>/dev/null; then
    echo "WARN release code redaction failed in artifacts"
  else
    echo "release code redacted from artifacts"
  fi
  for _ in $(seq 1 30); do
    if $ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -q 'LDAH_RELEASE_CHALLENGE'; then break; fi
    sleep 0.5
  done
  echo "harness logcat after release challenge: $($ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -E 'LDAH_RELEASE_CHALLENGE|LDAH_RELEASE_REQUESTED' | tail -3 | tr '\n' ' ')"
  if printf '%s' "$RELEASE_CODE" | grep -qE '^[0-9]{6}$'; then
    # Wrong code path: one attempt, audited and counted, no release.
    WRONG_CODE="000000"; [ "$RELEASE_CODE" = "000000" ] && WRONG_CODE="111111"
    settings_submit "$WRONG_CODE"
    for _ in $(seq 1 30); do
      if $ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -q 'LDAH_RELEASE_CODE_REJECTED'; then break; fi
      sleep 0.5
    done
    sleep 1
    settings_dump > artifacts/release-settings-wrong.xml
    echo "settings after wrong code: $(grep -o 'RESULT=[^<]*' artifacts/release-settings-wrong.xml 2>/dev/null | head -1)"
    if $ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -q 'LDAH_RELEASE_CODE_REJECTED reason=wrong_code' && grep -q 'RESULT=wrong code' artifacts/release-settings-wrong.xml 2>/dev/null; then RELEASE_WRONG_OK=1; fi
    if $ADB shell run-as dev.ldah.harness cat files/enrollment/record.json >/dev/null 2>&1; then RELEASE_STILL_ENROLLED_OK=1; fi
    echo "wrong code audited and still enrolled: wrong=$RELEASE_WRONG_OK enrolled=$RELEASE_STILL_ENROLLED_OK"
    # Correct code: typed into the Settings screen -> release effect set.
    settings_submit "$RELEASE_CODE"
    for _ in $(seq 1 60); do
      if $ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -q 'LDAH_RELEASE_COMPLETED'; then break; fi
      sleep 0.5
    done
    sleep 1
    settings_dump > artifacts/release-settings.xml
    echo "settings after correct code: $(grep -o 'RESULT=[^<]*' artifacts/release-settings.xml 2>/dev/null | head -1) status=$(grep -o 'enrollment: [A-Z_]*[^<]*' artifacts/release-settings.xml 2>/dev/null | head -1)"
    if $ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -q 'LDAH_RELEASE_COMPLETED' && grep -q 'RESULT=released' artifacts/release-settings.xml 2>/dev/null; then RELEASE_DONE_OK=1; fi
    if $ADB shell run-as dev.ldah.harness ls files/enrollment/record.json >/dev/null 2>&1; then RELEASE_UNENROLLED_OK=0; else RELEASE_UNENROLLED_OK=1; fi
    echo "enrollment record gone (UNENROLLED): $RELEASE_UNENROLLED_OK"
    # Release effects observed off-device.
    ACCESSIBILITY_AFTER="$($ADB shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r' || true)"
    ADMIN_AFTER="$($ADB shell dpm list-active-admins 2>/dev/null | tr -d '\r' | grep -c 'dev.ldah.harness' || true)"
    {
      echo "enrollment_record_present=$([ "$RELEASE_UNENROLLED_OK" = "1" ] && echo no || echo yes)"
      echo "enabled_accessibility_services=${ACCESSIBILITY_AFTER:-<empty>}"
      echo "device_admin_entries=${ADMIN_AFTER:-0}"
      echo "harness_logcat=$($ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -E 'LDAH_RELEASE_EFFECT|LDAH_RELEASE_COMPLETED' | tail -10 | tr '\n' ' ')"
    } > artifacts/release-state.txt 2>&1 || true
    cat artifacts/release-state.txt 2>/dev/null || true
    if ! printf '%s' "$ACCESSIBILITY_AFTER" | grep -q 'dev.ldah.harness'; then RELEASE_EFFECTS_OK=1; fi
    # After release every family except enrollment is denied (harness campaign_released).
    sleep 1
    POST_RELEASE_RESP="$(post_tool '{"family":"state","action":"get","args":{}}')"
    echo "post-release state.get response: $POST_RELEASE_RESP"
    printf '%s' "$POST_RELEASE_RESP" > artifacts/post-release-denied.json
    case "$POST_RELEASE_RESP" in
      *'"status":"denied"'*) case "$POST_RELEASE_RESP" in *'"error_code":"campaign_released"'*) RELEASE_DENIED_OK=1 ;; esac ;;
    esac
    echo "post-release command denied: $RELEASE_DENIED_OK"
  else
    echo "release code was not shown to the approver; release stage skipped"
  fi
else
  echo "controller returned no release approval id; opening the release request by API"
  RELEASE_REQ="$(curl -sk -H "Authorization: Bearer $OP_TOKEN" -X POST "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/release" || true)"
  echo "release request response: $RELEASE_REQ"
  printf '%s' "$RELEASE_REQ" > artifacts/release-request.json
fi

say "D66 A: revoked seat token is rejected immediately (after the release approvals)"
if [ -n "$SEAT_B_ID" ] && [ -n "$APPROVER_B_TOKEN" ]; then
  node relay/dist/seats.js --seats "$SEATS" revoke --seat-id "$SEAT_B_ID" > artifacts/seat-b-revoked.json 2>/dev/null || true
  REVOKED_CODE="$(curl -sk -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $APPROVER_B_TOKEN" "https://127.0.0.1:$RELAY_PORT/v1/devices" || true)"
  echo "revoked seat B token http=$REVOKED_CODE"
  if [ "$REVOKED_CODE" = "401" ]; then SEAT_REVOKE_OK=1; fi
fi

say "Slice 11: pull the ledger and verify sessions + scrcpy rows off-device"
sleep 1
$ADB shell run-as dev.ldah.harness cat files/audit/ledger.jsonl > artifacts/relay-ledger.jsonl 2>/dev/null || true
$ADB logcat -d -s LdahRelay:I 2>/dev/null > artifacts/relay-logcat.txt || true
cat artifacts/relay-logcat-early.txt >> artifacts/relay-logcat.txt 2>/dev/null || true
VERIFIED=0
if [ -s artifacts/relay-ledger.jsonl ]; then
  VERIFY_ARGS=(artifacts/relay-ledger.jsonl --expect-tunnel --relay-log "$RELAY_LOG" --expect-denied --expect-session --expect-scrcpy)
  [ -n "$INPUT_CMD_ID" ] && VERIFY_ARGS+=(--expect-command "$INPUT_CMD_ID")
  [ -n "$SHELL_CMD_ID" ] && VERIFY_ARGS+=(--expect-shell-command "$SHELL_CMD_ID")
  [ "$TOOL_DENIED_OK" = "1" ] && VERIFY_ARGS+=(--expect-tool-denied)
  [ -n "$DISC_SESSION_ID" ] && VERIFY_ARGS+=(--expect-disconnect-session "$DISC_SESSION_ID")
  [ -n "$STATE_CMD_ID" ] && VERIFY_ARGS+=(--expect-tool-command "$STATE_CMD_ID")
  [ -n "$APPS_CMD_ID" ] && VERIFY_ARGS+=(--expect-tool-command "$APPS_CMD_ID")
  [ -n "$FS_CMD_ID" ] && VERIFY_ARGS+=(--expect-tool-command "$FS_CMD_ID")
  [ -n "$CLEAR_CMD_ID" ] && VERIFY_ARGS+=(--expect-tool-command "$CLEAR_CMD_ID")
  [ -n "$GRANT_CMD_ID" ] && VERIFY_ARGS+=(--expect-tool-command "$GRANT_CMD_ID")
  [ -n "$REVOKE_CMD_ID" ] && VERIFY_ARGS+=(--expect-tool-command "$REVOKE_CMD_ID")
  [ -n "$UNINSTALL_PKG" ] && VERIFY_ARGS+=(--expect-approval-flow "$UNINSTALL_PKG")
  [ "$UNAPPROVED_OK" = "1" ] && VERIFY_ARGS+=(--expect-unapproved-rejection)
  [ "$HOLD_OK" = "1" ] && [ "$RESUME_OK" = "1" ] && VERIFY_ARGS+=(--expect-campaign-lifecycle)
  [ "$RELEASE_DONE_OK" = "1" ] && VERIFY_ARGS+=(--expect-release)
  [ -n "$INSTALL_CMD_ID" ] && [ "$INSTALL_OK" = "1" ] && VERIFY_ARGS+=(--expect-install "$INSTALL_CMD_ID" "dev.ldah.harness")
  [ -n "$INSTALL_SHA_CMD_ID" ] && [ "$INSTALL_SHA_MISMATCH_OK" = "1" ] && VERIFY_ARGS+=(--expect-install-sha-mismatch "$INSTALL_SHA_CMD_ID")
  [ -n "$QUEUE_CMD_ID" ] && [ "$QUEUE_REPLAY_OK" = "1" ] && VERIFY_ARGS+=(--expect-queue-replay "$QUEUE_CMD_ID")
  [ "$D71_READY" = "1" ] && VERIFY_ARGS+=(--expect-d71)
  if python3 .github/scripts/verify_ledger.py "${VERIFY_ARGS[@]}"; then
    VERIFIED=1
  else
    echo "(ledger after the controller run is missing, unreadable, or failed verification)"
  fi
else
  echo "(ledger after the controller run is missing or unreadable)"
fi

say "D62: backgrounded-drop repro - another app in front for 45 s (process state, socket error, logcat)"
BG_FILE=artifacts/relay-background.txt
BG_DISC_BEFORE="$($ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -c 'LDAH_RELAY_DISCONNECTED' || true)"
$ADB shell am start -a android.settings.SETTINGS >/dev/null 2>&1 || true
sleep 5
FOREGROUND_BG="$($ADB shell dumpsys activity activities 2>/dev/null | tr -d '\r' | grep -m1 -E 'mResumedActivity|topResumedActivity' | sed 's/.*u0 //;s/\/.*//' | tr -d ' ' || true)"
sleep 40
BG_DISC_AFTER="$($ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -c 'LDAH_RELAY_DISCONNECTED' || true)"
{
  echo "== D62 backgrounded drop repro (harness in background 45 s) =="
  echo "foreground_after_start: ${FOREGROUND_BG:-unknown}"
  echo "process_state_during_background: $(proc_state)"
  echo "disconnect_count_before=$BG_DISC_BEFORE"
  echo "disconnect_count_during=$BG_DISC_AFTER"
  echo "== LdahRelay connect/disconnect/heartbeat lines =="
  $ADB logcat -d -v time -s LdahRelay:I 2>/dev/null | grep -E 'LDAH_RELAY_(CONNECTED|DISCONNECTED|RECONNECT|REGISTERED|START)|LDAH_HEARTBEAT' | tail -40 || true
  echo "== full logcat around any LDAH_RELAY_DISCONNECTED =="
  $ADB logcat -d -v time 2>/dev/null | grep -B6 -A6 'LDAH_RELAY_DISCONNECTED' | tail -80 || true
  echo "== last LdahRelay line =="
  $ADB logcat -d -s LdahRelay:I 2>/dev/null | tail -1 || true
} > "$BG_FILE" 2>&1 || true
cat "$BG_FILE" 2>/dev/null || true
# Bring the harness activity back to the foreground before the relay stops.
$ADB root >/dev/null 2>&1 || true
sleep 3
adb wait-for-device
$ADB shell am start -n dev.ldah.harness/.relay.RelayDebugActivity >/dev/null 2>&1 || true
sleep 2
$ADB unroot >/dev/null 2>&1 || true
sleep 4
adb wait-for-device

say "relay stops; harness logs the channel disconnect"
kill -TERM "$RELAY_PID" 2>/dev/null || true
for _ in $(seq 1 20); do
  kill -0 "$RELAY_PID" 2>/dev/null || break
  sleep 0.25
done
RELAY_PID=""
sleep 2
echo "--- relay stdout (final) ---"
cat "$RELAY_STDOUT" 2>/dev/null || true
$ADB logcat -d -s LdahRelay:I 2>/dev/null > artifacts/relay-logcat.txt || true

say "D69: campaign.ends_at in the past - automatic end path on a second relay run"
ENDS_CERT=artifacts/ends-cert.pem
ENDS_KEY=artifacts/ends-key.pem
ENDS_STDOUT=artifacts/ends-stdout.txt
ENDS_LOG=artifacts/ends-log.jsonl
ENDS_AT_PAST="2020-01-01T00:00:00.000Z"
ENDS_PID=""
rm -f "$ENDS_STDOUT" "$ENDS_LOG" "$ENDS_CERT" "$ENDS_KEY"
# Fresh campaign state: restore the enrollment record (the D68 release removed it) and clear
# the stored campaign phase so this run starts active with a deadline in the past.
$ADB shell am force-stop dev.ldah.harness
sleep 1
$ADB shell "run-as dev.ldah.harness sh -c 'mkdir -p files/enrollment; cat > files/enrollment/record.json'" < artifacts/enrollment-record.json
$ADB shell run-as dev.ldah.harness rm -f files/campaign/state.json files/campaign/challenge.json
echo "ends_at run enrollment record: $($ADB shell run-as dev.ldah.harness cat files/enrollment/record.json 2>&1 | tr -d '\r' | cut -c1-120)"
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
  -keyout "$ENDS_KEY" -out "$ENDS_CERT" -days 2 -subj "/CN=ldah-relay-ends-ci" \
  -addext "subjectAltName=IP:10.0.2.2,IP:127.0.0.1,DNS:localhost" >/dev/null 2>&1
ENDS_PIN="$(openssl x509 -in "$ENDS_CERT" -pubkey -noout | openssl pkey -pubin -outform der 2>/dev/null | openssl dgst -sha256 -hex | awk '{print $NF}')"
node relay/dist/main.js --host 127.0.0.1 --port "$RELAY_PORT" --cert "$ENDS_CERT" --key "$ENDS_KEY" \
  --log "$ENDS_LOG" --key-id relay-ends-1 --device-port "$DEVICE_PORT" \
  --seats "$SEATS" --command-timeout-ms 15000 --campaign-ends-at "$ENDS_AT_PAST" \
  --public-url "https://10.0.2.2:$RELAY_PORT" --apk-dir artifacts/apks \
  --wssw-origin "https://127.0.0.1:$WSSW_HTTPS" \
  --adb-bin "$WSSW_ADB" --adb-server-port "$WSSW_ADB_SERVER_PORT" > "$ENDS_STDOUT" 2>&1 &
ENDS_PID=$!
for _ in $(seq 1 40); do grep -q '^RELAY_READY' "$ENDS_STDOUT" 2>/dev/null && break; sleep 0.25; done
ENDS_PUBKEY="$(awk '/^RELAY_PUBKEY /{print $2; exit}' "$ENDS_STDOUT")"
if grep -q '^RELAY_READY' "$ENDS_STDOUT" 2>/dev/null && [ -n "$ENDS_PUBKEY" ]; then
  ENDS_CONFIG='{"endpoint":"wss://10.0.2.2:'"$RELAY_PORT"'","spki_sha256":"'"$ENDS_PIN"'","relay_public_key":"'"$ENDS_PUBKEY"'","device_port":'"$DEVICE_PORT"',"heartbeat_ms":3000,"signing_key_id":"relay-ends-1"}'
  printf '%s' "$ENDS_CONFIG" | $ADB shell "run-as dev.ldah.harness sh -c 'cat > files/relay/config.json'"
  $ADB logcat -c
  $ADB root >/dev/null 2>&1 || true
  sleep 3
  adb wait-for-device
  $ADB shell am start -n dev.ldah.harness/.relay.RelayDebugActivity >/dev/null 2>&1 || true
  sleep 2
  $ADB unroot >/dev/null 2>&1 || true
  sleep 4
  adb wait-for-device
  for _ in $(seq 1 80); do
    if grep -q "^RELAY_CAMPAIGN_ENDED device_id=$DEVICE_ID " "$ENDS_STDOUT" 2>/dev/null && grep -q "^RELAY_TUNNEL_PORT device_id=$DEVICE_ID " "$ENDS_STDOUT" 2>/dev/null; then break; fi
    sleep 0.5
  done
  echo "relay ends_at startup: $(grep -E '^RELAY_CAMPAIGN_DEADLINE|^RELAY_DEVICE_REGISTERED|^RELAY_CAMPAIGN_ENDED' "$ENDS_STDOUT" 2>/dev/null | tail -3 | tr '\n' ' ')"
  for _ in $(seq 1 30); do
    if $ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -q 'LDAH_CAMPAIGN_ENDED reason=campaign_ends_at'; then break; fi
    sleep 0.5
  done
  echo "harness logcat after campaign end: $($ADB logcat -d -s LdahRelay:I 2>/dev/null | grep -E 'LDAH_CAMPAIGN_ENDED|LDAH_CAMPAIGN_DEADLINE' | tail -3 | tr '\n' ' ')"
  ENDS_TUNE_PORT="$(awk '/^RELAY_TUNNEL_PORT /{for(i=1;i<=NF;i++) if ($i ~ /^port=/) {sub("port=","",$i); p=$i}} END{print p}' "$ENDS_STDOUT")"
  # The automatic end blocks families but is not a release: the enrollment record stays.
  if $ADB shell run-as dev.ldah.harness cat files/enrollment/record.json >/dev/null 2>&1; then ENDS_ENROLLED_OK=1; fi
  echo "enrollment record kept at campaign ends_at: $ENDS_ENROLLED_OK"
  ENDS_RESP="$(curl -sk -H "Authorization: Bearer $OP_TOKEN" -H 'content-type: application/json' -X POST -d '{"family":"state","action":"get","args":{}}' "https://127.0.0.1:$RELAY_PORT/v1/devices/$DEVICE_ID/commands" || true)"
  echo "post-ends state.get response: $ENDS_RESP"
  printf '%s' "$ENDS_RESP" > artifacts/ends-denied.json
  case "$ENDS_RESP" in
    *'"status":"denied"'*) case "$ENDS_RESP" in *'"error_code":"campaign_ended"'*) ENDS_DENIED_OK=1 ;; esac ;;
  esac
  if [ -n "$ENDS_TUNE_PORT" ] && [ -x "$WSSW_ADB" ]; then
    ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" connect "127.0.0.1:$ENDS_TUNE_PORT" >/dev/null 2>&1 || true
    for _ in $(seq 1 30); do
      if grep -q '^RELAY_TUNNEL_DENIED .*error_code=campaign_ended' "$ENDS_STDOUT" 2>/dev/null; then break; fi
      sleep 0.5
    done
    if grep -q '^RELAY_TUNNEL_DENIED .*error_code=campaign_ended' "$ENDS_STDOUT" 2>/dev/null; then ENDS_TUNNEL_OK=1; fi
    echo "tunnel open denied at campaign end: $ENDS_TUNNEL_OK ($(grep '^RELAY_TUNNEL_DENIED ' "$ENDS_STDOUT" 2>/dev/null | tail -1))"
    ANDROID_ADB_SERVER_PORT="$WSSW_ADB_SERVER_PORT" "$WSSW_ADB" disconnect "127.0.0.1:$ENDS_TUNE_PORT" >/dev/null 2>&1 || true
    sleep 1
  fi
  if grep -q '"event_type":"campaign_ended".*"reason":"campaign_ends_at"' "$ENDS_LOG" 2>/dev/null; then ENDS_ROW_OK=1; fi
  echo "relay log campaign_ended row reason=campaign_ends_at: $ENDS_ROW_OK"
  $ADB shell run-as dev.ldah.harness cat files/audit/ledger.jsonl > artifacts/relay-ledger.jsonl 2>/dev/null || true
  if [ -s artifacts/relay-ledger.jsonl ] && python3 .github/scripts/verify_ledger.py artifacts/relay-ledger.jsonl --expect-campaign-end; then
    ENDS_LEDGER_OK=1
  else
    echo "(D69 ledger verification failed)"
  fi
  echo "D69 checks: enrolled=$ENDS_ENROLLED_OK denied=$ENDS_DENIED_OK tunnel=$ENDS_TUNNEL_OK row=$ENDS_ROW_OK ledger=$ENDS_LEDGER_OK"
  kill -TERM "$ENDS_PID" 2>/dev/null || true
  for _ in $(seq 1 20); do kill -0 "$ENDS_PID" 2>/dev/null || break; sleep 0.25; done
  ENDS_PID=""
else
  echo "D69 relay did not start:"; cat "$ENDS_STDOUT" 2>/dev/null || true
fi

say "D71 A (final step): device admin removal makes pm uninstall succeed again"
ADMIN_REMOVED_OK=0
if [ -n "$DEVICE_ID" ]; then
  # `dpm remove-active-admin` only accepts test-only admins (the harness is not one: dumpsys
  # device_policy shows testOnlyAdmin=false), so record the platform refusal first.
  REMOVE_ADMIN_OUT="$($ADB shell dpm remove-active-admin dev.ldah.harness/.persistence.HarnessDeviceAdminReceiver 2>&1 | tr -d '\r' || true)"
  echo "dpm remove-active-admin: ${REMOVE_ADMIN_OUT:-<no output>}" | tee -a artifacts/d71-state.txt
  printf '%s' "$REMOVE_ADMIN_OUT" > artifacts/d71-admin-removal.txt
  # Deactivate the admin through Settings (the user flow). DeviceAdminAdd rejects
  # FLAG_ACTIVITY_NEW_TASK (am start always sets it), so open the "Device admin apps" list
  # first and tap the LDAH row; Settings then opens DeviceAdminAdd itself. On that screen tap
  # "Deactivate this device admin app" (the harness admin has no disable warning dialog).
  admin_tap_for() { # $1 = xml file, $2 = python regex -> prints "x y" or nothing
    python3 - "$1" "$2" <<'PYADMIN' 2>/dev/null || true
import re, sys
try:
    xml = open(sys.argv[1], encoding="utf-8", errors="replace").read()
except OSError:
    xml = ""
m = re.search(sys.argv[2], xml)
if m:
    x1, y1, x2, y2 = (int(v) for v in m.groups())
    print((x1 + x2) // 2, (y1 + y2) // 2)
PYADMIN
  }
  $ADB root >/dev/null 2>&1 || true
  sleep 3
  adb wait-for-device
  ADMIN_START_OUT="$($ADB shell am start -n 'com.android.settings/.DeviceAdminSettings' 2>&1 | tr -d '\r' || true)"
  echo "Device admin apps list start: $ADMIN_START_OUT" | tee -a artifacts/d71-state.txt
  printf '%s' "$ADMIN_START_OUT" > artifacts/d71-admin-start.txt
  sleep 3
  ADMIN_ROW_TAP=""
  for _ in 1 2 3; do
    $ADB shell uiautomator dump /sdcard/ldah-admin.xml >/dev/null 2>&1 || true
    $ADB pull /sdcard/ldah-admin.xml artifacts/d71-admin-list.xml >/dev/null 2>&1 || true
    ADMIN_ROW_TAP="$(admin_tap_for artifacts/d71-admin-list.xml 'text="LDAH"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')"
    if [ -z "$ADMIN_ROW_TAP" ]; then
      ADMIN_ROW_TAP="$(admin_tap_for artifacts/d71-admin-list.xml 'text="[^"]*LDAH[^"]*"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')"
    fi
    if [ -z "$ADMIN_ROW_TAP" ]; then
      ADMIN_ROW_TAP="$(admin_tap_for artifacts/d71-admin-list.xml 'text="[^"]*dev\.ldah\.harness[^"]*"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')"
    fi
    if [ -n "$ADMIN_ROW_TAP" ]; then break; fi
    $ADB shell input swipe 540 1800 540 600 300 >/dev/null 2>&1 || true
    sleep 1
  done
  if [ -n "$ADMIN_ROW_TAP" ]; then
    echo "Device admin apps list LDAH row tap: $ADMIN_ROW_TAP" | tee -a artifacts/d71-state.txt
    $ADB shell input tap $ADMIN_ROW_TAP >/dev/null 2>&1 || true
  else
    echo "LDAH row not found in the Device admin apps list dump" | tee -a artifacts/d71-state.txt
  fi
  sleep 3
  $ADB shell uiautomator dump /sdcard/ldah-admin.xml >/dev/null 2>&1 || true
  $ADB pull /sdcard/ldah-admin.xml artifacts/d71-admin-screen.xml >/dev/null 2>&1 || true
  ADMIN_TAP="$(admin_tap_for artifacts/d71-admin-screen.xml 'resource-id="com\.android\.settings:id/action_button"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')"
  if [ -z "$ADMIN_TAP" ]; then
    ADMIN_TAP="$(admin_tap_for artifacts/d71-admin-screen.xml 'text="[^"]*Deactivate[^"]*"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')"
  fi
  if [ -n "$ADMIN_TAP" ]; then
    echo "DeviceAdminAdd deactivate tap: $ADMIN_TAP" | tee -a artifacts/d71-state.txt
    $ADB shell input tap $ADMIN_TAP >/dev/null 2>&1 || true
  else
    echo "DeviceAdminAdd deactivate button not found in the screen dump" | tee -a artifacts/d71-state.txt
  fi
  sleep 3
  # A disable warning dialog, if any: tap the positive "OK" button.
  if $ADB shell dumpsys device_policy 2>/dev/null | grep -q 'dev.ldah.harness/.persistence.HarnessDeviceAdminReceiver'; then
    $ADB shell uiautomator dump /sdcard/ldah-admin.xml >/dev/null 2>&1 || true
    $ADB pull /sdcard/ldah-admin.xml artifacts/d71-admin-screen.xml >/dev/null 2>&1 || true
    ADMIN_OK_TAP="$(admin_tap_for artifacts/d71-admin-screen.xml 'resource-id="android:id/button1"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')"
    if [ -n "$ADMIN_OK_TAP" ]; then
      echo "DeviceAdminAdd warning dialog OK tap: $ADMIN_OK_TAP" | tee -a artifacts/d71-state.txt
      $ADB shell input tap $ADMIN_OK_TAP >/dev/null 2>&1 || true
      sleep 3
    fi
  fi
  $ADB unroot >/dev/null 2>&1 || true
  sleep 4
  adb wait-for-device
  ADMIN_DUMP_AFTER="$($ADB shell dumpsys device_policy 2>/dev/null | tr -d '\r' || true)"
  if ! printf '%s' "$ADMIN_DUMP_AFTER" | grep -q 'dev.ldah.harness/.persistence.HarnessDeviceAdminReceiver'; then ADMIN_REMOVED_OK=1; fi
  if [ "$ADMIN_REMOVED_OK" = "1" ]; then echo "device admin after DeviceAdminAdd deactivate: removed" | tee -a artifacts/d71-state.txt; else echo "device admin after DeviceAdminAdd deactivate: still active" | tee -a artifacts/d71-state.txt; fi
  sleep 1
  UNINST_OK="$($ADB shell pm uninstall dev.ldah.harness 2>&1 | tr -d '\r' || true)"
  echo "pm uninstall after admin removal: $UNINST_OK" | tee -a artifacts/d71-state.txt
  case "$UNINST_OK" in *Success*) PRIV_UNINSTALL_OK=1 ;; esac
  if [ -f "app/build/outputs/apk/debug/app-debug.apk" ]; then
    $ADB install -r app/build/outputs/apk/debug/app-debug.apk >/dev/null 2>&1 || true
  fi
fi

say "result checks"
OK=1
case "$ID_OUT" in
  *"uid=2000(shell)"*) echo "RESULT: adb over the tunnel shell id -> uid=2000(shell)";;
  *) echo "RESULT: FAIL adb over the tunnel did not return uid=2000(shell)"; OK=0;;
esac
if grep -q "^RELAY_TUNNEL_OPENED " "$RELAY_STDOUT" 2>/dev/null; then
  echo "RESULT: relay logged tunnel open"
else
  echo "RESULT: FAIL relay logged no tunnel open"; OK=0
fi
if grep -q "^RELAY_TUNNEL_CLOSED " "$RELAY_STDOUT" 2>/dev/null; then
  echo "RESULT: relay logged tunnel close"
else
  echo "RESULT: FAIL relay logged no tunnel close"; OK=0
fi
if grep -q "LDAH_TUNNEL_CLOSED" artifacts/relay-logcat.txt 2>/dev/null; then
  echo "RESULT: harness logged tunnel close"
else
  echo "RESULT: FAIL harness logged no tunnel close"; OK=0
fi
if grep -q "^RELAY_STOPPED" "$RELAY_STDOUT" 2>/dev/null; then
  echo "RESULT: relay stopped cleanly"
else
  echo "RESULT: FAIL relay did not log RELAY_STOPPED"; OK=0
fi
if grep -q "LDAH_RELAY_DISCONNECTED" artifacts/relay-logcat.txt 2>/dev/null; then
  echo "RESULT: harness logged channel disconnect after relay stop"
else
  echo "RESULT: WARN harness did not log the disconnect (heartbeat timeout may need more time)"
fi
if [ "$PRIV_OK" = "1" ] && [ "$PRIV_ADMIN_OK" = "1" ] && [ "$PRIV_GRANT_OK" = "1" ] && [ "$PRIV_UNINSTALL_BLOCKED_OK" = "1" ] && [ "$ADMIN_REMOVED_OK" = "1" ] && [ "$PRIV_UNINSTALL_OK" = "1" ]; then
  echo "RESULT: D71 A privileges via the UID-2000 shell: device admin active and WRITE_SECURE_SETTINGS granted; pm uninstall failed with DELETE_FAILED_DEVICE_POLICY_MANAGER; dpm remove-active-admin is refused for a non-test admin on API 35 (recorded), the admin was deactivated on the DeviceAdminAdd screen and pm uninstall then succeeded (D71)"
else
  echo "RESULT: FAIL D71 A privileges (cmd=$PRIV_OK admin=$PRIV_ADMIN_OK grant=$PRIV_GRANT_OK uninstall_blocked=$PRIV_UNINSTALL_BLOCKED_OK admin_removed=$ADMIN_REMOVED_OK uninstall_success=$PRIV_UNINSTALL_OK) (D71)"; OK=0
fi
if [ "$KEEPALIVE_FGS_OK" = "1" ] && [ "$KEEPALIVE_OK" = "1" ] && [ "$KEEPALIVE_WHITELIST_OK" = "1" ] && [ "$KEEPALIVE_BUCKET_OK" = "1" ]; then
  echo "RESULT: D71 B keep-alive: relay channel runs in the KeepAliveService specialUse foreground service, deviceidle whitelist contains dev.ldah.harness, am get-standby-bucket returns active (5), keepalive_activated audited (watchdog retry cap 3/hour unit-tested) (D71)"
else
  echo "RESULT: FAIL D71 B keep-alive (fgs=$KEEPALIVE_FGS_OK cmd=$KEEPALIVE_OK whitelist=$KEEPALIVE_WHITELIST_OK bucket=$KEEPALIVE_BUCKET_OK) (D71)"; OK=0
fi
if [ "$SELFHEAL_OK" = "1" ]; then
  echo "RESULT: D71 C self-heal: accessibility switched off via settings came back through WRITE_SECURE_SETTINGS and self_heal_activated was written (D71)"
else
  echo "RESULT: FAIL D71 C self-heal (back=$SELFHEAL_BACK) (D71)"; OK=0
fi
if [ "$GUARD_BLOCK_OK" = "1" ] && [ "$GUARD_NEVER_OK" = "1" ] && [ "$GUARD_EXPIRED_OK" = "1" ] && [ "$GUARD_EXHAUSTED_OK" = "1" ]; then
  echo "RESULT: D71 D guards: uninstall dialog for dev.ldah.harness armed the short block budget and was cancelled (block_budget_armed, uninstall_prompt_blocked), harness Settings screen opened and closed on Back without interception, block_budget_expired and block_budget_exhausted written (D71)"
else
  echo "RESULT: FAIL D71 D guards (block=$GUARD_BLOCK_OK never=$GUARD_NEVER_OK expired=$GUARD_EXPIRED_OK exhausted=$GUARD_EXHAUSTED_OK) (D71)"; OK=0
fi
if [ "$DISPLAY_OK" = "1" ]; then
  echo "RESULT: D71 E display mode: app.display_mode hidden disabled dev.ldah.harness/.settings.LauncherAlias (dumpsys package disabledComponents), visible enabled it again; launcher_visibility_changed audited (D71)"
else
  echo "RESULT: FAIL D71 E display mode (D71)"; OK=0
fi
if [ "$DISARM_OK" = "1" ] && [ "$DISARM_FGS_OK" = "1" ] && [ "$DISARM_SELFHEAL_STOPPED_OK" = "1" ] && [ "$DISARM_GUARD_OK" = "1" ] && [ "$DISARM_ENROLLED_OK" = "1" ]; then
  echo "RESULT: D71 F disarm_persistence: request -> two approvals -> command ran; keep-alive FGS stopped, accessibility off stayed off (self-heal stopped), uninstall guard did not arm (dialog stayed), enrollment kept (D71)"
else
  echo "RESULT: FAIL D71 F disarm_persistence (disarm=$DISARM_OK fgs=$DISARM_FGS_OK selfheal=$DISARM_SELFHEAL_STOPPED_OK guard=$DISARM_GUARD_OK enrolled=$DISARM_ENROLLED_OK) (D71)"; OK=0
fi
if [ -s artifacts/relay-ledger.jsonl ] && python3 .github/scripts/verify_ledger.py artifacts/relay-ledger.jsonl --expect-d71 > artifacts/d71-ledger-check.txt 2>&1; then
  D71_LEDGER_OK=1
  echo "RESULT: D71 ledger rows verified: keepalive_activated, self_heal_activated, block_budget_armed/expired/exhausted, uninstall_prompt_blocked, launcher_visibility_changed (hidden+visible), disarm_persistence with two approval_refs (D71)"
else
  echo "RESULT: FAIL D71 ledger rows ($(tail -1 artifacts/d71-ledger-check.txt 2>/dev/null)) (D71)"; OK=0
fi
if [ "$VERIFIED" = "1" ]; then
  echo "RESULT: pulled ledger and relay tunnel log verified off-device"
else
  echo "RESULT: FAIL pulled ledger or relay tunnel log failed off-device verification"; OK=0
fi
TUNNEL_ROWS="$(grep -c '"event_type":"adb_tunnel_opened"' artifacts/relay-ledger.jsonl 2>/dev/null || true)"
echo "RESULT: ledger has ${TUNNEL_ROWS:-0} adb_tunnel_opened rows (Slice 8 pair + ws-scrcpy-web stream)"
if [ "${TUNNEL_ROWS:-0}" -ge 2 ]; then
  echo "RESULT: ledger shows the ws-scrcpy-web tunnel open/close pair (D57 step 6)"
else
  echo "RESULT: FAIL ledger does not show a second tunnel pair for ws-scrcpy-web"; OK=0
fi
if [ "$WSSW_DEVLIST_OK" = "1" ]; then
  echo "RESULT: ws-scrcpy-web device list saw the relay tunnel endpoint"
else
  echo "RESULT: FAIL ws-scrcpy-web device list did not see the relay tunnel endpoint"; OK=0
fi
if [ "$WSSW_CAPTURE_OK" = "1" ]; then
  echo "RESULT: ws-scrcpy-web page decoded frames, screenshot artifacts/ws-scrcpy-frame.png"
else
  echo "RESULT: FAIL ws-scrcpy-web page rendered no frame"; OK=0
fi
if [ "$WSSW_PS_OK" = "1" ]; then
  echo "RESULT: com.genymobile.scrcpy.Server running as the shell user on the device"
else
  echo "RESULT: FAIL com.genymobile.scrcpy.Server not seen as the shell user"; OK=0
fi
SCRCPY_STARTED="$(grep -c '"event_type":"scrcpy_server_started"' artifacts/relay-ledger.jsonl 2>/dev/null || true)"
SCRCPY_STOPPED="$(grep -c '"event_type":"scrcpy_server_stopped"' artifacts/relay-ledger.jsonl 2>/dev/null || true)"
POLL_LINE="$(grep -m1 'LDAH_SCRCPY_POLL ' artifacts/relay-scrcpy-poll.txt 2>/dev/null || true)"
POLL_SUMMARY="$(grep -m1 'LDAH_SCRCPY_POLL_SUMMARY' artifacts/relay-scrcpy-poll.txt 2>/dev/null || true)"
echo "RESULT: ledger has ${SCRCPY_STARTED:-0} scrcpy_server_started and ${SCRCPY_STOPPED:-0} scrcpy_server_stopped rows (D58/D61); harness poll: ${POLL_LINE:-none}; summary: ${POLL_SUMMARY:-none}"
if [ "${SCRCPY_STARTED:-0}" -ge 1 ] && [ "${SCRCPY_STOPPED:-0}" -ge 1 ]; then
  echo "RESULT: scrcpy-server start/stop rows emitted by the controller side (relay ADB poll, D60/D61)"
else
  echo "RESULT: FAIL no scrcpy-server start/stop rows in the ledger (D60/D61); see relay-stdout.txt RELAY_SCRCPY_POLL"; OK=0
fi
HB_DISCONNECTS="$(grep -o 'disconnect_count=[0-9]*' artifacts/relay-heartbeat.txt 2>/dev/null | tail -1 || true)"
echo "RESULT: heartbeat diagnostics ${HB_DISCONNECTS:-disconnect_count=unknown}; process state and logcat in relay-heartbeat.txt (D60)"
if [ "$SHELL_OK" = "1" ]; then
  echo "RESULT: shell fallback with Accessibility disabled ran through the Kadb shell (implementation=shell, command_id=$SHELL_CMD_ID) (D60)"
else
  echo "RESULT: FAIL shell fallback with Accessibility disabled did not run through the Kadb shell (implementation=${SHELL_IMPL:-none}) (D60)"; OK=0
fi
CTL_SUMMARY="$(sed -n 's/^LDAH_CONTROLLER_DRIVER //p' "$CTL_DRIVER_FILE" 2>/dev/null | tail -1 || true)"
echo "RESULT: controller driver: ${CTL_SUMMARY:-none}"
if [ "$CTL_OK" = "1" ] && [ -n "$CTL_SESSION_ID" ]; then
  echo "RESULT: controller page listed the device, opened the stream (first media frame), overlay tap incremented the counter, session closed (session_id=$CTL_SESSION_ID) (D61)"
else
  echo "RESULT: FAIL controller page run did not meet the checks (D61)"; OK=0
fi
SESSION_STARTED="$(grep -c '"event_type":"session_started"' artifacts/relay-ledger.jsonl 2>/dev/null || true)"
SESSION_ENDED="$(grep -c '"event_type":"session_ended"' artifacts/relay-ledger.jsonl 2>/dev/null || true)"
RELAY_SESSIONS_STARTED="$(grep -c '"event_type":"session_started"' "$RELAY_LOG" 2>/dev/null || true)"
RELAY_SESSIONS_ENDED="$(grep -c '"event_type":"session_ended"' "$RELAY_LOG" 2>/dev/null || true)"
echo "RESULT: ledger has ${SESSION_STARTED:-0} session_started and ${SESSION_ENDED:-0} session_ended rows; relay log has ${RELAY_SESSIONS_STARTED:-0}/${RELAY_SESSIONS_ENDED:-0} (D61)"
if [ "${SESSION_STARTED:-0}" -ge 1 ] && [ "${SESSION_ENDED:-0}" -ge 1 ] && [ "${RELAY_SESSIONS_STARTED:-0}" -ge 1 ] && [ "${RELAY_SESSIONS_ENDED:-0}" -ge 1 ]; then
  echo "RESULT: session_start/session_end rows with initiator=controller and indicator_location=controller (D61)"
else
  echo "RESULT: FAIL session rows missing from the harness ledger or the relay log (D61)"; OK=0
fi
if [ "$STATE_OK" = "1" ] && [ "$APPS_OK" = "1" ]; then
  echo "RESULT: state.get returned battery/storage/foreground and app.list contains dev.ldah.harness (D63)"
else
  echo "RESULT: FAIL state.get or app.list did not return the expected fields (state=$STATE_OK apps=$APPS_OK) (D63)"; OK=0
fi
if [ "$FS_OK" = "1" ] && [ "$CLEAR_OK" = "1" ] && [ "$GRANT_OK" = "1" ] && [ "$REVOKE_OK" = "1" ]; then
  echo "RESULT: force-stop + clear-data and grant then revoke CAMERA on $TOOL_PKG verified via dumpsys package (D63)"
else
  echo "RESULT: FAIL app/perm actions on '${TOOL_PKG:-none}' (force-stop=$FS_OK clear-data=$CLEAR_OK grant=$GRANT_OK revoke=$REVOKE_OK) (D63)"; OK=0
fi
if [ "$TOOL_DENIED_OK" = "1" ]; then
  echo "RESULT: UNENROLLED device denied state.get with scope_denied (D63)"
else
  echo "RESULT: FAIL UNENROLLED state.get denial not observed (D63)"; OK=0
fi
if [ -n "$DISC_SESSION_ID" ] && grep -q "^RELAY_SESSION_ENDED device_id=$DEVICE_ID session_id=$DISC_SESSION_ID .*reason=device_disconnected" "$RELAY_STDOUT" 2>/dev/null; then
  echo "RESULT: dropped tunnel ended the session (reason=device_disconnected, session_id=$DISC_SESSION_ID) (D62)"
else
  echo "RESULT: FAIL dropped tunnel did not end the session in the relay log (D62)"; OK=0
fi
if [ "$SELF_APPROVAL_OK" = "1" ] && [ "$APPROVAL_ONE_OK" = "1" ] && [ "$STILL_INSTALLED_OK" = "1" ] && [ "$APPROVAL_FLOW_OK" = "1" ] && [ "$UNINSTALL_GONE_OK" = "1" ] && [ "$UNINSTALL_RESTORE_OK" = "1" ]; then
  echo "RESULT: two-admin approval for app.uninstall: seat A request -> 202 pending, self-approval 403 self_approval_forbidden, seat B approved (still pending, package still installed), seat C approved -> command ran and $UNINSTALL_PKG was gone from pm list packages (restored afterwards) (D66)"
else
  echo "RESULT: FAIL two-admin approval flow (self=$SELF_APPROVAL_OK one=$APPROVAL_ONE_OK still=$STILL_INSTALLED_OK flow=$APPROVAL_FLOW_OK gone=$UNINSTALL_GONE_OK restored=$UNINSTALL_RESTORE_OK pkg=${UNINSTALL_PKG:-none}) (D66)"; OK=0
fi
if [ "$UNAPPROVED_OK" = "1" ]; then
  echo "RESULT: harness rejected a signed app.uninstall without two approval_refs (approval_required, audited) (D66)"
else
  echo "RESULT: FAIL unapproved app.uninstall was not rejected with approval_required (D66)"; OK=0
fi
if [ "$SEAT_REVOKE_OK" = "1" ]; then
  echo "RESULT: revoked seat token rejected immediately (HTTP 401) (D66)"
else
  echo "RESULT: FAIL revoked seat token was not rejected immediately (D66)"; OK=0
fi
if [ "$HOLD_OK" = "1" ] && [ "$HOLD_SESSION_ENDED_OK" = "1" ] && [ "$HOLD_DENIED_OK" = "1" ] && [ "$RESUME_OK" = "1" ] && [ "$RESUME_SESSION_OK" = "1" ]; then
  echo "RESULT: hold_campaign ended the session and refused tunnel opens (campaign_held); resume_campaign brought sessions back and wrote hold_campaign / resume_campaign rows (D68)"
else
  echo "RESULT: FAIL campaign hold/resume (hold=$HOLD_OK ended=$HOLD_SESSION_ENDED_OK denied=$HOLD_DENIED_OK resume=$RESUME_OK session=$RESUME_SESSION_OK) (D68)"; OK=0
fi
if [ "$RELEASE_APPROVAL_B_OK" = "1" ] && [ "$RELEASE_APPROVAL_C_OK" = "1" ] && [ "$RELEASE_CODE_SHOWN_OK" = "1" ] && [ "$RELEASE_WRONG_OK" = "1" ] && [ "$RELEASE_STILL_ENROLLED_OK" = "1" ] && [ "$RELEASE_DONE_OK" = "1" ] && [ "$RELEASE_UNENROLLED_OK" = "1" ] && [ "$RELEASE_DENIED_OK" = "1" ]; then
  echo "RESULT: D13 release: two approvals -> 6-digit code shown to approvers only; wrong code audited and still enrolled; correct code typed on the harness Settings screen released the device (UNENROLLED, campaign_ended, release_code_entered; commands denied campaign_released) (D68)"
else
  echo "RESULT: FAIL D13 release flow (b=$RELEASE_APPROVAL_B_OK c=$RELEASE_APPROVAL_C_OK shown=$RELEASE_CODE_SHOWN_OK wrong=$RELEASE_WRONG_OK enrolled=$RELEASE_STILL_ENROLLED_OK done=$RELEASE_DONE_OK unenrolled=$RELEASE_UNENROLLED_OK denied=$RELEASE_DENIED_OK effects=$RELEASE_EFFECTS_OK) (D68)"; OK=0
fi
if [ "$RELEASE_EFFECTS_OK" = "1" ]; then
  echo "RESULT: release effects: harness accessibility service disabled after release (see artifacts/release-state.txt) (D68)"
else
  echo "RESULT: WARN release effects check did not observe the accessibility service disabled (D68; see artifacts/release-state.txt)"
fi
if [ "$INSTALL_OK" = "1" ]; then
  echo "RESULT: app.install via relay API reinstalled dev.ldah.harness from the uploaded debug APK (sha256=$APK_SHA, version=$INSTALLED_VERSION, command_id=$INSTALL_CMD_ID, dumpsys lastUpdateTime changed) (D70)"
else
  echo "RESULT: FAIL app.install did not reinstall dev.ldah.harness from the uploaded APK (D70)"; OK=0
fi
if [ "$INSTALL_SHA_MISMATCH_OK" = "1" ]; then
  echo "RESULT: app.install with a wrong sha256 was rejected and audited (install_sha_mismatch, command_id=$INSTALL_SHA_CMD_ID) (D70)"
else
  echo "RESULT: FAIL sha-mismatch app.install was not rejected with install_sha_mismatch (D70)"; OK=0
fi
if [ "$QUEUE_OK" = "1" ] && [ "$QUEUE_REPLAY_OK" = "1" ]; then
  echo "RESULT: offline queue: state.get while the harness channel was down -> 202 queued (command_id=$QUEUE_CMD_ID); replayed on reconnect, executed, status queued -> delivered -> ok; relay log rows command_queued/command_delivered (D70)"
else
  echo "RESULT: FAIL offline queue/replay (queued=$QUEUE_OK replay=$QUEUE_REPLAY_OK) (D70)"; OK=0
fi
if [ "$ENDS_ENROLLED_OK" = "1" ] && [ "$ENDS_DENIED_OK" = "1" ] && [ "$ENDS_TUNNEL_OK" = "1" ] && [ "$ENDS_ROW_OK" = "1" ] && [ "$ENDS_LEDGER_OK" = "1" ]; then
  echo "RESULT: campaign.ends_at in the past: automatic end ran for real (campaign_ended row, tunnel and state.get denied campaign_ended, enrollment kept, ledger verified) (D69)"
else
  echo "RESULT: FAIL campaign.ends_at run (enrolled=$ENDS_ENROLLED_OK denied=$ENDS_DENIED_OK tunnel=$ENDS_TUNNEL_OK row=$ENDS_ROW_OK ledger=$ENDS_LEDGER_OK) (D69)"; OK=0
fi
NUMERIC_CODES="$(grep -rlE '"release_code":"[0-9]' artifacts/ 2>/dev/null | wc -l | tr -d ' ')"
if [ "${NUMERIC_CODES:-0}" = "0" ]; then
  echo "RESULT: 0 numeric release codes across artifacts (D68/D69 acceptance)"
else
  echo "RESULT: FAIL ${NUMERIC_CODES:-?} artifact file(s) contain a numeric release code (D68/D69 acceptance): $(grep -rlE '"release_code":"[0-9]' artifacts/ 2>/dev/null | tr '\n' ' ')"; OK=0
fi
echo "RESULT: backgrounded 45 s: disconnect_count ${BG_DISC_BEFORE:-?} -> ${BG_DISC_AFTER:-?} (D62; artifacts/relay-background.txt)"
if [ "$UI_CHANGED" = "1" ] && [ -n "$INPUT_CMD_ID" ]; then
  echo "RESULT: input tap changed the screen; command_id=$INPUT_CMD_ID round-trip=${INPUT_ROUNDTRIP_MS} ms (D59)"
else
  echo "RESULT: FAIL input tap did not change the screen or returned no command_id (D59)"; OK=0
fi
if [ "$DENIED_OK" = "1" ]; then
  echo "RESULT: UNENROLLED device denied the input command with scope_denied and wrote command_rejected (D59)"
else
  echo "RESULT: FAIL UNENROLLED denial not observed (D59)"; OK=0
fi

if [ "$OK" = "1" ]; then
  echo "RESULT: relay channel + ADB tunnel + ws-scrcpy-web stream completed (uid=2000 shell over tunnel, both sides logged close, ledger verified, frame rendered)"
  exit 0
fi
echo "RESULT: relay channel + ADB tunnel did not meet all checks"
exit 1
