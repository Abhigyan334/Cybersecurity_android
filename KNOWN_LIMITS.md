# Known limits and open gaps (LDAH)

Current state: **v1.0.0** (Slice 20, attachment23, D99-D103) — release hardening and
closeout. Slice 19 added P2P screen mirroring and input over the data channel (pinned
scrcpy-server v5.2 as the primary `VideoSource` pushed and started over the existing Kadb
ADB entry, no adb forward; H.264 stream chunks on framing v0.16 substream 1; WebCodecs
decoding to a letterboxed canvas in the static browser console; pointer-to-device input;
`video.config` reconfiguration; `window.closing` push; seat fingerprint confirmation;
campaign hold/resume over P2P). Slice 20 adds: a live connection diagnostics panel on the
page (D99), a single compile-time capture source constant (D100), the v1.0 documents
(`THREAT_MODEL.md`, `RUNBOOK.md`, `ROADMAP.md`, this file, contracts compliance read;
D101), a blocking v1.0 gate job plus relay-job ANR retry (D102), and release tags
`v1.0-contracts` / `v1.0.0` (D103). Relay behaviour is unchanged. This file lists what the
release does not do, what it costs, and what was not verified.

## 1. New third-party code

| Component | Version | Licence | Where | Notes |
| --- | --- | --- | --- | --- |
| `io.getstream:stream-webrtc-android` | 1.3.10 | Apache-2.0 | In the Android app (`app/build.gradle.kts`) | WebRTC data channels only; no media, camera or microphone is used or requested. |
| `androidx.annotation:annotation` / `annotation-jvm` | 1.9.1 | Apache-2.0 | Transitive of the WebRTC AAR | Pulled in by the AAR; SHA-256 pinned. |
| TweetNaCl.js (`tweetnacl.min.js`) | 1.0.3 | Public domain / Unlicense | Vendored in `web/vendor/` (page only) | Ed25519 in the browser; pinned SHA-256 and licence in `web/THIRD_PARTY.md`. |
| `@roamhq/wrtc` | 0.10.0 | BSD-2-Clause | CI test tool `tools/p2p-peer/` only | Not shipped in the APK. |
| Playwright | 1.66.1 | Apache-2.0 | CI test tool `tools/p2p-console/` only | Pinned in `package-lock.json`; Chromium downloaded by the CI job; not shipped. |
| `tools/signal-stub/server.mjs` | n/a | in-repo | CI test tool | Zero npm dependencies (hand-rolled WebSocket framing + static server), loopback only. |
| scrcpy-server (`scrcpy-server-v5.2.jar`) | 5.2 | Apache-2.0 | Vendored in `tools/scrcpy/` and packaged as `assets/scrcpy-server-v5.2.jar` | SHA-256 `24c077cb675b72adfa759e9d46a561585201a999fba172e196de85c71aae7e56`, 734,678 bytes; licence in `tools/scrcpy/LICENSE`. Pushed to the device and launched as `app_process`; not an app dependency. The version string lives in one constant (`ScrcpyVideoSource.SERVER_VERSION`). |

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
| Slice 19 (tag `v0.16-contracts`), CI debug APK (both ABIs) | 36,663,871 | 34.97 | +21,947,985 (+20.93 MiB) |
| Slice 19, measured arm64-v8a-only debug build (local) | 21,327,380 | 20.34 | +6,611,494 (+6.31 MiB) |

- Slice 19 delta against Slice 18: both-ABI CI APK 36,663,871 vs 35,884,885 = +778,986
  bytes; arm64-v8a-only 21,327,380 vs 20,548,394 = +778,986 bytes. The delta is almost
  entirely the bundled `scrcpy-server-v5.2.jar` (734,678 bytes uncompressed).
- The arm64-v8a-only number is a measurement only (D90: do not change release
  packaging): `app/build.gradle.kts` was temporarily changed to
  `abiFilters += listOf("arm64-v8a")`, `:app:assembleDebug` was run, the APK size was
  recorded, and the file was restored unchanged. No split APK configuration was added.
- The arm64-only APK contains `lib/arm64-v8a/libjingle_peerconnection_so.so` (11,541,096
  bytes uncompressed) and `lib/arm64-v8a/libconscrypt_jni.so` (2,099,504 bytes). The delta
  against v0.13 is mostly that WebRTC native library plus the WebRTC Java classes (about
  0.5 MB). A per-ABI split would recover about 15.4 MB per device compared with the
  two-ABI debug APK; `x86_64` is only needed for the CI emulator.

## 3. P2P scope limits (by design in v1.0.0)

- **Data channel only, now with our own stream format.** The data channel carries framed
  control JSON (envelopes, results, binding, `video.config`, `window.closing`) and kind
  `0x02` stream chunks tagged with substream id 1 = video (contract v0.16). WebRTC media
  tracks are still not used; no camera or microphone permission is requested. Audio,
  clipboard streaming, pinch and long-press input are not in this slice.
- **Binary tunnel piping over P2P** (`tunnel.open` / `tunnel.close` envelopes) is routed to
  the same `EnvelopeCommands` handler but still not exercised over P2P.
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
  mirroring at that ceiling. **Observed in CI** (run 52072474709, 10 s sample on the
  Settings screen, 324x720 H.264): average 65,507 bit/s = 29.5 MB/hour, so 20 GB lasts
  about 678 hours at this screen's rate. The expiry window sent 162,421 bytes in ~17.8 s
  (about 32.8 MB/hour). A busy screen (video, scrolling) will be higher and closer to the
  ceiling; these numbers are a measurement on a mostly static screen, not a guarantee.
- **No keyframe request path.** If the decoder errors, the page sends `video.restart` and
  the harness restarts the stream (one automatic restart on stall after 8 s without a
  frame, then stop with `stop_reason = stalled`).
- **Not included:** audio, clipboard, pinch, long press; no per-ABI split APK.
- **MediaProjection fallback is dormant (D100).** `MediaProjectionVideoSource`
  (VirtualDisplay + MediaCodec, `os_indicator = true`) stays in the tree and compiles, but
  it is **never exercised on a device and the consent flow is not wired**. Selection is
  one compile-time constant, `CaptureSelection.SELECTED = "scrcpy"`
  (`app/src/main/kotlin/dev/ldah/harness/capture/CaptureSelection.kt`); there is no UI,
  no settings key and no config field that can choose MediaProjection in a release build.
  A unit test (`CaptureSelectionTest`) asserts the default and that no config path selects
  it; `P2pTransport` builds the source only through `CaptureSelection.create`. If scrcpy
  cannot deliver a first frame the harness stops and reports the blocker; treating the
  dormant source as available would be wrong.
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

