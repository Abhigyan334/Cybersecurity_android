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
POLL=artifacts/relay-poll.txt
: > "$POLL"
exec > >(tee -a "$POLL") 2>&1

RELAY_STDOUT=artifacts/relay-stdout.txt
RELAY_LOG=artifacts/relay-log.jsonl
CERT=artifacts/relay-cert.pem
KEY=artifacts/relay-key.pem
RELAY_PORT=8443
DEVICE_PORT=5555
RELAY_PID=""

say() { echo; echo "=== $* ==="; }

cleanup() {
  if [ -n "$RELAY_PID" ] && kill -0 "$RELAY_PID" 2>/dev/null; then
    kill -TERM "$RELAY_PID" 2>/dev/null || true
    for _ in $(seq 1 20); do
      kill -0 "$RELAY_PID" 2>/dev/null || break
      sleep 0.25
    done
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

say "relay: start wss relay on 127.0.0.1:$RELAY_PORT (Ed25519 key generated per process)"
node relay/dist/main.js --host 127.0.0.1 --port "$RELAY_PORT" --cert "$CERT" --key "$KEY" \
  --log "$RELAY_LOG" --key-id relay-ci-1 --device-port "$DEVICE_PORT" > "$RELAY_STDOUT" 2>&1 &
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
if [ "$VERIFIED" = "1" ]; then
  echo "RESULT: pulled ledger and relay tunnel log verified off-device"
else
  echo "RESULT: FAIL pulled ledger or relay tunnel log failed off-device verification"; OK=0
fi

if [ "$OK" = "1" ]; then
  echo "RESULT: relay channel + ADB tunnel completed (uid=2000 shell over tunnel, both sides logged close, ledger verified)"
  exit 0
fi
echo "RESULT: relay channel + ADB tunnel did not meet all checks"
exit 1
