# ws-scrcpy-web reduced profile (D21, D33 fallback, D57, D61)

Slice 9 (D57) runs ws-scrcpy-web behind the relay's per-device ADB tunnel so the emulator
screen appears in a web page. D21 requires the reduced profile: mirror-only, its ADB shell
and file manager disabled, mDNS scan disabled, login on, HTTPS, `frame-ancestors` set to
the eventual controller origin, one operator session per device, loopback bind.

## Pin

- Upstream: `https://github.com/bilbospocketses/ws-scrcpy-web`
- Commit: `e5eb76e10194aa6396a6b250169e3bad283a9abc` (tag `v0.5.13`)
- The CI build step clones that commit into `ws-scrcpy-web/` (gitignored), applies
  `ldah-reduced-profile.patch` with `git apply`, stages the vendored scrcpy-server seed,
  and runs `npm ci` + `npm run build`. Node.js 24 is required by upstream.

## Version bumps are a migration (D62)

The patch is tied to the pinned commit `e5eb76e10194aa6396a6b250169e3bad283a9abc` (v0.5.13).
A ws-scrcpy-web version bump is now a migration, not a routine change:

1. update the pin in the workflow build step and in `tools/ws-scrcpy-web/README.md`;
2. re-apply `ldah-reduced-profile.patch` to the new commit (fix hunks that no longer apply)
   and record any change in the patch and in this README;
3. run `npx tsc --noEmit` in the patched checkout;
4. re-run the CI stream check: `tools/ws-scrcpy-web/capture.mjs` (frame + `scrcpyServer`
   check) and `tools/relay/controller.mjs` (controller page: device listed, first media
   frame, overlay tap increments `TAPS`, End session, Tools panel checks);
5. re-check the overlay mapping constants in `relay/web/controller.js` (`TOOLBAR_PX`,
   video rect) against the new embed layout.

The v0.5.13 pin was last verified with the full CI stream check in run 51913996358
(D61/D63: controller page stream frames, overlay tap, Tools panel, scrcpy observation).

## PHASE0-01 result (D33)

Upstream v0.5.13 has **no configuration switch** for: mirror-only (input/control), the ADB
shell, the file manager, mDNS/network scanning, one session per device, or the listen
address. Its config reference documents only ports, TLS, `frameAncestors`, `allowedHosts`,
`installMode`, `firstRunComplete`, `allowRemoteAdmin`, `dependenciesPath`, `adbPath` and
scan tuning. The server registers the shell (`RemoteShell`), the file manager
(`FileListing`) and the scan WebSocket unconditionally, forwards browser control messages
to scrcpy-server, and calls `server.listen(port)` with no host.

D33 fallback: patch it and record the patch under `tools/`. The patch is
`ldah-reduced-profile.patch`, applied to the pinned commit at CI build time. The server
config and API are untouched.

## What the patch changes

- `src/server/ScrcpyConnection.ts`
  - mirror-only: `onSocketMessage` drops every browser -> server message, so channel 2
    (control: touch, keys, clipboard) never reaches the device;
  - one operator session per device: a second stream WebSocket for a serial that already
    has an active session is closed with `4005` and reason
    `[LDAH] one operator session per device`; the serial is released with the session.
- `src/server/index.ts`: does not register `RemoteShell` (ADB shell) or `FileListing`
  (file manager); does not register the `/ws-scan` path handler (mDNS scan).
- `src/server/api/DeviceDiscoveryApi.ts`: `POST /api/devices/scan` and
  `GET /api/devices/scan/subnet` answer `403`.
- `src/server/api/CapabilitiesApi.ts`: `/api/capabilities` reports `shell: false`,
  `shellReason: "disabled in the LDAH reduced profile"`.
- `src/server/services/HttpServer.ts`: the HTTP and HTTPS listeners bind `127.0.0.1`
  only.
- `src/server/security/frameGuard.ts` + `src/server/security/originGuard.ts` (D61):
  `isFrameAncestorOrigin(origin)` returns true when the request origin is one of the
  configured `frameAncestors` origins; `isRequestAllowed` accepts it. The embed document
  is served from the ws-scrcpy origin, so its own stream WebSocket is same-origin; this
  patch lets a request that carries the frame-ancestor origin (the relay origin) pass
  too.

## What stays configuration (no patch)

- Login on: `POST /api/users` first-user lockdown (with the per-instance token cookie
  from a document GET on loopback) sets the admin password and enables sign-in. The CI
  script then logs in through `POST /api/auth/login`.
- HTTPS: a per-run self-signed certificate at `<dataRoot>/tls/cert.pem` and `key.pem`
  (`openssl req -x509 ...`, SAN `IP:127.0.0.1, DNS:localhost`). Production uses a real
  certificate on the server host (D27); the harness only trusts the relay certificate.