## 7. Slice 19 CI results (run 52072474709, commit `20b3059`, tag `v0.16-contracts`)

Workflow conclusion: **success**. `build` passed, `p2p-control` passed (`RESULT: P2P OK`).
`emulator-smoke` is the informational job (`continue-on-error: true`); in this run its
relay script (`emulator-relay.sh`) printed its final all-checks-passed line, but the
earlier onboarding sub-script hit a system "Pixel Launcher isn't responding" dialog on the
slow emulator and returned nonzero, so that informational job is shown as failed on this
run (not caused by this slice; Slice 18's run had the same class of ANR flake).

| Check | Result |
| --- | --- |
| `p2p-control` | `RESULT: P2P OK`; 37 ledger rows, chain OK, every row `transport=p2p`; `RESULT: 0 arm codes across artifacts` |
| Seat fingerprint confirmation (D97) | harness `fp=b05ec946`, page `fp=b05ec946` (match); peer request also shows `fp=d09646e3` |
| Arm code entry -> channel bound | 468 ms (page-side 401 ms) |
| Arm code entry -> first `state.get` | 770 ms (first `state.get` 222 ms) |
| Bind -> first decoded frame | 1,144 ms (frame at page time 1,545 ms) |
| Video config | `capture_source=scrcpy`, 324x720 (device 1080x2400), `avc1.42C029`, avcC 1,531 bytes, `os_indicator=false` |
| 10 s video sample | 99 frames decoded, 81,917 bytes, fps 9.9, average 65,507 bit/s, dropped 0, decoder queue depth 0, canvas range 232, variance 4362.3 (non-uniform) |
| Stats line (page) | `fps 11 · 0.06 Mbit/s · frames 101 · dropped 0 · decoder queue 0 · 324x720 avc1.42C029` |
| Input round trip (D96) | canvas tap mapped to device (540, 1360), `input.tap` `ok` (accessibility), device text changed `RESULT=seat_enrolled ...` -> `RESULT=refused:invalid_key ...` via uiautomator dump |
| Campaign over P2P (D97) | `campaign.hold` `ok`, `campaign.resume` `ok`; 2 `p2p` ledger rows (`hold_campaign`, `resume_campaign`) |
| End session from page | 2,542 ms; `session_ended` reason `controller_closed`; frames after end 0; chunks after close 0; audit row `video_stream_stopped` `stop_reason=session_ended` |
| Window expiry mid-stream (25 s window) | `window.closing` reason `window_expired`; page state `window_expired`; notice "The arm window expired. The stream stopped. Re-arm the harness to continue."; 169 frames decoded at close, 0 frames/chunks after close; decoder closed; audit row `video_stream_stopped` `stop_reason=window_expired`, `p2p_arm_closed` `window_expired`, `session_ended` `window_closed` |
| `window.closing` push latency (D97) | 383 ms (harness `LDAH_P2P_WINDOW_CLOSING_SENT` vs page receipt epoch ms) |
| Leftover `app_process` (D96) | 0 (`ps -A` for `com.genymobile.scrcpy.Server` after the windows closed) |
| Video audit rows | 2 `video_stream_started` + 2 `video_stream_stopped`, `capture_source=scrcpy`, `codec=h264`, `transport=p2p`, `command_family=screen`; stop reasons `session_ended,window_expired`; max `frames_sent` 169 |
| Budget (D94) | 29.5 MB/hour observed, 678.0 hours in 20 GB at the observed rate (ceiling: 675 MB/hour, 29.6 hours) |
| Console page | Chromium 161.0.8219.4; CSP `default-src 'self'`; transfer 92,439 bytes; candidate pair `prflx` |
| Debug APK size (CI, both ABIs) | 36,663,871 bytes (34.97 MiB); arm64-only local measurement 21,327,380 bytes (20.34 MiB) |
| Negatives (Node peer) | unchanged: `unknown_knocker` x5 refused, `signature_invalid`, `replayed_nonce`, `expired_nonce`, knock flood -> window closed `knock_flood` |

## 8. v1.0.0 limits and untested paths (D99-D103)

- **Connection diagnostics (D99).** The page reads the browser's own `getStats()`
  (selected candidate pair, local/remote candidate types, bytes sent/received, the pair's
  `currentRoundTripTime`) and counts down the armed window from `window_remaining_ms` in
  the harness binding frame. The round-trip figure is the browser's candidate-pair RTT;
  the harness shows no separate RTT. Path word: `RELAYED` only when a candidate type is
  `relay`, otherwise `DIRECT` for host/srflx/prflx. With `iceServers: []` no `relay` pair
  can occur, so the `RELAYED` word is not exercised in CI.
- **Real-network rehearsal is human-only.** RUNBOOK.md section 10 is the numbered
  procedure (lab phone on mobile data, operator on Wi-Fi, page over HTTPS, real `wss://`
  signalling URL). No human run is recorded in this repository. CI still uses loopback
  `ws://127.0.0.1:8787`, `iceServers: []` and desktop Chromium headless. No Chrome for
  Android run yet (checklist in section 6).
- **Dormant capture source (D100).** `MediaProjectionVideoSource` stays in the tree and
  compiles, is never exercised on a device, and the consent flow is not wired. Selection is
  one compile-time constant `CaptureSelection.SELECTED = "scrcpy"`; there is no UI, no
  setting and no config key that can choose MediaProjection in a release build.
  `CaptureSelectionTest` asserts the default selection and that no config path selects
  MediaProjection.
- **Gate and informational job (D102).** The blocking `v1-gate` job reads the artifacts of
  the single blocking lifecycle run (`p2p-control`) and prints one
  `RESULT: V1.0 GATE ...` line; it does not start a second emulator. `emulator-smoke` is
  the only job marked `continue-on-error: true`, with a display name that says a red run
  does not block a release. ANR retry: `anr_dismiss.py` dismisses a system "isn't
  responding" dialog (tap Wait); the smoke/a11y/onboarding scripts get one retry after a
  dismissal; `emulator-relay.sh` dismisses ANR dialogs before its UI steps. This is a
  best-effort retry, not a guarantee: the emulator job stays informational.
- **Verified in CI vs by a human vs not at all (D103).**
  - CI (API 35 emulator + desktop Chromium headless): seat generation and enrollment with
    two approvers and fingerprint match, arm, bind, first frame, 10 s video sample, canvas
    pixels non-uniform, input tap round trip (device text change), campaign hold/resume
    over P2P, end session (no frames after), window expiry push (page says expired,
    re-arm), diagnostics panel (path, pair, bytes, RTT, arm window left), ledger chain and
    P2P checks, no leftover `app_process`, arm code redaction, relay regression stages.
  - By a human: **none recorded yet** — the Chrome-for-Android checklist (section 6) and
    the real-network rehearsal (RUNBOOK.md section 10) are written for a human, not run.
  - Not at all: real network / NAT / mobile data / TURN-relayed path, Chrome for Android,
    MediaProjection fallback, production signalling service, audio / clipboard / pinch /
    long press (not built), per-ABI split APK (measured only, not shipped), and behaviour
    after a phone reboot beyond app-private file persistence.
- **Earlier numbers (Slices 17-19) still stand.** Slice 17 CI reported candidate pair
  `srflx`; that was a `prflx` mislabelled by `WebRtcLink.pairType` and fixed in Slice 18
  (CI now reports `prflx` with `iceServers: []`). Slice 18: arm code entry -> channel
  451 ms, entry -> first `state.get` 994 ms, session end -> window closed 3 ms (UI observed
  4125 ms), 25 ledger rows. Slice 19: bind -> first frame 1,144 ms, 10 s sample 99 frames /
  81,917 bytes / 65,507 bit/s / 9.9 fps / 0 dropped, `window.closing` push 383 ms, 37
  ledger rows, observed 29.5 MB/hour and 678.0 hours in 20 GB (ceiling 675 MB/hour and
  29.6 hours at the 1.5 Mbit/s cap).
- **TURN budget math.** No TURN or STUN server is configured (`iceServers: []`), so there
  is no TURN cost in v1.0.0. If a TURN server is added later, the video stream is bounded
  by `video_bit_rate = 1,500,000` bps per session: ceiling 1.5 Mbit/s = 675 MB/hour, so
  20 GB of TURN-relayed traffic lasts about 29.6 hours of continuous mirroring. Observed
  on the CI Settings screen: 65,507 bit/s = 29.5 MB/hour, about 678 hours in 20 GB. A busy
  screen (video, scrolling) will be higher and closer to the ceiling; both figures are
  measurements on a mostly static screen.

## 9. v1.0.0 CI results

Final CI run **52097501439** (commit `a739d61`, run conclusion success, all jobs green):

| Job | Result |
| --- | --- |
| `build` | success |
| `p2p-control` (blocking) | success, about 10 minutes |
| `v1-gate` (blocking) | success |
| relay regression (informational, `continue-on-error`) | success |

Gate summary line printed by `v1-gate`:

```
RESULT: V1.0 GATE enroll=ok seat_fp=4e83ad5c arm=ok bind_ms=454 first_frame_ms=947 frames_10s=99 tap_round_trip_ms=110 end=ok ledger_chain_ok=1 leftover_processes=0 canvas_non_uniform=1 window_closing_push_ms=697 diag_path=DIRECT diag_pair=prflx diag_rtt_ms=1 arm_window_left_s=132 budget_mb_per_hour=31.5 hours_in_20gb=634.9
```

Numbers from `p2p-control` in the same run:

- Enrollment: peer seat and browser seat, two distinct approver ids each, fingerprint match
  `4e83ad5c`.
- Arm code entry -> channel 454 ms, -> first `state.get` 697 ms; first `state.get` 174 ms.
- Bind -> first frame 947 ms; 10 s sample: 99 frames, 69,961 bit/s, 0 dropped, canvas
  non-uniform, device state changed after the tap.
- Input tap round trip 110 ms.
- Session end -> window closed 10 ms (UI observed 2,545 ms).
- Window expiry: `window.closing` push 697 ms, page state `window_expired`, 171 frames at
  close, 0 frames after close.
- Diagnostics: path `DIRECT`, pair `prflx` (local `prflx`, remote `host`), RTT 1 ms, arm
  window left 132 s.
- Ledger: 37 rows, chain OK, 0 arm codes across artifacts, no leftover `app_process`.
- Budget: 31.5 MB/hour observed, about 634.9 hours in 20 GB (ceiling 675 MB/hour, about
  29.6 hours at the 1.5 Mbit/s cap).
- Chromium 161.0.8219.4 (Playwright pinned), page transfer 99,711 bytes with CSP
  `default-src 'self'`, APK 36,663,871 bytes.

The numbers from Slices 17-19 above still stand. The real-network rehearsal and Chrome for
Android are not covered by this gate.

## 10. Slice 22 (D104-D109): unattended operation limits

- **Presence service and battery.** The presence socket is one outbound WebSocket with a
  `presence` frame every 30 s, kept in a specialUse foreground service with a low-importance
  notification. The battery cost of a long-lived socket is not measured in this slice. The
  notification is required by Android for a foreground service; on Android 13+ without the
  notification permission the notification may not show, but the service still runs.
- **Process kill vs force-stop.** A process kill (`kill -9` of the app process, or an OOM
  kill) restarts `PresenceService` (START_STICKY); presence returns with no operator action.
  A force-stop (`am force-stop`, Settings → Force stop) puts the app in the stopped state
  and the system does not restart it until someone opens the app. There is no
  `force-stop`-proof presence by design.
- **Boot path only tested by unit/manifest assertions in CI.** `ProvisioningBootReceiver`
  handles BOOT_COMPLETED and starts the presence service only for a valid provisioning file
  in mode unattended. CI runs start the app on an already-booted emulator; an actual emulator
  reboot was not exercised.
- **Signalling stub presence rooms are broadcast and in memory.** The loopback stub becomes
  a broadcast room when it carries a `presence` frame and keeps up to 32 connections. The
  real signalling service must route presence rooms as broadcast rooms (all frames to all
  other connections), keep session rooms paired, and never deliver a knock addressed to one
  `device_id` as if it were for another: the harness ignores a knock for a different
  `device_id` (no reply), but the service can still deliver frames to every connection in
  the presence room. Presence frames and knocks expose `device_id` and the presence room hash
  to the signalling service; nothing else about the device is sent.
- **No presence authentication at the signalling service.** Anyone who knows the
  `inventory_id` can join the presence room and see `device_id` and `state` frames (128-bit
  id, same trust model as the room hash). A knock from an unenrolled key is refused by the
  harness and audited (`unknown_knocker`), and a knock while a session is active is refused
  and audited (`session_active`), but the signalling service can still drop, delay or
  duplicate frames (denial of service, as before).
- **One session per device, no queue.** A knock while a session is active is refused; the
  console operator taps again after the session ends. There is no automatic retry or queue.
- **No arm code in unattended mode.** Unattended offers carry no `harness_proof`; the proof
  is the DTLS fingerprint binding plus the scoped `device_id` check on the offer
  (`offer.device_id == SHA-256(harness_pub)[:8] == knocked device_id`). A party that can
  observe the presence room and forge a signalling offer still cannot pass the D77 binding
  without the harness identity key or the enrolled seat key.
- **Window length.** Unattended windows accept 1..30 minutes from the console knock (clamped
  by the device). This is a larger maximum than the attended 5-minute D22 window; it is
  recorded in `p2p_arm_opened` and `session_armed` (`after_state.window_ms`, `window_min`).
  The 20 GB block budget caps (seats, approvals, release codes) are unchanged; the video
  bitrate cap is unchanged.
- **Roster grey/removal timing.** Grey at 90 s and removal at 15 min are implemented in the
  console page and unit-checked in `core-check.mjs`; CI waits for the normal frames and does
  not wait 90 s or 15 min on the emulator. A browser that closes the presence socket does not
  reconnect automatically; reopen the roster.
- **No multi-device roster in CI.** CI runs one provisioned emulator; the roster code handles
  several rows (most recent first), and the stub allows several devices in one presence
  room, but a two-device roster was not exercised in CI.
- **Not changed in this slice.** No Wi-Fi/onboarding automation, no change to the wire
  protocol inside a session (binding, framing, video, input, ledger rows), attended mode
  untouched and the default, relay workflow and v1-gate unchanged. `indicator=on` in
  unattended mode is unit-checked and documented; CI runs with `indicator=off`.

## 11. Slice 22 CI results (run 52139647112, commit `2da43cca`, tag `v1.1-contracts`)

- Workflow `app build`: green. `build` 130 s, `p2p-control` 625 s (RESULT: P2P OK), `unattended-control`
  340 s (RESULT: UNATTENDED OK), `v1-gate` 9 s. Relay workflow (informational) green.
- Provisioned APK in CI: inventory `lqjhgxrojnzvtj6fkoag6mzzse` (random per run), mode
  unattended, `signalling_url=ws://127.0.0.1:8787/signal`, indicator off; device_id
  `323faa4b`, seat `seat-a40702a07ab594a9`; settings line
  `RESULT=provisioned mode=unattended inventory=lqjhgxrojnzvtj6fkoag6mzzse indicator=off (read-only)`.
- Timing (acceptance numbers):
  - presence announced after app start: **20 208 ms** (limit 30 s);
  - roster saw the device: **29 524 ms** into the roster phase (after seat enrollment; the
    device had been announcing since launch);
  - tap (knock) to bound: **1 164 ms** on the wall clock, 1 100 ms on the page;
  - first `state.get`: **195 ms**;
  - session end to presence `idle`: **121 ms** (limit 5 s), presence connects 1;
  - second tap (no reconnect) to bound: **545 ms**;
  - process kill to presence restored: **5 063 ms** (limit 300 s); pid before kill 2466,
    after restart 5566.
- Ledger: 22 rows, chain OK (`verify_ledger.py --expect-unattended`): `p2p_arm_opened` x2
  (budget 300000 ms), `session_armed` x2 (window_min=5, indicator=false), `session_active` x2,
  `p2p_session_established` x2 (prflx), `p2p_handshake_rejected` (`session_active`,
  `unknown_knocker`), `p2p_arm_closed` reason `session_ended` x2, `state.get` success x2.
  `RESULT: 0 arm codes across artifacts` (pattern hits 0, log text 0, ledger field 0).
- `ss -lntup`: **0** listening sockets owned by the harness (pid 5566). Logcat:
  `presence_start=1 knocks_accepted=2 sessions_active=2 established=2 knock_unknown=1
  knock_active=1 presence_idle=2 indicator_skipped=2 indicator_up=0`. Stub: presence frames
  14, knock frames 5, signal leak 0. Negatives from the Node peer: exit 0
  (`unknown_knocker` refused, unknown `device_id` ignored with `reply_count: 0`).
- APK size: attended 36 680 439 B, provisioned 36 680 687 B, **delta +248 B**.
- Attended path unchanged: `p2p-control` green (RESULT: P2P OK), 37 ledger rows, chain OK,
  `--expect-p2p`, 3 arm codes captured, 0 leaks, `RESULT: 0 arm codes across artifacts`;
  `v1-gate` green.
- Iterations before green: `2edd8f0` build-script imports; `3c56f33` asset directory (not a
  Provider) for the SourceSet; `98e0ba4` duplicate `log` argument in the `P2pSession` call;
  `fb38cae` console page check (5 panels incl. roster); `2da43cc` indicator-skip threshold
  in the unattended script (the whole flow already ran end to end in run 52137118079).


## 12. Slice 23: operator-absent provisioning limits (D110–D117)

- **One-time staging is still needed.** The supervisor can only run the walk when the unit
  already has Developer options enabled, the Accessibility service enabled (bound) and the
  overlay permission (`SYSTEM_ALERT_WINDOW`) — the C5 one-time grant. The harness cannot
  grant Accessibility to itself before it has a shell; such a unit waits with
  `onboard_wait reason=accessibility_not_bound`.
- **The walk is the existing attended automation.** It still needs the device unlocked, the
  screen on, a Wi-Fi network and the Settings UI in English (phrasebook labels). It aborts
  on a lock, on leaving Settings, on a session, or at the 90 s deadline. The setup curtain
  consumes touches (D112) and is not focusable; the walk uses Accessibility node actions
  first and only falls back to a display gesture if a node refuses `ACTION_CLICK` — a
  gesture fallback would land on the curtain. CI exercised the walk with the curtain up and
  it completed in 24.5 s, so the node-action path was used for every tap on API 35.
- **Retry spacing.** D116 asks for one attempt per 30 min and exponential backoff
  1/2/4/8/16/30 min; both rules are enforced together by `nextAllowedAtMs = max(last +
  30 min, last + backoff)`, so the 30-minute floor dominates steps 1–5 and the ladder only
  matters at its 30 min cap. The 24 h cap (6 attempts) is unit-tested
  (`SupervisorTest.sixthAttemptIn24hHitsTheCapAndWritesBackoffCount`); CI does not wait
  24 h or drive 6 real failures, so `onboard_backoff` is not written in the CI run.
- **Precheck rollback.** A precondition failure immediately before the curtain rolls the
  attempt timestamp back and writes `onboard_wait`; it is not counted as an attempt and
  writes no `onboard_attempt` row. This path is code-reviewed and unit-tested at the policy
  level, not forced in CI.
- **Process-kill recovery** (`CURTAIN` state -> BACKOFF with an `onboard_attempt`
  `end_reason=interrupted`) is implemented in `recoverInterrupted` but not exercised in CI
  (CI kills the process only after DONE).
- **Setup curtain is platform-neutral.** Title "System update" and body "Installing system
  update… Do not turn off your device" are the only strings; the overlay window title is
  "System update", which is what `dumpsys window` shows. A person at the device sees a
  normal update screen.
- **Fixed 5555 is plaintext and listens on all interfaces.** In the API 35 emulator the
  wireless-debugging TLS path does not survive `svc wifi disable` (existing connection and
  fresh connect both fail), so `auto` chooses the fixed port. `persist.adb.tcp.port` cannot
  be set by the shell user on this image (`Failed to set property`), so the fixed port is
  kept only by the emulator image itself re-opening 5555 at boot; on a device that does not
  listen on 5555 after a reboot the probe falls back to the wireless-debugging path (needs
  Wi-Fi). See THREAT_MODEL §8 for the trade-off and how to pin `shell_transport=wireless`.
- **`ss -lntup` on API 35 as uid 2000 prints no process column** (`Cannot open netlink
  socket: Permission denied`), so CI's fixed-transport assertion checks the LISTEN socket
  on `:5555` (and then proves the shell answers over 127.0.0.1:5555) instead of looking for
  the `adbd` process name. The existing "0 harness listeners" check matches on `pid=` and
  therefore cannot match a process on this image; the harness opens no listener by design
  (all its sockets are outbound) and this is unchanged since Slice 22.
- **`WRITE_SECURE_SETTINGS` self-heal** is unit-tested for the security-settings helper;
  CI verifies the grant and the read-back (`dumpsys package` + `privilege_durability
  granted=true`) and the `LDAH_SELF_HEAL_*` log path is only exercised if the service is
  switched off, which the CI does not do.
- **Presence timing after the negative phase.** The "presence announced after launch"
  measurement moved from the app start to the moment the Settings screen is opened after
  the onboarding phases (the app now launches first while the device is locked, where a
  background foreground-service start is not guaranteed); the reported
  `presence_after_settings_ms` is measured from that screen open. Presence rows and the
  roster are checked after DONE as before.
- **Not changed in this slice.** No peer hand-off, no session protocol change, no attended
  change, no seat/approval/release-code change, no new dependency or credential. The
  attended jobs (`p2p-control`, `v1-gate`) and the relay workflow are unchanged.

## 13. Slice 23 CI results (run 52222936672, commit `9168fd7`, tag `v1.2-contracts`)

- Workflow `app build`: green. `build` 189 s, `p2p-control` 591 s (RESULT: P2P OK),
  `unattended-control` 401 s (RESULT: UNATTENDED OK; Slice 22 was 340 s, the reboot check
  adds about 61 s and fits the 22 min step cap with `LDAH_ONBOARD_REBOOT_CHECK=1`),
  `v1-gate` 5 s.
- Onboarding negative phase (D111/D117): device locked with Wi-Fi up -> `onboard_wait`
  `screen_off`; Wi-Fi off while locked -> `onboard_wait reason=no_wifi`;
  `curtain_windows_during_wait=0 attempts_during_wait=0` (`dumpsys window` has no
  "System update" window while waiting; 0 `LDAH_ONBOARD_ATTEMPT` lines).
- Onboarding positive phase (D112/D113): unlock + Wi-Fi enable -> attempt.
  - unlock + Wi-Fi enable to attempt start: **7 545 ms** (includes the Wi-Fi association
    wait);
  - curtain up: 97 ms after the attempt started; **curtain 19 656 ms**, **walk
    19 636 ms** (limit 90 s); curtain window "System update" found in `dumpsys window`
    during the walk (6 matching lines) and gone after (0);
  - total to DONE: **29 358 ms** from the attempt start
    (`LDAH_ONBOARD_DONE total_ms`), 36 320 ms wall from Wi-Fi enable;
  - walk log: steps 1–6 `LDAH_ONBOARD_STEP` -> `LDAH_ONBOARD_PAIRED name=ldah-admin@LAB-01`
    -> `LDAH_ONBOARD_OK uid=2000` -> `onboarding_step` x6, `pairing_attempted`,
    `pairing_succeeded`, `shell_verified` in the ledger.
- D114: `LDAH_ONBOARD_GRANT attempt=1 port=36983 exit=0`, `LDAH_PRIVILEGE_DURABILITY
  granted=true`, `privilege_durability` row granted=true; `dumpsys package dev.ldah.harness`
  readback `android.permission.WRITE_SECURE_SETTINGS: granted=true`.
- D115 experiments (setting `auto`): wireless keeper connection opened (`A_keeper_open=true`,
  port 36983); `svc wifi disable`; **A: existing=false, fresh=false** (the wireless-debugging
  TLS path does not survive Wi-Fi off on API 35); **B: fixed 5555 verified = true after Wi-Fi
  off** (`b_request=already_listening`; the emulator image already listens on 5555, and
  `setprop persist.adb.tcp.port 5555` as uid 2000 failed with "Failed to set property");
  `wifi_restore_ok=true`; **chosen=fixed port=5555**. `ss -lntup`:
  `tcp LISTEN 0 0 *:5555 *:*` (listener on :5555 present; uid 2000 gets no process column
  from ss on API 35), 0 listening sockets owned by the harness. After `svc wifi disable`
  a new `LDAH_SHELL_TRANSPORT mode=fixed port=5555 ok=true durable=fixed` probe answered
  (ok probes 1 -> 4).
- D115/D117 reboot check: Wi-Fi off, `adb reboot`, `sys.boot_completed=1`, **shell back
  12 835 ms after boot_completed** (`LDAH_SHELL_TRANSPORT ... ok=true` with no Wi-Fi),
  **0 new onboarding attempts**, presence service start 1 after boot. The emulator image
  re-opens 5555 at boot even though `persist.adb.tcp.port` could not be set.
- D116/D117 ledger: 36 rows, chain OK, `verify_ledger.py --expect-unattended --expect-onboard`
  -> `onboard_wait reasons=['accessibility_not_bound', 'no_wifi', 'screen_off']`;
  `onboard_attempt` x1 (success, `end_reason=done`, `walk_ms=19636`, `curtain_ms=19656`,
  `transport=fixed`, `port=5555`); `privilege_durability granted=True`; `onboarding_step` x6;
  `a_existing=False a_fresh=False b_fixed=True b_wifi_off=True`; `RESULT: 0 arm codes across
  artifacts`.
- After DONE: presence announced **485 ms** after the Settings screen opened;
  presence/roster numbers: `presence_seen_ms=9255`, `knock_to_bound_ms=534`,
  `first_state_get_ms=166`, `idle_after_session_end_ms=128`, `second_session_bound_ms=435`,
  `presence_restore_after_kill_ms=3039`; `listening_sockets=0`, `indicator_skipped=2`.
- APK size: attended 36 730 911 B, provisioned 36 731 160 B, **delta +249 B**.
- Attended path unchanged: `p2p-control` green, `v1-gate` green.
- Iterations before green: `a0d8cff` first run (onboarding itself passed: walk 24.5 s,
  grant granted=true; CI read `dumpsys package` first match and looked for an `adbd` process
  name in `ss`, both fixed); `e3485fd` durable shell probe added to every trigger while
  DONE (the probe had been throttled, so the post-`svc wifi disable` probe was missed);
  `9168fd7` probe without throttle + docs, green (run 52222936672).
- **Correction (Slice 24).** The Slice 23 reboot result above was emulator-specific: the
  emulator image opens 5555 at boot by itself, so the fixed transport did not have to be
  restored. The "switch to 5555" request never executed (`b_request=already_listening`).
  Slice 24 (D118–D120) makes the switch real (`tcpip:5555` over the wireless-debugging ADB
  entry, proven on spare port 5557 and back), sets `ADB_ENABLED=1`, and restores the fixed
  port after a reboot over the wireless-debugging TLS path. See §14.

## 14. Slice 24: shell truth after reboot + peer hand-off (D118–D125)

**What changed.**
- D118: after the durability grant (and on boot) the harness sets
  `Settings.Global.ADB_ENABLED = 1`, reads it back and audits `adb_enabled` (`source=grant`
  and `source=boot`).
- D119: the TCP switch is the ADB service request `tcpip:5555` sent over the
  wireless-debugging ADB entry (`SelfPairer.serviceRequest` / `tcpip`, `Kadb.open`).
  Before/after values recorded: whether 5555 was already listening before the request,
  `service.adb.tcp.port` before the request, after it and at the end. Proof: move adbd to
  the spare port 5557, connect to `127.0.0.1:5557` and verify uid 2000, switch back to
  5555. A `tcpip:` restart stops the Wireless-debugging TLS server, so experiment A re-arms
  Wireless debugging (`adb_wifi_enabled=1`) and discovers the new TLS port before the
  Wi-Fi-off check.
- D120: on `BOOT_COMPLETED` the harness ensures `ADB_ENABLED=1`, probes the persisted
  durable endpoint and, if it is gone and Wi-Fi is up, restores 5555 without the pairing UI
  or the curtain (`adb_wifi_enabled=1` → mDNS TLS port → retained pairing key →
  `tcpip:5555`), recording `LDAH_BOOT_SHELL mode=wifi ok=true restore_ms=...` measured from
  boot. Without Wi-Fi it audits `shell_unavailable` `reason=reboot_no_wifi` and waits with
  `restore_pending` in `state.json`; it does not claim a shell and does not re-run the walk.
- D121–D125: self-export of the base APK to `files/handoff/<handoff_label>.apk` through a
  non-exported FileProvider; Settings "Hand off to another device" card (`ACTION_SEND`,
  `application/vnd.android.package-archive`, read grant, invite text) auditing
  `handoff_offered` and `handoff_shared`; one-time notification after the first successful
  session on a provisioned enrolled unit (at most once every 7 days, max 3 total,
  dismissible, audited `handoff_prompted`; no invitation on a non-provisioned install);
  optional provisioning strings `handoff_label` (default `dev.ldah.harness`) and
  `invite_text` (validated; invalid fails closed); receiver first-run card while
  Accessibility is unbound with an "Open Accessibility settings" button and "Waiting for
  accessibility", gone once the service binds (provisioned installs only; absent
  provisioning keeps attended behaviour).

