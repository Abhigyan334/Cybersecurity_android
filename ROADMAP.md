# LDAH roadmap

v1.0.0 closes the operator story: enroll a seat, arm a window, connect over a data
channel, see the screen, tap, end the session, verify the ledger. This file lists the
v1.1 queue in order and records what "cloud sync" means now.

## v1.1 queue (in order)

1. **Doorbell / remote arming.** Let an enrolled seat request that the device arm a
   window (the device-side indicator still goes up, the operator on the device still
   confirms, and the 5-minute cap and single-use arm code stay). Today arming is only an
   explicit on-device action on the harness Settings screen.
2. **Device list and multi-device.** A list of enrolled lab devices with their seats,
   state and last-seen time, and one operator console driving several devices without
   guessing which harness is on which arm code. Today the operator types an arm code for
   one device.
3. **Media browser.** Browse photos/media on the lab device through the existing shell
   and scope gate (read-only first, audited), so an operator does not need a separate tool.
4. **Screenshots and fixtures.** On-demand screenshot capture and named fixture sessions
   (allow-listed pages, blank/update/low-battery) as first-class session types.
5. **Sensor probes.** Read sensor availability and values through audited probe commands
   for lab device characterization.
6. **Text and notification capture.** Capture visible text / notification content inside
   an armed session, with explicit scope and audit rows (no credential values).
7. **OEM tables.** Phrasebooks/label tables for the Settings screens and notification
   layouts of the lab phone models, so onboarding and probes do not depend on the AOSP
   strings.
8. **Pinch and long-press.** Multi-pointer gestures (pinch/zoom) and long-press on the
   mirror canvas, mapped to device input and authorized by the same scope gate.
9. **Per-ABI APK split.** Ship arm64-v8a separately (about 15 MB smaller on device than
   the two-ABI debug APK); x86_64 stays for the CI emulator. v1.0.0 ships one two-ABI
   debug APK.
10. **WASM decoder fallback.** A software H.264 decoder fallback for browsers without
    WebCodecs `VideoDecoder`, so mirroring works on older browsers; today the page shows a
    clear "no VideoDecoder" message and everything else still works.

## "Cloud sync" in LDAH

The original brief's "cloud sync" now means: **the console pulls device state and the
audit ledger during a session** (command results on the page, ledger rows pulled and
verified off-device after a session). There is **no background sync and no cloud server**:
LDAH has no hosted backend. The harness writes to its own on-device ledger, the browser is
a static page, and the only always-on infrastructure is a signalling service the operator
configures (WebSocket relay of SDP/ICE only; it never stores commands or video).

## Done in v1.0.0 (for reference)

- Harness: enrollment, onboarding, P2P transport (WebRTC data channels), armed windows,
  per-arm codes, seats with two-approver enrollment/removal, scrcpy video over the data
  channel, input commands, campaign hold/resume over P2P, audit ledger with hash chain.
- Operator console: static page (seat key, connect, live mirror canvas, input, diagnostics
  panel, audit tail), CSP `default-src 'self'`, no server.
- CI: blocking lifecycle run (`p2p-control`) + v1.0 gate line, informational relay
  regression job, build + unit tests.
- Not in v1.0.0: audio, clipboard, pinch, long press, multi-device, background cloud sync,
  doorbell, media browser, per-ABI split, WASM decoder.
