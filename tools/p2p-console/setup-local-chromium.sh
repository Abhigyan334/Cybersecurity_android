#!/usr/bin/env bash
# Slice 21 (CI cycle time): prepares a private library sysroot for Playwright Chromium in this
# VM. The VM has no root and no desktop libraries, so this downloads Ubuntu packages and
# extracts them under $SYSROOT (no system install, nothing in the repository). Run through
# tools/p2p-console/pre-check.sh; safe to call again (it reuses an existing sysroot).
set -euo pipefail

SYSROOT="${1:-${LDAH_PW_SYSROOT:-/tmp/ldah-pw-sysroot}}"
WORK="$SYSROOT/apt"
DEBS="$SYSROOT/debs"
ROOT="$SYSROOT/root"
mkdir -p "$WORK/lists/partial" "$WORK/archives/partial" "$DEBS" "$ROOT" "$SYSROOT/fc-cache"
: > "$SYSROOT/dpkg-status"

APT_OPTS=(
  -o "Dir::State::lists=$WORK/lists"
  -o "Dir::State::status=$SYSROOT/dpkg-status"
  -o "Dir::Cache::archives=$DEBS"
  -o "Dir::Cache::pkgcache=$WORK/pkgcache.bin"
  -o "Dir::Cache::srcpkgcache=$WORK/srcpkgcache.bin"
)

if [ ! -f "$WORK/lists/lock" ] || [ -z "$(ls -A "$WORK/lists" 2>/dev/null | grep -v partial)" ]; then
  echo "setup-local-chromium: fetching Ubuntu package lists"
  apt-get "${APT_OPTS[@]}" update >/dev/null
fi

echo "setup-local-chromium: downloading Chromium runtime packages"
apt-get "${APT_OPTS[@]}" -o APT::Get::Download-Only=true --download-only install -y \
  libglib2.0-0t64 libnss3 libnspr4 libatk1.0-0t64 libatk-bridge2.0-0t64 libdbus-1-3 \
  libx11-6 libxcomposite1 libxdamage1 libxext6 libxfixes3 libxrandr2 libgbm1 libxcb1 \
  libxkbcommon0 libasound2t64 libatspi2.0-0t64 libcups2t64 libpango-1.0-0 libcairo2 \
  libfontconfig1 libfreetype6 fontconfig-config fonts-dejavu-core >/dev/null

echo "setup-local-chromium: extracting packages into $ROOT"
for d in "$DEBS"/*.deb; do
  dpkg-deb -x "$d" "$ROOT" 2>/dev/null || true
done

cat > "$SYSROOT/fonts.conf" <<EOF
<?xml version="1.0"?>
<!DOCTYPE fontconfig SYSTEM "urn:fontconfig:fonts.dtd">
<fontconfig>
  <dir>$ROOT/usr/share/fonts</dir>
  <cachedir>$SYSROOT/fc-cache</cachedir>
</fontconfig>
EOF
echo "setup-local-chromium: ready at $SYSROOT"