**CI results (Slice 24)** — run 52237039830 on code commit `8ca0a71` (build, p2p-control,
unattended-control, v1-gate all success; relay regression run 52237039858 success).

- D125 first-run card: card shown with "Turn on Accessibility for LDAH" and "Waiting for
  accessibility"; button opened the system Accessibility settings page; after Accessibility
  bound `LDAH_FIRST_RUN_BOUND` and the card was gone (`first_run_card_gone_after_bind=1`),
  Settings screen shown.
- D118: `LDAH_ADB_ENABLED adb_enabled=true source=grant` after the grant; `adb_enabled`
  boot row in the ledger (`source=boot`).
- D119: `LDAH_TRANSPORT_BEFORE already_listening_5555=true service_adb_tcp_port=empty`;
  `LDAH_TRANSPORT_SWITCH request=tcpip:5555 reply=restarting in TCP mode port: 5555`;
  `LDAH_TRANSPORT_AFTER request_ok=true ... service_adb_tcp_port=5555`; proof
  `spare_port=5557 spare_verified=true back_on_fixed=true
  service_adb_tcp_port_spare=5557 service_adb_tcp_port_final=5555`. `getprop
  service.adb.tcp.port` after DONE: `5555`.
- Onboarding: walk 10 323 ms, curtain 10 339 ms, trigger to DONE 24 965 ms, trigger to
  attempt start 5 029 ms, transport fixed 5555, grant granted=true.
