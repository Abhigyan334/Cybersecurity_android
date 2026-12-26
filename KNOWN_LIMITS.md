# Known limits and open gaps (LDAH)

Current state: Slice 17 (attachment20, D72, D74-D82) — P2P transport seam and authenticated
WebRTC data channel, control plane only. Relay behaviour is unchanged and stays the
default. This file lists what the P2P slice does not do, what it costs, and what was not
verified.

## 1. New third-party code (D81)

| Component | Version | Licence | Where | Notes |
| --- | --- | --- | --- | --- |
| `io.getstream:stream-webrtc-android` | 1.3.10 | Apache-2.0 | In the Android app (`app/build.gradle.kts`) | WebRTC data channels only; no media, camera or microphone is used or requested. |
| `androidx.annotation:annotation` / `annotation-jvm` | 1.9.1 | Apache-2.0 | Transitive of the WebRTC AAR | Pulled in by the AAR; SHA-256 pinned. |
| `@roamhq/wrtc` | 0.10.0 | BSD-2-Clause | CI test tool `tools/p2p-peer/` only | Not shipped in the APK. |
| `tools/signal-stub/server.mjs` | n/a | in-repo | CI test tool | Zero npm dependencies (hand-rolled WebSocket framing), loopback only. |

- ABIs shipped: `arm64-v8a` and `x86_64` only (`ndk.abiFilters` in `app/build.gradle.kts`);
  `armeabi-v7a` and `x86` native WebRTC libraries are excluded from the APK.
- Every new artifact (AAR, `.module`, `.pom`, the two `androidx.annotation` artifacts) has
  a SHA-256 pin in `gradle/verification-metadata.xml`; the build keeps dependency
  verification on. The pins were added from the artifacts resolved from `google()` and Maven
  Central on 2026-12-26. When the dependency is upgraded, the pins must be regenerated.

## 2. APK size delta against v0.13 (debug APK, same toolchain, local builds)

| Build | Bytes | MiB | MB |
| --- | --- | --- | --- |
| v0.13 baseline (`HEAD` 87089c5, tag `v0.13-contracts`), `:app:assembleDebug` | 14,715,886 | 14.03 | 14.72 |
| Slice 17 (this tree), `:app:assembleDebug` | 35,863,640 | 34.20 | 35.86 |
| Delta | +21,147,754 | +20.17 | +21.15 |

The delta is the two WebRTC native libraries (`libjingle_peerconnection_so.so`: about
11.5 MB for `arm64-v8a` and 12.8 MB uncompressed for `x86_64`) plus the WebRTC Java
classes (about 0.5 MB) and their `androidx.annotation` dependency. This is a debug APK;
no release or per-ABI split APK was built in this slice. If size matters later, a per-ABI
split (or dropping `x86_64` from release) would recover roughly half of the delta.

## 3. P2P scope limits (by design in this slice)

- **Control plane only.** The data channel carries framed control JSON (envelopes,
  results, binding). `tunnel.open` / `tunnel.close` envelopes are routed to the same
  `EnvelopeCommands` handler, but binary tunnel piping over P2P has not been exercised.
- **No media.** No audio/video tracks, camera or microphone permission. WebRTC is used
  only for an ordered, reliable data channel labelled `ldah/ctrl` with no compression.
- **P2P is off by default and debug-only.** `P2pConfigStore.load` returns null unless the
  build is debuggable and `files/p2p/config.json` exists. There is no release
  provisioning path for P2P yet, so release builds never open a P2P socket.
- **Campaign hooks are not wired on the P2P handler.** `campaign.hold`, `campaign.resume`,
  `campaign.ended` and `release.challenge` over P2P are rejected with `unknown_command`
  (`campaignHooks = null` in `P2pTransport`). Everything else (`state.get`, `app.*`,
  `perm.action`, `input.*`, `session.*`, persistence, approvals) uses the same executors
  and gates as the relay path.
- **Opening the armed window** is an explicit operator action. In this slice the only
  entry is the debug-only `P2pDebugActivity` (`am start -n
  dev.ldah.harness/.p2p.P2pDebugActivity --el arm_ms N`); the on-device indicator is that
  activity's banner plus the `LDAH_P2P_INDICATOR` text and the audit rows
  (`p2p_arm_opened` / `p2p_arm_closed`, `initiator` and `indicator_location` fields). No
  system overlay or notification indicator exists for P2P yet. The window is clamped to
  5 minutes and cannot be renewed while open.
- **One session at a time, signalling socket per session.** The harness joins the room
  when the window opens and leaves the room (closes its WebSocket) at session end. After
  a session ends the window stays open until its deadline, but the harness does not rejoin
  the room; a new arm is needed for a new session.
- **Non-trickle ICE.** The peer sends its full answer SDP after gathering (or a 3 s
  timeout); `candidate` frames received by the harness are logged and ignored. ICE servers
  come from runtime config; CI uses `iceServers: []` (host candidates only, loopback
  stub on the runner).
- **Signalling transport security.** `ws://` is supported for the loopback CI stub and
  for local tests. `wss://` uses the Android platform TLS trust store (no certificate
  pinning). The signalling service is treated as untrusted infrastructure (D79): it sees
  SDP, ICE candidates and the hashed room id, and can deny service, but it cannot read
  command envelopes or forge a binding without the enrolled seat key.
- **No revocation list check on the seat key beyond enrolment.** The harness checks the
  knock and the answer binding against the enrolled seat public key provided in runtime
  config; key rotation is not part of this slice.
- **Verified in CI vs unit-tested only.** The happy path (knock, offer/answer, real
  WebRTC ICE, data channel, binding, `state.get`, denied `app.uninstall`, session end,
  socket close, armed-window expiry) runs on-device in the `p2p-control` CI job (run
  52011376002, commit 55e7ce4: `RESULT: P2P OK`, candidate-pair type `srflx`). The
  negative matrices — framing (over-cap, out-of-order id, duplicate id, timeout) and
  binding (malformed, wrong signer, mismatched fingerprint, replayed nonce, expired
  nonce) plus the armed-window 5-minute clamp — are covered by JVM unit tests only
  (`P2pSessionTest`, `ArmedWindowTest`, `TransportCoreTest`), not on device.
- **Emulator/CI limits.** The CI job uses the API 35 `google_apis` x86_64 emulator with
  `-gpu swiftshader_indirect`; WebRTC ICE runs between the emulator and a Node peer on
  the runner over `10.0.2.2`. The observed candidate pair was `srflx` (emulator virtual
  NAT); no `host`-only, `relay` (TURN) or real-LAN path was tested. The candidate-pair
  type is recorded best effort from `getStats` and can be `unknown`; the job does not
  require a specific type. If the emulator cannot complete ICE in CI, the job fails and
  the result is reported as a GAP; a loopback-only run is not evidence that real P2P works
  on a device.
- **Test tool deviations.** The signalling stub and the peer's WebSocket client are
  hand-rolled (zero runtime dependencies) instead of reusing the relay's `ws` dev
  dependency; they implement only RFC 6455 text frames, masking, ping/pong and close for
  the loopback stub, not a general WebSocket stack.
- **Private keys in CI.** `gen-config.mjs` writes per-run Ed25519 seeds, the seat secret
  and the signalling token into `artifacts/` (`p2p-peer-config.json`, mode 0600) and the
  harness config into the emulator's app-private `files/p2p/config.json`. They are per-run
  test values, never committed, and the artifacts are CI-only. The job checks that the run
  token and ICE provider URL patterns do not appear in the APK or repo sources.
