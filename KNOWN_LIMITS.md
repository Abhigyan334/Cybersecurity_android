# Known limits and open gaps (LDAH)

Current state: Slice 18 (attachment21, D83-D90) — P2P is the real path (normal Settings
flow, foreground service, system-overlay indicator, per-arm code, local seat enrollment),
a static browser console (`web/`), campaign hooks over P2P, and the `p2p-control` CI job
with the Node peer (negative cases) plus headless Chromium (console). Relay behaviour is
unchanged and stays the default. This file lists what the slice does not do, what it
costs, and what was not verified.

## 1. New third-party code

| Component | Version | Licence | Where | Notes |
| --- | --- | --- | --- | --- |
| `io.getstream:stream-webrtc-android` | 1.3.10 | Apache-2.0 | In the Android app (`app/build.gradle.kts`) | WebRTC data channels only; no media, camera or microphone is used or requested. |
| `androidx.annotation:annotation` / `annotation-jvm` | 1.9.1 | Apache-2.0 | Transitive of the WebRTC AAR | Pulled in by the AAR; SHA-256 pinned. |
| TweetNaCl.js (`tweetnacl.min.js`) | 1.0.3 | Public domain / Unlicense | Vendored in `web/vendor/` (page only) | Ed25519 in the browser; pinned SHA-256 and licence in `web/THIRD_PARTY.md`. |
| `@roamhq/wrtc` | 0.10.0 | BSD-2-Clause | CI test tool `tools/p2p-peer/` only | Not shipped in the APK. |
| Playwright | 1.66.1 | Apache-2.0 | CI test tool `tools/p2p-console/` only | Pinned in `package-lock.json`; Chromium downloaded by the CI job; not shipped. |
| `tools/signal-stub/server.mjs` | n/a | in-repo | CI test tool | Zero npm dependencies (hand-rolled WebSocket framing + static server), loopback only. |

- ABIs shipped: `arm64-v8a` and `x86_64` only (`ndk.abiFilters` in `app/build.gradle.kts`);
  `armeabi-v7a` and `x86` native WebRTC libraries are excluded from the APK.
- Every new artifact (AAR, `.module`, `.pom`, the two `androidx.annotation` artifacts) has
  a SHA-256 pin in `gradle/verification-metadata.xml`; the build keeps dependency
  verification on.

## 2. APK size (debug APK, same toolchain, local builds)

| Build | Bytes | MiB | Delta vs v0.13 |
| --- | --- | --- | --- |
| v0.13 baseline (`HEAD` 87089c5, tag `v0.13-contracts`), `:app:assembleDebug` | 14,715,886 | 14.03 | - |
| Slice 17 (`v0.14-contracts`), `:app:assembleDebug` (both ABIs) | 35,863,640 | 34.20 | +21,147,754 (+20.17 MiB) |
| Slice 18 (this tree), `:app:assembleDebug` (both ABIs, local) | 35,911,330 | 34.25 | +21,195,444 (+20.21 MiB) |
| Slice 18, measured arm64-v8a-only debug build | 20,548,394 | 19.60 | +5,832,508 (+5.56 MiB) |

- The arm64-v8a-only number is a measurement only (D90: do not change release
  packaging): `app/build.gradle.kts` was temporarily changed to
  `abiFilters += listOf("arm64-v8a")`, `:app:assembleDebug` was run, the APK size was
  recorded, and the file was restored unchanged. No split APK configuration was added.
- The arm64-only APK contains `lib/arm64-v8a/libjingle_peerconnection_so.so` (11,541,096
  bytes uncompressed) and `lib/arm64-v8a/libconscrypt_jni.so` (2,099,504 bytes). The delta
  against v0.13 is mostly that WebRTC native library plus the WebRTC Java classes (about
  0.5 MB). A per-ABI split would recover about 15.4 MB per device compared with the
  two-ABI debug APK; `x86_64` is only needed for the CI emulator.

## 3. P2P scope limits (by design in this slice)