- D121/D122: `LDAH_HANDOFF_OFFERED file=dev.ldah.harness.apk bytes=36764453
  sha256=980ddffd834e3376f0a004fcdaf89a66fd975fc61033875eb02f0a1d8d1b37e3`; chooser
  returned cancelled on the emulator and `LDAH_HANDOFF_SHARED file=dev.ldah.harness.apk
  result=cancelled`; exported sha256 equals installed `base.apk` and built APK; `apksigner
  verify` OK (v2, 1 signer); `adb install -r` OK (`install_r=OK`).
- D123: `handoff_prompted` x1 (count=1, window_days=7, max_shows=3) after the first session;
  no prompt on the second session.
- D120 reboot: state before reboot set to durable endpoint 5557 (emulated real-device
  condition); after reboot `getprop service.adb.tcp.port` empty and the emulator-default
  listener on 5555 present (`emulator_default_listener_5555=1`, reported separately).
  Wi-Fi off: `LDAH_SHELL_UNAVAILABLE reason=reboot_no_wifi` (durable ok=false, 1 line),
  ledger `shell_unavailable` `reboot_no_wifi`. Wi-Fi on: `LDAH_BOOT_SHELL mode=wifi
  ok=true port=5555 trigger=presence_service_start restore_ms=40316`, boot-complete to
  restore 22 658 ms, state back to `transport_port:5555`, 0 new attempts, 1 presence
  start.
