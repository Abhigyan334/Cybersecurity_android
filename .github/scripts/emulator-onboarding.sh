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

say "seed a valid enrollment record with asset_tag LAB-01 before the app process starts (D47c, D52 A)"
# D52: EnrollmentStore validates the record at process startup (HarnessApplication), so the
# record must exist before any app process starts. The smoke launch already started one;
# force-stop it first.
adb shell am force-stop dev.ldah.harness
sleep 1
echo "process after force-stop: $(adb shell pidof dev.ldah.harness 2>/dev/null | tr -d '\r')"
# Valid against enrollment.schema.json (draft 5): all required fields, TEST_TARGET class.
RECORD='{"enrollment_id":"11111111-1111-4111-8111-111111111111","device_id":"emulator-5554","asset_tag":"LAB-01","device_class":"TEST_TARGET","campaign_id":"campaign-ci","lab_networks":[{"ssid":"LabNet"}],"enrolled_at":"2026-01-01T00:00:00Z"}'
printf '%s' "$RECORD" | adb shell "run-as dev.ldah.harness sh -c 'mkdir -p files/enrollment; cat > files/enrollment/record.json'"
echo "record.json: $(adb shell run-as dev.ldah.harness cat files/enrollment/record.json 2>&1 | tr -d '\r')"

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
echo "guardrails at process start (D52):"
adb logcat -d -s LdahGuardrails:I 2>/dev/null | tail -5 || true

say "settle the emulator and dismiss any system ANR dialog (boot flake)"
# The boot-time Pixel Launcher ANR dialog can cover Settings during step 1. Dismiss it
# with its "Wait" button (host-side view only; the app itself never touches it).
CLEAN=0
for _ in $(seq 1 20); do
  if $UI texts 2>/dev/null | grep -q "isn't responding"; then
    echo "ANR dialog present; tapping Wait"
    $UI tap-text "Wait" 8 >/dev/null 2>&1 || true
    CLEAN=0
    sleep 3
  else
    CLEAN=$((CLEAN + 1))
    [ "$CLEAN" -ge 2 ] && break
    sleep 4
  fi
done
echo "settle done: clean=$CLEAN"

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
  # D102: a late system ANR dialog over the onboarding screens is dismissed (tap Wait).
  python3 .github/scripts/anr_dismiss.py 2>/dev/null | grep -q dismissed && echo "dismissed a system ANR dialog during onboarding" || true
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

say "audit ledger written by the app, pulled off-device (D52 B)"
adb shell run-as dev.ldah.harness cat files/audit/ledger.jsonl > artifacts/onboarding-ledger.jsonl 2>/dev/null || true

say "off-device re-verification of the pulled ledger (D52 B: chain + D50 ledger read)"
VERIFIED=0
if [ -s artifacts/onboarding-ledger.jsonl ] && python3 .github/scripts/verify_ledger.py artifacts/onboarding-ledger.jsonl --expect-onboarding; then
  VERIFIED=1
else
  echo "(ledger file missing, unreadable, or verification failed)"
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

if [ "$FOUND" = "1" ] && [ "$VERIFIED" = "1" ]; then
  echo "RESULT: onboarding completed (LDAH_ONBOARD_OK found) and pulled ledger verified off-device"
  exit 0
elif [ "$FOUND" = "1" ]; then
  echo "RESULT: onboarding completed but the pulled ledger FAILED off-device verification"
  exit 1
else
  echo "RESULT: onboarding did NOT complete (LDAH_ONBOARD_OK not found within 120s)"
  exit 1
fi