- **Control plane only.** The data channel carries framed control JSON (envelopes,
  results, binding). `tunnel.open` / `tunnel.close` envelopes are routed to the same
  `EnvelopeCommands` handler, but binary tunnel piping over P2P has not been exercised.
  The mirror is a placeholder in the console ("mirror not wired yet (Slice 19)").
- **No media.** No audio/video tracks, camera or microphone permission. WebRTC is used
  only for an ordered, reliable data channel labelled `ldah/ctrl` with no compression.
- **Normal path needs three preconditions.** Arming is refused (fail closed, on-device
  message, `LDAH_P2P_ARM_REFUSED reason=...`) when: no signalling URL is configured (no
  default exists; `wss://host[:port][/path]`, or `ws://127.0.0.1[:port][/path]` only),
  no active enrolled seat exists (or several exist and no seat id was entered), or the
  overlay permission (`SYSTEM_ALERT_WINDOW`) is missing. The debug activity and debug
  config store are gated by developer options (`files/devoptions/options.json`, debuggable
  builds only) and are not used by the normal flow or by CI.
- **Signalling transport security.** The normal path has no token: the signalling stub
  sees SDP, ICE candidates and the hashed room id (never envelopes or commands). `wss://`
  uses the Android platform TLS trust store (no certificate pinning). The arm-keyed
  `harness_proof` on the offer stops a party that only knows the room id (the signalling
  service) from impersonating the harness identity key. A hostile signalling service can
  still deny service (drop or delay frames, close sockets).
- **Seat enrollment is local and trust-on-paste.** The browser generates the keypair; the
  operator copies the 52-character base32 public key + 4-character checksum onto the
  harness. The checksum catches typos, not a malicious substitution: the operator must
  compare the key fingerprint/short checksum out of band. Enrollment and removal need two
  distinct approver ids on the harness; the requester (`device-operator`) cannot approve.
  There is no key rotation, expiry or remote revocation list.
- **Seat seed lives in the browser profile.** IndexedDB in the Chromium profile holds the
  seed; export is shown once (32-byte seed as 52 base32 characters) and never logged. Anyone with access
  to that browser profile can act as the seat. The CSP `default-src 'self'` and the
  absence of inline script or CDN code limit injection risk in the page, but a
  compromised browser profile or extension is outside the threat model.
- **No Chrome for Android run yet.** D88 targets Chrome for Android and desktop Chromium;
  the `p2p-control` CI job runs pinned desktop Chromium (headless) on the runner. Chrome
  for Android on a real phone has not been tried (GAP).
- **Arm code visibility.** While ARMED the per-arm code is shown on the system-overlay
  indicator and on the Settings screen (needed for entry); it is 60 bits, single use, lives
  with the window only, and is never logged, audited, written to disk or put in an
  artifact. A shoulder-surfer who reads it during the window and is an enrolled seat can
  bind first; the operator sees ACTIVE with the seat fingerprint. Five failed knocks close
  the window early (`knock_flood`); the failed-knock counter resets with each new window.
- **One session per arm code, no rejoin.** D83: the window ends with the session
  (`session_ended`), the signalling socket closes and the indicator goes down. A new
  session needs a new window and a new arm code. A consumed arm code is refused
  (`arm_consumed` on the harness path; no offer after the window closed).
- **Non-trickle ICE, no STUN/TURN configured.** Ice servers are empty
  (`iceServers: []`) everywhere; no STUN or TURN URL is baked into the app, the page, the
  tools or the APK (CI checks). A successful pair with empty ice servers is `host` or
  `prflx` (peer-reflexive). The Slice 17 CI "srflx" was a `prflx` mislabelled by
  `WebRtcLink.pairType`; it now reports `prflx` separately and logs local/remote types
  (`LDAH_P2P_CANDIDATE_PAIR`). `srflx` only appears when a STUN server is configured and
  reachable. There is no relay (TURN) path in CI.