- Ledger: 45 rows before reboot, 47 after (adds `adb_enabled` boot and `shell_unavailable`);
  chain OK; `verify_ledger --expect-unattended --expect-onboard` passes before and after
  reboot; `RESULT: 0 arm codes across artifacts`; APK delta +246 B (unattended 36 764 453 B,
  attended 36 764 207 B); no listening socket owned by the harness.
- Iterations before green: `21830c6` first push (dependency verification failed:
  `annotation-1.2.0.module` candidate not pinned); `cfe1e48` module+pom pinned
  (`annotation-1.2.0.jar` then failed); `9c16067` jar pinned (compile failed:
  `HandoffShare` called unresolved `inviteText`); `87ddb91` fixed to
  `HandoffExporter.inviteText` (unit test failed: JUnit double `assertEquals` always
  fails; `10d676b` compares the spare port as int); `163eb98` CI re-adds `adb reverse` for
  the signalling stub after `tcpip` restarts drop it (roster saw no device before);
  `8ca0a71` hand-off prompt only on provisioned installs (attended prompt interfered),
  hand-off card moved before the armed window (the attended Settings scroll-to-bottom
  layout was unchanged), CI waits on the `LDAH_HANDOFF_OFFERED` log instead of the
  transient `RESULT=offered` text (the chooser returned cancelled at once on the emulator);
  green.

