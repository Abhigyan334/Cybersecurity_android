#!/usr/bin/env bash
# Emulator job driver (D42 rung 2, D44, D46, D55). Runs every script that exists and
# reports a nonzero status if any failed. The job is informational (continue-on-error).
set -uo pipefail

cd "${GITHUB_WORKSPACE:-.}"
mkdir -p artifacts

rc=0
for name in emulator-smoke emulator-a11y-probe emulator-onboarding emulator-probe emulator-relay; do
  script=".github/scripts/$name.sh"
  [ -f "$script" ] || continue
  echo "=== running $script ==="
  bash "$script" || rc=1
done
exit $rc