- **Verified in CI vs unit-tested only.** CI (`p2p-control`) drives the normal path on the
  API 35 emulator: Node peer negative cases (unknown knocker, wrong key, replay, expired
  nonce, knock flood) and the static console in headless Chromium (seat generation in
  IndexedDB, enrollment with two approvers, arm code entry, channel, `state.get`, denied
  `app.uninstall`, session end closing the window, consumed-code reconnect refused).
  Numbers from the green run are in section 4. Covered by JVM unit tests only
  (`P2pSessionTest`, `SeatEnrollmentTest`, `ArmedWindowTest`, `TransportCoreTest`,
  `ArmCodeTest`): campaign hooks over P2P
  (`campaign.hold` / `campaign.resume` / `release.challenge`), seat removal/revocation
  rows, denial path, checksum-mismatch rejection, malformed framing and binding matrices,
  the 5-minute clamp, and replay of an answer carrying another nonce.
- **Emulator/CI limits.** The CI job uses the API 35 `google_apis` x86_64 emulator with
  `-gpu swiftshader_indirect`; WebRTC ICE runs between the emulator and the Node peer /
  Chromium on the runner. The emulator reaches the host stub through
  `adb reverse tcp:8787 tcp:8787` at `ws://127.0.0.1:8787` (the only non-wss URL the
  validator accepts); the console page is served from the same loopback origin
  (`http://127.0.0.1:8787/`). No real-LAN, NAT, mobile-network or TURN path was tested;
  no real phone was used. If the emulator cannot complete ICE in CI, the job fails and the
  result is reported as a GAP.
- **Test tool deviations.** The signalling stub and the Node peer's WebSocket client are
  hand-rolled (zero runtime dependencies); they implement only RFC 6455 text frames,
  masking, ping/pong and close for the loopback stub, not a general WebSocket stack.
- **Private keys in CI.** `gen-config.mjs` writes per-run Ed25519 seeds (peer seat and a
  rogue key) into `artifacts/p2p-peer-config.json` (mode 0600); that file is not uploaded
  as an artifact and is not committed. The browser seat seed stays in the ephemeral CI
  Chromium profile (`/tmp/ldah-console-profile`). The arm code is read from the Settings
  screen into `/tmp/ldah-arm-code` (mode 600), removed after use, and scanned for across
  artifacts, ledger, logcat, signal log, repo sources and the APK (`RESULT: 0 arm codes
  across artifacts`). There is no run token in the normal path.

## 4. Slice 18 CI results (run 52060311652, commit `c5a6f86`, tag `v0.15-contracts`)

All three jobs passed: `build`, `emulator-smoke` (relay regression) and `p2p-control`
(`RESULT: P2P OK`).

| Check | Result |
| --- | --- |
| Arm code entry -> channel bound (console, wall clock) | 451 ms |
| Arm code entry -> first `state.get` result | 994 ms |
| First `state.get` (request -> result, page) | 520 ms |
| Session end -> armed window closed (harness logcat) | 3 ms (UI observed 4125 ms) |
| Ledger | 25 rows, chain OK, every row `transport=p2p` |
| Arm codes in artifacts / ledger / logcat / signal log / repo / APK | 0 (`RESULT: 0 arm codes across artifacts`, 2 codes captured) |
| Chromium (headless, Playwright 1.66.1) | 161.0.8219.4 |
| CSP header | `content-security-policy: default-src 'self'` |
| Console page transfer, one load | 69,578 bytes in 5 files (`index.html` 3933, `console.css` 1662, `tweetnacl.min.js` 32110, `console-core.js` 10476, `console.js` 21397) |
| Candidate pair | `type=prflx local_type=prflx remote_type=host`; `iceServers: []`; no STUN/TURN URL in repo or APK |
| Negatives (Node peer) | `unknown_knocker` x5 refused (no offer), `signature_invalid`, `replayed_nonce`, `expired_nonce` (after 30,164 ms), knock flood after 5 failed knocks -> window closed `knock_flood`, harness left the room |
| Console session | `state.get` ok; `app.uninstall` denied `approval_required`; session end -> window closed `session_ended`; reconnect with the consumed code: no offer (refused) |
| Debug APK size (CI artifact, both ABIs) | 35,884,885 bytes (34.23 MiB); arm64-only measurement in section 2 |