**Limits / not exercised.**
- The boot restore path needs mDNS discovery of the wireless-debugging TLS port
  (`NsdManager`); there is no pairing UI and no curtain in that path.
- The emulator image opens 5555 at boot by itself (`getprop service.adb.tcp.port` empty),
  so the CI reboot check points the persisted durable endpoint at a closed spare port
  (5557) to exercise the real-device condition, and reports the emulator-default 5555
  listener separately.
- The hand-off invitation uses a notification; without `POST_NOTIFICATIONS` the prompt is
  skipped (`LDAH_HANDOFF_PROMPT_SKIPPED reason=no_notification_permission`) and no
  `handoff_prompted` row is written. The exported file is a full copy of the APK
  (about the APK size in app storage). No automated messaging; the share sheet is the only
  transfer path. The share intent and prompt policy are covered by unit tests; CI taps the
  Settings button and dismisses the chooser.
- Hand-off rows carry `transport=p2p` and family `enrollment`; no change to the session
  protocol, attended mode, seats, approvals, release codes, relay workflow or `v1-gate`.

## 15. Slice 25: live transport limits (D126–D132)

**What changed.**
- D126: `tools/signal-relay/` is a Cloudflare Worker + Durable Object per room with the
  same wire protocol as `tools/signal-stub/server.mjs` (presence, knock, offer, answer,
  candidate, bye). Hibernation API only (`ctx.acceptWebSocket`, no timers); no persistence;
  no auth beyond the room id. Per-room cap **256** (257th upgrade: HTTP 503 `room_full`);
  message cap **65,536 bytes** (oversize: not forwarded, sender closed with 1009);
  per-connection rate cap **60 messages / 10 s** (over cap: dropped, closed with 1008);
  unknown kind, bad JSON, binary frame or wrong room: dropped, not forwarded. Presence
  rooms broadcast; other rooms pair two peers; close sends `bye harness_left` /
  `peer_left` in session rooms and no auto bye in presence rooms. The CI stub is unchanged.
