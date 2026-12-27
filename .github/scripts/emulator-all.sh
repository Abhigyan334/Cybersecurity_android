#!/usr/bin/env bash
# Emulator job driver (D42 rung 2, D44, D46, D55). Runs every script that exists and
# reports a nonzero status if any failed. The job is informational (continue-on-error).
# D102 (Slice 20): the ANR-prone scripts (smoke, a11y probe, onboarding) get one retry after
# a system "isn't responding" dialog is dismissed; emulator-relay.sh dismisses ANR dialogs
# itself before each UI step.
set -uo pipefail

cd "${GITHUB_WORKSPACE:-.}"
mkdir -p artifacts

dismiss_anr() {
  timeout 30 python3 .github/scripts/anr_dismiss.py 2>/dev/null | grep -q dismissed && echo "(dismissed a system ANR dialog)" || true
}

# Slice 21 (CI cycle time): bound each script so a broken wait fails in minutes, not tens
# of minutes. The 22-minute emulator step cap stays as the backstop.
script_limit() {
  case "$1" in
    emulator-smoke) echo 90 ;;
    emulator-a11y-probe) echo 90 ;;
    emulator-onboarding) echo 180 ;;
    emulator-probe) echo 120 ;;
    emulator-relay) echo 600 ;;
    *) echo 300 ;;
  esac
}

rc=0
for name in emulator-smoke emulator-a11y-probe emulator-onboarding emulator-probe emulator-relay; do
  script=".github/scripts/$name.sh"
  [ -f "$script" ] || continue
  echo "=== running $script ==="
  attempts=1
  case "$name" in
    emulator-smoke | emulator-a11y-probe | emulator-onboarding) attempts=2 ;;
  esac
  ok=0
  for attempt in $(seq 1 "$attempts"); do
    dismiss_anr
    if timeout "$(script_limit "$name")" bash "$script"; then ok=1; break; fi
    echo "=== $script failed (attempt $attempt); dismissing system ANR dialogs and retrying once (D102) ==="
    dismiss_anr
    if [ "$name" = "emulator-onboarding" ]; then
      # A failed onboarding attempt left its rows in the device ledger; clear it so the
      # retry starts at seq 1 and the D50 ledger read can verify again.
      adb shell run-as dev.ldah.harness rm -f files/audit/ledger.jsonl >/dev/null 2>&1 || true
    fi
    sleep 3
  done
  [ "$ok" = "1" ] || rc=1
done
exit $rc