## 5. Investigations (report only, no code change in this slice)

- **Kadb 2.1.4 public APIs** beyond `shell`/`sync`: `Kadb(host, port, ...)`, `open(String)`
  (any adb service string, e.g. `localabstract:...`), `supportsFeature`, `openShell`,
  `openPtyShellSession`, `push`/`pull`/`openSync`, `install`/`uninstall`, `execCmd`/
  `abbExec`, `root`/`unroot`, `tcpForward(localPort, remotePort)` (TCP port mapping only;
  no tcp-to-localabstract helper). `AdbProtocol` constants are public; `AdbConnection`,
  `AdbReader` and `AdbWriter` exist, but there is no host adb-server protocol (it connects
  directly to adbd). A tcp->localabstract forward would need the adb server protocol or
  `adb forward` itself, not Kadb.
- **API 35 `appops set <pkg> PROJECT_MEDIA allow`**: not verified on the emulator in this
  slice (no CI probe was added). It is expected to gate the MediaProjection consent
  dialog/app-op, but the status-bar cast/recording chip is a SystemUI indicator that this
  app-op does not remove; verify on the API 35 image before relying on it. Recorded as an
  open GAP; no capture code was added.

## 6. Slice 19 limits (D91-D98): mirroring and input over P2P

- **scrcpy version and source.** Pinned `scrcpy-server-v5.2.jar` (SHA-256 in
  `tools/scrcpy/SHA256SUMS`, Apache-2.0), version string `5.2` in one constant. The stream
  parser in `ScrcpyV52Parser.kt` is matched to the v5.2 sources; upgrading the server means
  re-reading the source and updating the parser and `tools/scrcpy/`.
- **Video budget (D94).** `max_size = 720` px (longest edge), `video_bit_rate = 1,500,000`
  bps ceiling, `max_fps = 15`. Frames over the fps ceiling are dropped, never queued;
  non-keyframes are dropped when the channel `bufferedAmount` is high. At the 1.5 Mbit/s
  ceiling the stream is about 675 MB per hour; 20 GB lasts about 29.6 hours of continuous
  mirroring at that ceiling. **Observed** numbers from CI (avg bitrate, MB/hour and hours in
  20 GB) are recorded after the CI run in the Slice 19 report. This is a screen stream, not
  a metered-cost estimate; the display content (mostly static UI) usually gives a much
  lower average than the ceiling.
- **No keyframe request path.** If the decoder errors, the page sends `video.restart` and
  the harness restarts the stream (one automatic restart on stall after 8 s without a
  frame, then stop with `stop_reason = stalled`).
- **Not included:** audio, clipboard, pinch, long press; no per-ABI split APK.
- **MediaProjection fallback is not active.** `MediaProjectionVideoSource` (VirtualDisplay +
  MediaCodec, `os_indicator = true`) exists behind `VideoSource` and compiles, but the
  harness does not select it in this slice and the consent flow is not wired. It is used
  only if scrcpy cannot deliver a first frame; if both fail, the harness stops and reports the
  blocker. Untested on the emulator: treating it as available would be wrong.
- **Chrome-for-Android manual checklist (D97).** Not automated in CI (headless desktop
  Chromium only). On a real Android phone with Chrome:
  1. Enroll the browser seat from the phone, open the console page in Chrome for Android.
  2. Confirm the seat fingerprint on the harness Settings screen equals the fingerprint on
     the page before entering the arm code.
  3. Connect, confirm a live picture in the canvas (letterboxed, no stretch) and the stats
     line (fps, bitrate, dropped, decoder queue depth).
  4. Tap and swipe on the canvas and confirm the device reacts at the mapped point.
  5. Wait for the armed window to expire during a live stream: the page must say the window
     expired and needs re-arming within about 1 s, and no further frames may appear.
  6. Close the tab mid-stream; the harness must log `video_stream_stopped` and leave no
     `app_process` behind.
  7. Optional: deny/disable WebCodecs or use an old Chrome; the page must show a clear
     "no VideoDecoder" message instead of a blank canvas.