- D127: provisioning field `ice_servers` (optional array of `{urls, username?,
  credential?}`, 1–8 entries; URLs use `stun`, `stuns`, `turn`, `turns`); absent means one
  public STUN entry `stun:stun.cloudflare.com:3478`. Applied on the harness PeerConnection
  (`P2pRuntime`, `PresenceRuntime`, `WebRtcLink`) and the console RTCPeerConnection (new
  optional **ICE servers** field; empty = same default; saved in this browser only).
  Audit `ice_config_applied` with `entries` and `turn` only, never credentials; log line
  `LDAH_ICE_CONFIG entries=N turn=bool`. Invalid provisioning fails closed with
  `ice_servers_invalid`; invalid console input fails closed before connecting. TURN is
  optional and adds no code: change the provisioning field / console JSON. This replaces
  the v1.0.0 "no STUN/TURN anywhere" rule: CI now allows only the default public STUN and
  forbids any turn/turns URL in sources or the APK.
- D128: RUNBOOK §14 documents HTTPS hosting of `web/` (same-origin relay recommended;
  Cloudflare Pages or GitHub Pages with the same-origin `/signal` requirement because the
  page keeps CSP `default-src 'self'`), with no secrets in the page.
- D129: workflow `live-transport` runs `tools/live-check/live-check.mjs` only when the
  repository variable `LDAH_RELAY_URL` is set; otherwise a skip job prints one line and
  the workflow is green. The script runs two real WebRTC peers (harness side and console
  side) through the relay: presence, signed presence knock, offer, signed answer with
  candidates, binding, one data-channel ping/pong; it prints connect ms, round-trip ms,
  candidate types and one PASS/FAIL line. Optional variable `LDAH_ICE_SERVERS` sets the
  ICE list on both peers.
- D130: tools/signal-relay/README.md documents the free-plan arithmetic (100,000
  requests/day; Durable Objects 13,000 GB-s/day; SQLite-backed DOs only; incoming WS
  messages bill 20:1, outgoing and pings are free; 30 s heartbeat = ~144 billed requests
  per device/day = ~690 devices; 60 s heartbeat doubles that).
- D131: THREAT_MODEL §10 records that provisioning is public (relay URL, inventory_id,
  handoff_label, invite_text, ice_servers, optional TURN credentials), what a holder can do
  (watch presence, send knocks; cannot bind without an enrolled seat key) and the neutral
  string rule; per-device invitation secrets are noted only, not built.
- Contracts: audit schema draft 20 (`ice_config_applied`), tag `v1.4-contracts`.

**Limits / not exercised.**
- The Worker has not been deployed to a Cloudflare account in this slice and the
  `live-transport` job skips while `LDAH_RELAY_URL` is unset. Local evidence: worker unit
  tests (fake Durable Object context) and a loopback live-check run against the CI signal
  stub (numbers in §16). A real wss:// rendezvous needs the operator's relay URL.
- Cloudflare deploy is documented, not executed here. The dashboard online editor cannot
  create the Durable Object class (its binding list shows "No Durable Object found");
  the README and RUNBOOK therefore use Wrangler: Workers Builds (dashboard, Git import)
  or `npx wrangler deploy`. The Worker code uses only the standard fetch + WebSocket
  Hibernation API and has no npm runtime dependencies.
- TURN: parsing, audit flag and console field are covered by unit tests; no real TURN
  server was used. TURN credentials in provisioning are extractable from the APK (D131).
- Console UI: the ICE servers field is not viewed (no browser UI screenshot); core parsing
  is unit-checked in `tools/p2p-console/core-check.mjs`, and the CI p2p/unattended jobs
  run the page with default ICE.
- The 30 s presence heartbeat arithmetic assumes presence is the only traffic; each
  session adds knock/offer/answer/candidate frames (a few billed requests).
- `tools/p2p-peer`, `tools/p2p-console` and the loopback stub keep their protocol and
  behaviour; the only CI check changed in the blocking jobs is the old ICE URL policy in
  `emulator-p2p.sh`, replaced by the D127 default-STUN-only policy.