- `frame-ancestors`: `config.json` `frameAncestors: ["https://127.0.0.1:8443"]` in CI, the
  relay origin that serves the controller page (D61). Response header:
  `Content-Security-Policy: frame-ancestors 'self' https://127.0.0.1:8443`. A deployment
  with a separate controller origin sets that origin instead.
- `config.json` seeds `webPort`, `httpsPort`, `firstRunComplete: true`,
  `installMode: "user"`; `WS_SCRCPY_NO_BROWSER=1` and `WS_SCRCPY_SKIP_BOOT_LATEST=1` stop
  the browser open and the boot version lookups.

## CI dependency pre-population (workflow build step)

ws-scrcpy-web's DependencyManager can pre-populate its documented dependencies folder
(`DEPS_PATH`, default `./dependencies`). The workflow build step fills it before the run:

- `dependencies/node/bin/node` -> symlink to the runner's Node 24 binary;
- `dependencies/adb/` -> the bundled adb (Google platform-tools release, unzipped);
- `seed/scrcpy-server/scrcpy-server` -> staged by `node scripts/stage-seed-scrcpy-server.mjs`
  (the app promotes the seed at boot).

With `WS_SCRCPY_SKIP_BOOT_LATEST=1` the app then starts without dependency downloads.

## CI helper scripts

- `device-list.mjs` (D57 step 3): connects the multiplexed device-list WebSocket
  (`/?action=multiplex`) with the instance token and session cookies, creates the `GTRC`
  channel (`CreateChannel` frame: type 4, channel id uint32 LE, 4 code bytes), reads
  `RawStringData` frames (type 32) with JSON `devicelist` / `device` messages, and prints
  `LDAH_SCRCPY_DEVLIST {...}` with `ok`, `device`, `listed` (exit 0 when the relay tunnel
  endpoint is listed). A direct `/?action=goog-device-list` WebSocket is refused with
  close `4002 Unsupported request`: the server registers `DeviceTracker` only on the
  multiplexer.
- `capture.mjs` (D57 steps 3-5): opens the login page, signs in, opens
  `/embed.html?device=<serial>&codec=h264&audio=false&keyboard=false&maxSize=1024&secure=true`
  (`secure=true` is required: the embed page builds a `ws://` URL by default and the HTTPS
  listener only accepts `wss://`; CI finding, run 51887478785), counts decoded
  frames (a `VideoDecoder` wrapper installed before page scripts), writes the page
  screenshot, and prints `LDAH_SCRCPY_CAPTURE {...}` with `connected`, `frames`, `shot`,
  `scrcpyServer` (as soon as frames arrive, while the stream is live: bundled adb
  `shell ps -A -o USER,PID,NAME,ARGS`, then `ps -A -o USER,PID,NAME` plus
  `/proc/<pid>/cmdline` for each `app_process` pid; records user, pid and line containing
  `com.genymobile.scrcpy.Server` — the Android 15 kernel comm is `app_process` and plain
  `ps -A` truncates NAME when stdout is a pipe), `psError`, `psCandidates` (matching
  `scrcpy|app_process` rows when no exact match), `deviceUptimeSec` (`/proc/uptime` at frame
  time). Exit 0 only when frames were decoded and the screenshot was written.

- `controller.mjs` (D61, in `tools/relay/`): drives the relay controller page in
  Playwright Chromium. Signs in on ws-scrcpy-web (8444) first, then on the relay page
  (8443) with the operator token; checks the device is listed; opens the session; waits
  for the embed iframe and counts decoded frames (`VideoDecoder` wrapper installed in
  every frame); clicks the touch overlay at the point given by
  `window.__ldahController.mapDeviceToClient(x, y)` for the tap target from the
  uiautomator dump; reads the chip result; ends the session and waits for the session
  section to hide; prints `LDAH_CONTROLLER_DRIVER {...}`; exit 0 only if all checks pass.

Both import `@playwright/test` / `ws` from the ws-scrcpy-web checkout's own
`node_modules` (`WSSW_DIR`).

## D61 CI result (run 51905940580)

frame-ancestors header: `Content-Security-Policy: frame-ancestors 'self' https://127.0.0.1:8443`.
The controller page embedded `https://127.0.0.1:8444/embed.html?...` and decoded 5 frames
(`connected · h264 · 316x704`). The overlay tap at device `(540, 1320)` produced
`input.tap {x:540, y:1320}`, `status: ok`, `implementation: accessibility`; the device
dump changed `TAPS=0` -> `TAPS=1`; `End session` hid the session section and the ledger
has `session_started` -> `session_ended` for `session_id=0034c4e2-...`. The patched
upstream type-checks with `npx tsc --noEmit` (exit 0).
