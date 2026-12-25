#!/usr/bin/env bash
# D49 Slice 6: in-app onboarding on the CI emulator (non-gating until stable for 3 runs).
# CI only installs, enables Accessibility, grants the overlay app-op, seeds an enrollment
# asset tag, starts the debug entry point, and watches logcat. All Settings navigation,
# pairing and the shell check happen inside the app (Accessibility + overlay only).
set -uo pipefail

cd "${GITHUB_WORKSPACE:-.}"
mkdir -p artifacts
POLL=artifacts/onboarding-poll.txt
: > "$POLL"
exec > >(tee -a "$POLL") 2>&1

UI="python3 .github/scripts/ui.py"
SVC="dev.ldah.harness/.persistence.HarnessAccessibilityService"

adb wait-for-device

say() { echo; echo "=== $* ==="; }

say "normal shell user (uid 2000)"
adb unroot >/dev/null 2>&1 || true
sleep 2
adb wait-for-device
echo "adb shell id: $(adb shell id | tr -d '\r')"

say "enable developer options, Accessibility service and the overlay app-op (D49)"
adb shell settings put global development_settings_enabled 1
# Start from wireless debugging OFF so onboarding step 3 exercises the switch and the Allow dialog.
adb shell settings put global adb_wifi_enabled 0
sleep 2
echo "adb_wifi_enabled reset: $(adb shell settings get global adb_wifi_enabled | tr -d '\r')"
adb shell settings put secure enabled_accessibility_services "$SVC"; echo "put enabled_accessibility_services exit: $?"
adb shell settings put secure accessibility_enabled 1; echo "put accessibility_enabled exit: $?"
adb shell appops set dev.ldah.harness SYSTEM_ALERT_WINDOW allow; echo "appops exit: $?"
echo "enabled_accessibility_services: $(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
echo "accessibility_enabled: $(adb shell settings get secure accessibility_enabled | tr -d '\r')"
echo "appops SYSTEM_ALERT_WINDOW: $(adb shell appops get dev.ldah.harness SYSTEM_ALERT_WINDOW 2>&1 | tr -d '\r')"

say "seed the enrollment record with asset_tag LAB-01 (D47c product path)"
printf '%s' '{"asset_tag":"LAB-01"}' | adb shell "run-as dev.ldah.harness sh -c 'mkdir -p files/enrollment; cat > files/enrollment/record.json'"
echo "record.json: $(adb shell run-as dev.ldah.harness cat files/enrollment/record.json 2>&1 | tr -d '\r')"

say "wait for the Accessibility service to connect"
CONNECTED=0
for _ in $(seq 1 20); do
  if adb logcat -d -s LdahAccessibility:I 2>/dev/null | grep -q "LDAH_A11Y_CONNECTED"; then
    CONNECTED=1
    break
  fi
  sleep 1
done
echo "service connected: $CONNECTED"
adb logcat -d -s LdahAccessibility:I 2>/dev/null | tail -5 || true

say "seed an old audit row? no: start the debug entry point (exported=false, adb root), then unroot at once"
adb logcat -c
adb root
sleep 3
adb wait-for-device
echo "adb shell id: $(adb shell id | tr -d '\r')"
adb shell am start -n dev.ldah.harness/.onboarding.OnboardingDebugActivity
echo "am start exit: $?"
adb unroot
sleep 2
adb wait-for-device
echo "adb shell id: $(adb shell id | tr -d '\r')"

say "poll logcat up to 120s for LDAH_ONBOARD_OK"
FOUND=0
for _ in $(seq 1 60); do
  OUT="$(adb logcat -d -s LdahOnboarding:I 2>/dev/null || true)"
  if echo "$OUT" | grep -q "LDAH_ONBOARD_OK"; then
    FOUND=1
    break
  fi
  if echo "$OUT" | grep -q "LDAH_ONBOARD_FAIL"; then
    break
  fi
  sleep 2
done
echo "--- logcat (LdahOnboarding) ---"
adb logcat -d -s LdahOnboarding:I 2>/dev/null | tee -a "$POLL" || true
if ! adb logcat -d -s LdahOnboarding:I 2>/dev/null | grep -q "LDAH_ONBOARD_OK"; then
  echo "--- diagnostics: ActivityTaskManager / window state ---"
  adb logcat -d -s ActivityTaskManager:W ActivityTaskManager:I 2>/dev/null | grep -iE "ldah|background activity|bal|settings" | tail -40 || true
  echo "adb_wifi_enabled: $(adb shell settings get global adb_wifi_enabled | tr -d '\r')"
  echo "foreground window: $(adb shell dumpsys window 2>/dev/null | grep -m1 mCurrentFocus | tr -d '\r')"
fi

say "audit ledger written by the app"
adb shell run-as dev.ldah.harness cat files/audit/ledger.jsonl > artifacts/onboarding-ledger.jsonl 2>/dev/null || true
if [ -s artifacts/onboarding-ledger.jsonl ]; then
  python3 - <<'EOF'
import json
rows = []
for line in open("artifacts/onboarding-ledger.jsonl"):
    line = line.strip()
    if not line:
        continue
    try:
        rows.append(json.loads(line))
    except Exception as e:
        print("unparsed ledger line:", e)
print(f"ledger rows: {len(rows)}")
for r in rows:
    res = r.get("result", {})
    print(f"seq={r.get('seq')} event={r.get('event_type')} action={r.get('action')} status={res.get('status')} error={res.get('error_code')} step={r.get('after_state', {}).get('step') if isinstance(r.get('after_state'), dict) else None}")
EOF
else
  echo "(no ledger file read)"
fi

say "final screen and paired-device name"
$UI dump > artifacts/onboarding-ui-final.xml 2>/dev/null || true
$UI texts 2>/dev/null | grep -E "ldah-admin|Paired devices|Wireless debugging|IP address" | head -20 || true
adb exec-out screencap -p > artifacts/onboarding-final.png 2>/dev/null || true
if adb logcat -d -s LdahOnboarding:I 2>/dev/null | grep -q "ldah-admin@LAB-01"; then
  echo "RESULT: paired-device name ldah-admin@LAB-01 (asset tag) found in logcat"
else
  echo "RESULT: paired-device name ldah-admin@LAB-01 NOT found in logcat"
fi
if $UI texts 2>/dev/null | grep -q "ldah-admin@"; then
  echo "RESULT: paired-device name visible on screen"
fi

if [ "$FOUND" = "1" ]; then
  echo "RESULT: onboarding completed (LDAH_ONBOARD_OK found)"
  exit 0
else
  echo "RESULT: onboarding did NOT complete (LDAH_ONBOARD_OK not found within 120s)"
  exit 1
fi