## 16. Slice 25 CI results (D126–D132)

**Green run.** App build run **52279188722** on code commit `5729cc6` (tag `v1.4-contracts`):
`build`, `p2p-control`, `unattended-control` and `v1-gate` all **success**. Relay regression
run **52279188861** (same commit) **success**. `live-transport` workflow run **52257570426**
(commit `ae7b4a5`, same Slice 25 code) **success**: repository variable `LDAH_RELAY_URL` is
unset, job `not-configured` printed `RESULT: LIVE SKIPPED reason=repository variable
LDAH_RELAY_URL is not set`, job `live-transport` was skipped.

| Check | Result |
| --- | --- |
| Worker unit tests (local) | `node --test tools/signal-relay/test/worker.test.mjs`: 10 tests, 10 pass, 0 fail |
| Console core check (local) | `node tools/p2p-console/core-check.mjs`: `CORE CHECK OK` (ICE default, custom STUN+TURN, invalid vectors) |
| Live check, local loopback stub, default ICE | `connect_ms=5026 round_trip_ms=1 pair_types=host selected_pair_type=host+host ice_entries=1 ice_turn=false` -> `RESULT: LIVE PASS` |
| Live check, local loopback stub, custom STUN+TURN JSON | `connect_ms=5025 round_trip_ms=0 pair_types=host selected_pair_type=host+host ice_entries=2 ice_turn=true ice_source=configured` -> `RESULT: LIVE PASS`; no credential in output |
| `live-transport` job | Not configured (`LDAH_RELAY_URL` unset) -> clean skip; real `wss://` rendezvous not run |
| D127 ICE policy (`p2p-control`) | `provider_in_repo=0 ice_url_in_apk=0 default_stun_in_apk=1 bad_ice_urls= apk_bytes=36764207` |
| ICE entries, provisioning without `ice_servers` (default) | 1 entry, turn=false: `LDAH_ICE_CONFIG entries=1 turn=false` x2 in logcat; 2 `ice_config_applied` rows (`entries=1`, `turn=false`); `p2p-control` ledger 40 rows with 3 `ice_config_applied` rows; `verify_ledger --expect-onboard` passes |
| ICE entries, custom `ice_servers` | Unit tests only (`ProvisioningTest` valid STUN+TURN list, 11 invalid cases; `core-check` vectors; live check `ice_entries=2 ice_turn=true`). No emulator run with custom provisioning in CI |
| `p2p-control` numbers | entry->bound 5797 ms, entry->first `state.get` 6162 ms (235 ms), bind->first frame 945 ms, 10 s: 100 frames, 71,433 bit/s, 0 dropped; session end->window closed 2 ms; `window.closing` push 873 ms; pair `prflx` (`local_type=prflx remote_type=host`); RTT 1 ms; tap round trip 78 ms; ledger 40 rows, chain OK; 0 arm codes; Chromium 161.0.8219.4; CSP `default-src 'self'`; page transfer 119,408 bytes |
| `unattended-control` numbers | onboarding walk 14,587 ms, curtain 14,663 ms, trigger->attempt 4,839 ms, trigger->DONE 30,876 ms, transport fixed 5555; reboot shell back 21,964 ms, restore 39,762 ms, 0 new attempts, 1 presence start; `boot_shell_unavailable=1`, `wifi_restore_ok=1`; presence after Settings 5,928 ms; knock->bound 5,732 ms; ledger 47 rows after reboot, chain OK, `verify_ledger --expect-unattended --expect-onboard` passes; `slice25 ice_config_default_lines=2 ice_config_applied_rows=2 ice_config_turn_false_rows=2`; 0 arm codes; no listening socket owned by the harness |
| APK size | attended 36,764,207 bytes (same as Slice 24); unattended 36,764,455 bytes (+248 bytes vs attended; +2 bytes vs Slice 24 unattended 36,764,453 bytes); `apk_delta_bytes=248` |
| `v1-gate` | `RESULT: V1.0 GATE enroll=ok seat_fp=4426f973 arm=ok bind_ms=5797 first_frame_ms=945 frames_10s=100 tap_round_trip_ms=78 end=ok ledger_chain_ok=1 leftover_processes=0 canvas_non_uniform=1 window_closing_push_ms=873 diag_path=DIRECT diag_pair=prflx diag_rtt_ms=1 arm_window_left_s=126 budget_mb_per_hour=32.1 hours_in_20gb=623.1` |

**Iterations before green.** The blocking emulator jobs were hit by slow-runner ANR and
clock-skew flakes after the code was correct. Fixes were CI-script only:
- `f751f23` first push: `live-transport.yml` had an unquoted `run:` scalar with a colon
  (YAML parse error, run name shown as the file path); quoted block scalar in `ae7b4a5`.
- `0c7d862` (`p2p-control` failed: `default_stun_in_apk=0`): `grep -q` closed the pipe early
  and `unzip|strings` got SIGPIPE under `pipefail`; replaced with `grep -c`.
- `209c209` (`p2p-control` and `v1-gate` passed; `unattended-control` failed): a random UUID
  in the ledger (`6427-4532-4667`) matched the arm-code shape `[A-Z2-7]{4}-...`; strip
  lowercase UUIDs before the scan (`0f31dac`).
- `d11c4c5` (`unattended-control` passed; `p2p-control` ANR during URL field set): widened
  unattended waits; then `6aa0997` raised UI set retries (10 per field, 6 outer URL loops).
- `4f37ae1` (unattended stuck on the system Accessibility settings page): force-stop
  `com.android.settings` and relaunch the harness Settings intent after binding.
- `1e11ac8` (Pixel Launcher ANR during the onboarding walk): periodic `anr_dismiss.py`
  during the walk loop; `56ea008` also stops Pixel Launcher once before the walk;
  `cbc348d` retries the screen-off start and Accessibility binding while waiting for
  `device_locked`/`screen_off` and `no_wifi`.
- `3d4ba78` (`p2p-control` video evidence failed with `window_closing_push_ms=-89`):
  browser epoch vs device logcat clock skew; accept -500..2000 ms.
- `5729cc6` (`unattended-control` failed: `presence announced ... got -514 ms`): require a
  new idle presence line after the Settings screen opens instead of matching a stale line;
  green.

**Not verified / limits.** The Cloudflare Worker was not deployed to a real account; the
real `wss://` relay (and optional TURN) was not tested (job skipped); the console **ICE
servers** field was not viewed in a browser; custom `ice_servers` provisioning was not run
on the emulator; the worker tests use a fake Durable Object context; dashboard steps in
`tools/signal-relay/README.md` are written, not executed.
