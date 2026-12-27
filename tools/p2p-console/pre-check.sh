#!/usr/bin/env bash
# Slice 21 (CI cycle time): local pre-push check for the p2p console page in this VM.
# Run before pushing: bash tools/p2p-console/pre-check.sh
# It runs core-check.mjs and loads web/index.html in headless Chromium (Playwright pinned)
# to catch console.js or page errors. It does NOT replace the CI emulator run.
set -euo pipefail
cd "$(dirname "$0")/../.."

SYSROOT="${LDAH_PW_SYSROOT:-/tmp/ldah-pw-sysroot}"
if [ ! -f "$SYSROOT/fonts.conf" ] || [ ! -d "$SYSROOT/root/usr/lib/x86_64-linux-gnu" ]; then
  echo "pre-check: preparing local Chromium libraries in $SYSROOT (one time)"
  bash tools/p2p-console/setup-local-chromium.sh "$SYSROOT"
fi

export LD_LIBRARY_PATH="$SYSROOT/root/usr/lib/x86_64-linux-gnu:$SYSROOT/root/lib/x86_64-linux-gnu${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
export FONTCONFIG_FILE="$SYSROOT/fonts.conf"

node tools/p2p-console/core-check.mjs
node tools/p2p-console/pre-check.mjs
