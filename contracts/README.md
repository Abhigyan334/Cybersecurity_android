# Contracts

Shared schemas for the harness (`app/`), the operator app (`controller/`), and the server (`relay/`).

Slice 1a revises the two schemas from slice 1. Draft 3 adds the C1-C7 and R1-R3 items from attachment01 and attachment02. Draft 4 adds D21-D29 from attachment 03. Draft 4 (baseline tag `v0.4-contracts`) adds D28-D33 from attachment04. D34-D37 (attachment05) are build fixes for the `app/` skeleton. D39-D41 (attachment06) move the Gradle build to the repo root, add dependency verification, and add the slice 4 audit ledger (pure Kotlin in `app/`). D49/D50 (attachment09, attachment10) add the `onboarding_step` audit event type, `step` and `step_name` fields, `asset_tag` in the enrollment record, and the `audit_chain_broken` event type; draft 5 is tagged `v0.5-contracts`. D52 (attachment10, slice 7) adds the guardrail core in `app/`: enrollment, persistent ledger verify, scope gate and dispatcher stub. D53/D54/D55 (attachment11, slice 8) add the `command-envelope`, `seat` and `approval` schemas, the audit event type `command_rejected`, and `relay/` (Node + TypeScript relay, signed harness channel, ADB tunnel); draft 6 is tagged `v0.6-contracts`. D56 (attachment12A, review notes on slice 8) tightens `Ed25519Pure` (torsion/identity key rejection, `S < L`, constant-time final compare, negative tests), adds WebSocket client tests (fragmentation, interleaved ping, close handshake, 70 KB binary), refuses a second concurrent tunnel with a relay log row, and records the relay-authority gap. D57 (attachment12B, slice 9) runs ws-scrcpy-web behind the relay tunnel with the LDAH reduced profile (mirror-only, no ADB shell, no file manager, no mDNS scan, login on, HTTPS, `frame-ancestors`, one operator session per device, loopback bind; D33 fallback patch under `tools/ws-scrcpy-web/`). D58 (attachment13, review follow-up on slice 9) emits `scrcpy_server_started` / `scrcpy_server_stopped` from harness polling while a tunnel is open, keeps the `frame-ancestors` placeholder for slice 11 and records the four slice 9 CI findings. D59 (attachment13, slice 10) adds the relay operator command API (`POST /v1/devices/{device_id}/commands`), the harness command path (`CommandDispatcher` -> scope gate -> input executor), the input family (`input.tap`, `input.swipe`, `input.key`) and the audit event types `command_received` and `command_finished`; draft 7 is tagged `v0.7-contracts`. `relay/` exists now; no `controller/` code exists yet. D60/D61 (attachment14, slice 11) add the relay web controller page (`relay/web/`), stream sessions (`session_started`/`session_ended`), ws-scrcpy-web behind the tunnel and the harness launcher; draft 8 is tagged `v0.8-contracts`. D62/D63 (attachment15, slice 12) add the controller Tools panel (state, apps, app/perm actions), the disconnect-session flow and the D63 tool commands; draft 9 is tagged `v0.9-contracts`. D66 (attachment16, slice 13) adds the seat registry and the two-approver destructive-action flow (`seat.schema.json` draft 10, `audit.schema.json` draft 10); tag `v0.10-contracts`. D67/D68 (attachment17, slice 14) gate `--test-hooks` behind an explicit off-by-default flag (D67), add the campaign state machine (`hold_campaign`/`resume_campaign`/`campaign_ended`), the D13 release-code flow (two approvals -> 6-digit one-time code -> typed on the harness Settings screen -> release effect set) and the CI acceptance for both (D68); `audit.schema.json` draft 11 adds the D68 row rules (no new event types) and is tagged `v0.11-contracts`. D69 (review notes on slice 14) makes the CI run the `campaign.ends_at` automatic path for real (second relay run with `--campaign-ends-at` in the past) and adds "0 numeric release codes across artifacts" to acceptance. D70 (attachment18, slice 15) adds APK install/update over the relay (upload, one-time HTTPS download, signed `app.install` with url/sha256/size, harness hash/package check, `pm install -r` via the UID-2000 shell, self-update recovery) and the offline command queue with replay and TTL expiry; `audit.schema.json` draft 12 adds the D70 row rules (no new harness event types) and is tagged `v0.12-contracts`.

Terms (D26): "console" is retired D71 (attachment19, slice 16) adds the persistence and guards layer: privileges through the UID-2000 shell (device admin, WRITE_SECURE_SETTINGS), the relay channel from a specialUse keep-alive foreground service (deviceidle whitelist, standby bucket, watchdog, `keepalive_activated`), accessibility self-heal (`self_heal_activated`), the D22 uninstall-dialog and device-admin guards with a configurable block budget (`block_budget_armed` / `uninstall_prompt_blocked` / `block_budget_expired` / `block_budget_exhausted` / `device_admin_back_intercepted`), `app.display_mode` (`launcher_visibility_changed`) and the D8 destructive `persistence.disarm` (`disarm_persistence`); the scope gate allows the `persistence` family on enrolled lab devices; `audit.schema.json` draft 13 adds the D71 row rules (no new event types) and is tagged `v0.13-contracts`.. attachment20 (D72, D74-D82, slice 17) adds a second transport behind one interface: every audit row and command envelope now carries `transport: "relay" | "p2p"` (required), event types `p2p_arm_opened`, `p2p_arm_closed`, `p2p_handshake_rejected` and `p2p_session_established` are added, relay behaviour is unchanged and P2P is off by default; `audit.schema.json` and `command-envelope.schema.json` draft 14 are tagged `v0.14-contracts`. Slice 19 (attachment22, D91-D98) adds P2P screen mirroring and input over the data channel: pinned scrcpy-server v5.2 as `VideoSource`, framing v0.16 substream 1, WebCodecs canvas, input mapping, `video.config` reconfiguration, `window.closing` push, seat fingerprint on both, campaign hold/resume over P2P, tagged `v0.16-contracts`. Slice 20 (attachment23, D99-D103) adds the live connection diagnostics panel, the single compile-time capture selection, the v1.0 documents (`THREAT_MODEL.md`, `RUNBOOK.md`, `ROADMAP.md`, `KNOWN_LIMITS.md` final read), the blocking `v1-gate` job plus relay ANR retry, and a D1..D103 compliance table; tagged `v1.0-contracts` (contracts) and `v1.0.0` (repo). Controller = operator app. Relay = server. This rename applies to all text. JSON field names and enum values from draft 3 are unchanged.

## Scope

- Every observing operation is a session (D4).
- A session has one harness-drawn indicator at the endpoint that initiated it (D2, D16).
- A host-initiated session has its indicator on the phone. An operator-app-initiated session has its indicator in the operator app.
- `indicator_location` is single-valued. Operator app row badges and banners are status labels, not indicators (D16).
- An OS-managed indicator (MediaProjection fallback) is allowed only per `fallback_mode` (D12) and must set `os_indicator: true` (D2).
- Launch-fired fixtures are sessions, with the operator who armed the rule as initiator (D7).
- Every session and audit row carries a required `campaign_id` (D18).
- `fixture_fidelity` is valid only for fixture session types (`fixture`, `test_page_fixture`); omitted means `watermarked` (D6, D19).
- Audit rows are append-only. The contract has no delete operation (D8, D20c).
- Uninstall of an enrolled app, factory reset, disarm persistence, revoke `WRITE_SECURE_SETTINGS`, and forget ADB pairing need two approvals (D8). Release requests also need two approvals (D13).
- `operator_seats` is a separate registry. A seat is never a target device (D11).
- Fixture sessions show content `blank`, `update`, `low_battery`, or an allow-listed URL (C1). `test_page_fixture` is an allow-listed WebView fixture for login-flow tests (C2). `fixture_fidelity` applies to both fixture types.
- `credential_capture` is valid only on `TEST_TARGET`, keeps captured data in a Keystore-sealed container, and sets `credential_retention` to `campaign_end` (C3).
- Keep-alive activation rows use `keepalive_activated`; the 1% media loop uses `media_loop_activated` (C4).
- Self-repair uses `self_heal_activated` (C5). A launcher visibility change uses `launcher_visibility_changed` (C6).
- An action plan applied on an unknown screen uses `ai_plan_applied` (C7). Actions use element ids from the uploaded UI tree, never blind coordinates.
- Campaign end destroys captured credentials and writes `credential_capture_destroyed` (C3, D18).

## §0 addition (D22, verbatim)

  "The harness may block removal of itself and the visibility of its own launcher
   entry, and may never block: Settings navigation, the dialer and emergency
   dialer, reboot, safe mode, the harness's own Settings screen, or entry of a
   release code. Any block action is: (a) scoped to the harness package only,
   (b) bounded — it arms for at most 5 minutes after a removal attempt and then
   stands down, (c) recorded as an audit row, (d) disabled the moment a release
   code is entered."

- The Accessibility Cancel/Home action on the uninstall dialog (C5 item 4) may act only when the foreground dialog is the OS uninstall dialog for the harness package name, and the label matches the harness package label. Nothing else.
- Device-admin Back interception stays scoped to the harness admin component's screen only.
- Launcher hiding uses the activity-alias toggle (C6). The harness Settings screen always shows the current state and has an un-hide control.
- Block audit rows (D22, D29): `block_budget_armed` (requires `block_expires_at`, `device_id`), `block_budget_expired` (deadline reached, guard stands down), `block_budget_exhausted` (attempts used up), `uninstall_prompt_blocked`, `device_admin_back_intercepted`. `block_budget_expired` and `block_budget_exhausted` are different outcomes. Both are written even when nothing was blocked.

## §12 non-goal addition (D24)

- No persistent open ADB port. Port 5555 exists only for the duration of an enrolled session.

## Files

- `schemas/session.schema.json`
- `schemas/audit.schema.json`
- `schemas/enrollment.schema.json`
- `schemas/command-envelope.schema.json` (D54, draft 6)
- `schemas/seat.schema.json` (D54, draft 6)
- `schemas/approval.schema.json` (D54, draft 6)

## Signing and verification (D20b, D55)

- The server (relay) is the only command signer.
- The operator app authenticates to the server with its seat token and client certificate.
- The server signs the command envelope with Ed25519.
- The harness verifies the envelope against the pinned server key (the relay Ed25519 public key, SPKI DER Base64, in the harness relay config). The signature is Ed25519 over the RFC 8785 canonical JSON of the `envelope` object, UTF-8, no whitespace. The wire message is `{"type":"command","envelope":{...},"signature":"<base64>"}`. Unsigned or wrongly signed commands are rejected with the audit row `command_rejected`.
- `signing_key_id` in an audit row names the server key that signed the command envelope. It is null only for local harness events that have no server-signed command.

## Audit hash chain (D20c, slice 4)

- The server keeps one append-only audit ledger. The harness keeps an append-only local store (slice 4, `dev.ldah.harness.audit.AuditLedger`).
- `seq` starts at 1 and increases by 1 for each row.
- `prev_hash` is null only for `seq` 1. For every later row it equals `this_hash` of the row before it.
- Exact hash rule:

      this_hash = lowercase_hex( SHA-256( prev_material || canonical_row ) )
      prev_material = 32 raw bytes of the previous row's this_hash,
                      or 32 zero bytes for seq 1 (schema prev_hash is null)
      canonical_row = RFC 8785 canonical JSON of the row object EXCLUDING
                      this_hash and the relay-assigned fields
                      (relay_chain, ingest_status)

  `||` is byte concatenation. `canonical_row` is encoded as UTF-8. RFC 8785 (JCS) means keys sorted by UTF-16 code units, minimal string escaping, ECMAScript number formatting, and no whitespace.
- The audit schema does not nest these fields as `origin_chain` or `relay_chain`. The row object is flat. `relay_chain` and `ingest_status` are local-store/relay-assigned envelope fields, not contract row fields; they are excluded from `canonical_row`. So the same origin row has the same `this_hash` whether `ingest_status` is `pending` (offline row, `relay_chain` null) or `accepted` (relay chain link filled in).
- The local store appends rows only and never mutates them. It has no update or delete path. Offline rows keep `ingest_status = pending` and `relay_chain = null`.
- A missing row, a changed row, or a broken link is detectable by recomputing the chain.
- No component has a delete path for audit rows.
- Origin signing uses the `OriginSigner` interface. `NoopOriginSigner` is used until the real key is provisioned in the enrolment slice.
- Startup verify (D52 B): the harness loads and verifies the local ledger on process start (`LocalAuditLog.openAndVerify`, recompute the chain from row 0). A broken chain is an audit event (`audit_chain_broken`, action `audit.chain_verify`, `result.status: "failed"`, `result.error_code: "chain_broken"`, `after_state.broken_at_seq`, `after_state.reason`) and the harness refuses to arm any capture family until the chain is repaired. `AuditLedger` only appends; there is no update or delete path. See the Slice 7 section.

## Ingest validation (D20d)

- The server validates every inbound message against the contracts at ingest.
- A malformed message is rejected and writes a `validation_rejected` audit row.
- The phone may omit a local schema validator.
- The cloud build runs a contract validation step before any module builds against the contracts.

## `options_hash` rule (D28, D30)

One rule applies to all events: `options_hash` is the lowercase hex SHA-256 of the RFC 8785 (JCS) canonical JSON of the event's option or argument object, UTF-8, no whitespace.

- scrcpy-server events and ADB tunnel events hash `{ "args": [ <exact argument strings in the order passed to scrcpy-server> ], "scrcpy_server_version": "<pinned version, for example 5.2>" }`.
- Slice 8 tunnel (D55 C): there is no scrcpy-server yet (it starts in a later slice). The tunnel options object is `{"args":["connect","127.0.0.1:5555"],"scrcpy_server_version":"none"}` (the exact dial argument and the version sentinel `none`), so `options_hash` = `74b46516b1f90b63a2d8910115547ab166a322c135c86f8393441e24d328c053`. The harness and the relay compute the same hash and the harness rejects a command whose `options_hash` differs (`options_hash_mismatch`).
- Helper calls hash `{ "method": "<name>", "args": { <canonical argument object> } }`.
- Arguments are hashed, never stored. No sensitive value can leak through an `options_hash`.

## Credential audit fields (D31)

- There is no `credential_hash` and no salt. The credential space is small (4-6 digits, 3x3 pattern). A hash is brute-forceable in milliseconds. A hash would be security theatre and would add a key-management problem.
- Credential audit rows carry `credential_id` only: an opaque UUIDv7 or ULID assigned at capture time. It is not derived from the credential value.
- `credential_id` is required on the `credential_capture` session row, and on `credential_capture_destroyed` and `credential_capture_expired` audit rows.
- Fixture sessions (C2) must not carry `credential_id`. The session schema enforces this. Audit rows have no `session_type` field, so the server checks `credential_id` against the referenced `session_id`.
- Future option only: correlation verification would use an HMAC with a server-held key, not a device salt. Nothing is built for this now.

## Helper auditing (D25, D30)

- Event types: `helper_session_started`, `helper_call_accepted`, `helper_call_rejected`, `helper_session_ended`.
- Event type: `helper_session_ended` with `reason: "idle"` for an idle exit. No separate event.
- `command_family` value: `helper`.
- Every accepted call row carries `options_hash` (D28 rule), `duration_ms`, `result_status`, and `caller_uid`. Every rejected call row carries `caller_uid`.
- Volume rule: if the caller exceeds 60 accepted calls per minute, the harness throttles the caller with backpressure. It does not drop rows. The ledger stays complete.

## Lab network allow-list (D32)

- An enrollment record has `lab_networks`: a list of `{ ssid, bssid? }` entries, at most 8. The SSID plus BSSID pair is the same form Android 17 uses for trusted networks.
- Port 5555 is pinned only when the current network matches an allow-list entry.
- If the SSID cannot be read, the harness fails closed. It does not pin. It writes `adb_tcp_unpinned` with `reason: "ssid_unreadable"` and reports it to the server.
- The harness reads the SSID through the shell (`cmd wifi status`), not through WifiManager. The app needs no location permission.

## Phase 0 checks (D33)

- PHASE0-01: ws-scrcpy-web can disable input/control, ADB shell, file manager, and mDNS scan by configuration, without a patch.
- PHASE0-02: ws-scrcpy-web is reachable from the operator-app origin over HTTPS with `frame-ancestors` set.
- PHASE0-03: a LAN with no internet is accepted as a trusted network by ADB Wi-Fi 2.0 on the lab phones.
- PHASE0-04: `cmd wifi status` returns the SSID as the shell user on each model.
- PHASE0-01 fallback is agreed and does not block: patch `build.config` and record the patch under `tools/`; or run ws-scrcpy-web as a browser video renderer only and drive scrcpy-server from the harness.

## Platform decisions (attachment01, attachment02, attachment 03, D21-D37)

- Harness language: Kotlin (confirmed).
- Toolchain pin (D35): AGP 9.5.0, Gradle 9.6.0 (wrapper), JDK 17, `compileSdk = 37`, `targetSdk = 37`. `compileSdk 37` needs AGP >= 9.1.1 and Gradle >= 9.3.1. AGP 9.5.0 needs Gradle >= 9.6.0, JDK 17, and build-tools 36.0.0. Provenance: Android Gradle plugin release notes, AGP 9.5.0 compatibility table and the "About Android Gradle plugin" compatibility table (`developer.android.com/build/releases/about-agp`). AGP 9 has built-in Kotlin: the app does not apply `org.jetbrains.kotlin.android`. AGP 9.0 through 9.5 have a runtime dependency on KGP 2.2.10, the floor for built-in Kotlin. There is no standalone Kotlin plugin pin; build files keep only a note. Note on KGP: Kadb 2.1.4 is built with Kotlin 2.4.0 (metadata 2.4.0). KGP 2.2.10 cannot read that metadata. So the app raises KGP to 2.5.0 through a `buildscript` classpath entry in `app/build.gradle.kts`, which is the supported way to choose a KGP version with built-in Kotlin. The `org.jetbrains.kotlin.android` plugin is still not applied. JitPack (`https://jitpack.io`) is added to the repositories because Kadb 2.1.4 depends on `com.github.Flyfish233:spake2-java:1.1.1`. CI workflow: `.github/workflows/app-build.yml` (JDK 17, `:app:assembleDebug`, `:app:testDebugUnitTest`, APK upload). The workflow also has `workflow_dispatch` for manual re-runs.
- Root Gradle build (D39): the wrapper, `settings.gradle.kts`, `gradle.properties` and the version catalog (`gradle/libs.versions.toml`) live at the repo root. `settings.gradle.kts` contains `include(":app")`; add `include(":controller")` when that module starts. Task paths run from the repo root, for example `./gradlew :app:assembleDebug`.
- Dependency verification (D41b): `gradle/verification-metadata.xml` pins SHA-256 checksums of every resolved artifact. The reason: Kadb resolves `com.github.Flyfish233:spake2-java:1.1.1` from JitPack, which builds from a GitHub repo on demand; the checksum pin is what makes that dependency reproducible. Any future change to a resolved artifact fails verification until the metadata is updated on purpose.
- Build outputs are never committed (`.gitignore` ignores `build/`, `.gradle/`, `.kotlin/`, `artifacts/`, `ci-run/`). The CI artifact upload is the delivery path. `.gitignore` also covers `.env`, `local.properties` and `*.token`. CI uses the automatic `GITHUB_TOKEN`, never a personal access token.
- `minSdk` is 24 (D36). Conscrypt stays because `minSdk < 28`: the Android artifact is `org.conscrypt:conscrypt-android` (not the JVM artifact `conscrypt-openjdk-uber`), pinned at 2.5.2. It is used only for the pairing `SSLContext` with an explicit provider, never installed globally. If `minSdk` moves to 28 or higher, drop Conscrypt; platform TLS 1.3 suffices for pairing.
- Foreground services (D34): `HarnessSessionService` is `foregroundServiceType="specialUse"` with `FOREGROUND_SERVICE_SPECIAL_USE` and the `android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property (value `lab device automation harness session`). `specialUse` has no runtime prerequisite. `HarnessProjectionService` is `foregroundServiceType="mediaProjection"` with `FOREGROUND_SERVICE_MEDIA_PROJECTION`, and starts only after a granted `createScreenCaptureIntent()` consent (the D12 fallback path).
- Evidence for D2 and D12 (Android 15 QPR1 and later): a status bar chip appears for any active projection. The user can stop the projection from that chip. Projection stops automatically when the screen locks. The fallback path can never be silent. The `os_indicator` exemption is not optional; every fallback session sets `os_indicator: true`.
- Manifest hygiene (D37, D46): `dataExtractionRules` (API 31+) and `fullBackupContent` exclude the credential container (`credential_container`) (D23). `POST_NOTIFICATIONS` is declared and requested at runtime; the FGS notification is the session indicator. `INTERNET` is declared (normal permission): ADB sockets to the device's own wireless debugging port need it, loopback included. `QUERY_ALL_PACKAGES` is not declared; app inventory uses `pm list packages` on the shell session. `WRITE_SECURE_SETTINGS` is declared and is granted later by shell, not at install. `BIND_ACCESSIBILITY_SERVICE` is on the accessibility service; `BIND_DEVICE_ADMIN` is on the device admin receiver.
- ADB client: the app uses a maintained client library, not a bundled `libspake2.so` (R1). Kotlin/Java uses `com.flyfishxu:kadb` (Kadb), pinned at version 2.1.4, with Conscrypt for Android below 9. Kadb licence: Apache License 2.0. Flutter uses `flutter_adb`.
- After first pairing, read `service.adb.tls.port` (or `settings get global adb_wifi_port`) before any mDNS attempt. mDNS is used only for the pairing port, once (R1).
- Port 5555 is pinned only while a device is enrolled and connected to a network in the enrollment `lab_networks` allow-list (D24, D32). It is unpinned on `disarm_persistence`, release, campaign end, and removal from the lab network. It is never enabled on `LAB_INFRA` devices. Port 5555 stays ADB-key authenticated (`adb_keys`); it is not anonymous. Audit events: `adb_tcp_pinned`, `adb_tcp_unpinned` (with `reason`).
- The device keeps exactly one ADB entry: the harness (D21).
- The server exposes a per-device local tunnel endpoint on the server host (`127.0.0.1:<per-device port>`). It forwards a raw ADB byte stream down the harness channel to the device's own `127.0.0.1:5555`. The ws-scrcpy-web bundled adb connects only to that endpoint and is never given the device LAN IP.
- ws-scrcpy-web reduced profile (D21): input/control disabled (mirror-only; input goes server -> harness -> Accessibility node action or UID-2000 `input tap`, D15); ADB shell disabled; file manager disabled; mDNS scan disabled (device list comes from the server); bound to `127.0.0.1` only; login enabled; one operator session per device. If its config cannot express a switch, patch `build.config` and record the patch in `tools/` (see PHASE0-01).
- Every tunnel open/close and every scrcpy-server start/stop is a server-visible audit row: `adb_tunnel_opened`, `adb_tunnel_closed`, `scrcpy_server_started`, `scrcpy_server_stopped`. Rows carry `session_id` and `options_hash`.
- A tunnel is a session: initiator, indicator at initiator, starts and stops with the session, closes on `hold_campaign`, `disarm_persistence`, release, and campaign end. Session type: `adb_tunnel`.
- ws-scrcpy-web deployment (D27): HTTPS with a real certificate on the server host (WebCodecs needs a secure context), no plaintext. CSP `frame-ancestors` set to the operator-app origin only. Login enabled, one operator session per device, loopback bind behind the reverse proxy. Attribution: scrcpy (Apache-2.0) and ws-scrcpy-web notices in the About panel.
- Credential hygiene (D23, D31): credential values never appear in audit rows, logcat, crash reports, session state, UI, clipboard, or server logs. Audit rows carry `credential_id` only. Encryption at rest uses a Keystore-derived key (AES-GCM). The container is in device-protected storage. `allowBackup=false`; backup and data-extraction rules exclude the container. On a `test_page_fixture` session, the credential capture service ignores input and the WebView does no keystroke logging; the audit row marks the session type. Destroyed on release, campaign end, and `disarm_persistence`. Event: `credential_capture_destroyed`; `credential_capture_expired` when a TTL is used.
- UID-2000 helper (D25): Binder-only, no listening socket, no network. Every entry point checks `Binder.getCallingUid()` equals the harness UID and the caller package signature matches the harness. One audit row per accepted call; rejected calls also get an audit row. Lifetime: starts on the first command, idle-exits after 10 minutes with no call, stops on session end, campaign end, `disarm_persistence`, and release.
- The operator app embeds ws-scrcpy-web for device cards and the stream, using `WsScrcpy.startStream` or `embed.html`. Indicator and session logic stay in the operator app (R2).

## Test ladder (D42)

- Rung 1a: manifest assertions in a JVM unit test (`ManifestAssertionsTest`). The test runs `aapt2 dump xmltree` on the built debug APK and asserts the merged manifest, not the source manifest: `specialUse` on `HarnessSessionService` (with the `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property); `mediaProjection` only on `HarnessProjectionService`; `FOREGROUND_SERVICE_SPECIAL_USE` present; `QUERY_ALL_PACKAGES` absent; `BIND_ACCESSIBILITY_SERVICE` on the accessibility service; `BIND_DEVICE_ADMIN` on the device admin receiver; `allowBackup=false`. `testDebugUnitTest` depends on `assembleDebug` because the test reads the APK.
- Rung 1b: the CI build job runs `apksigner verify` and `apkanalyzer` summary + manifest permissions on the debug APK.
- Rung 1c: Robolectric is a test-only dependency (4.18.1). `RobolectricSmokeTest` exercises the runner on API 35. No Android-framework logic is tested yet.
- Rung 2: the `emulator-smoke` job in the same workflow runs on `ubuntu-latest` after a KVM udev step and `reactivecircus/android-emulator-runner`: API 35, `google_apis`, `x86_64`, profile `pixel_6`, headless options. The emulator job depends on the build job and downloads the `ldah-harness-debug` APK artifact (no second Gradle run, so no Maven Central 429 risk in the emulator job). It runs `.github/scripts/emulator-all.sh`, which calls the committed scripts `emulator-smoke.sh`, `emulator-a11y-probe.sh`, `emulator-onboarding.sh` and `emulator-probe.sh` (onboarding runs before the wireless probe so it starts with wireless debugging off and exercises the switch and Allow dialog path) (the runner executes each line of an inline script in its own shell, so the steps are committed scripts). The smoke script installs the debug APK, grants `POST_NOTIFICATIONS` before first launch (D44, so the runtime dialog does not appear), launches the harness Settings activity, takes `artifacts/boot.png` and, after the screen settles, `artifacts/screen.png`, fails if logcat has a `FATAL EXCEPTION` for `dev.ldah.harness`, and the job uploads both screenshots as the artifact `emulator-boot` even on failure. This job is informational only (`continue-on-error`) and not a required gate: the runner image has known UiAutomator/input-injection flakiness, so a red result means investigate, not blocked.
- APK size: the debug APK is about 14.4 MB. The 9.66 MB figure for the `ldah-harness-debug` artifact is the compressed ZIP that GitHub stores the same APK in, not a smaller APK and not a dropped resource. `zip -9` of the 14.45 MB APK gives about 9.55 MB, which matches.

## Pairing spike (D46)

- Code lives in `dev.ldah.harness.pairing`. No user-facing UI yet. `PairingSpikeActivity` is debug-only (`app/src/debug/`), `exported=false`, and takes extras `pair_port` (int) and `pair_code` (String).
- Host identity: the paired-device name and the Kadb host certificate CN are `ldah-admin@<asset>`. D47c: the product path uses the asset tag from the enrollment record, for example `ldah-admin@LAB-01` (`enrollment.schema.json` field `asset_tag`, read from the app-private record `files/enrollment/record.json`). The hash form (`ldah-admin@<Android ID>`) is the unenrolled fallback only (`AssetIdentity`).
- `SelfPairer.pair(host, pairingPort, code, asset)` calls `Kadb.pair` with the `ldah-admin@<asset>` name. D47.2: the `host` is the address the pairing dialog displays (`10.0.2.16:<port>`), never derived from device interfaces (the emulator has cellular `10.0.2.15` and WLAN `10.0.2.16`). `SelfPairer.connect(port)` calls `Kadb.create("127.0.0.1", port)`, runs `id`, and requires `uid=2000(shell)` in the output.
- Connect port (D47.4): PRIMARY is the "IP address & Port" summary row on the Wireless debugging screen (host:port). FALLBACK is `NsdManager` discovery of `_adb-tls-connect._tcp`. `Settings.Global adb_wifi_port` was null on the API 35 emulator, `getprop service.adb.tls.port` is not readable as shell, and `/proc/net/tcp6` is debug-only. No system property reads by reflection.
- Key material: the ADB private key is generated once by Kadb and stored AES-GCM encrypted in device-protected app-private storage (`SealedKeyStore`), with the wrapping key in Android Keystore (D23). No key bytes are logged or kept in the audit rows.
- Audit: new event types `pairing_attempted`, `pairing_succeeded`, `pairing_failed`, and `shell_verified` in `schemas/audit.schema.json`. Every attempt writes rows, failures included, to the append-only local ledger (`LocalAuditLog`, `files/audit/ledger.jsonl`). A failure row carries `result.status: "failed"` and `result.error_code` (exception class or reason code), never the pairing code or key material. The spike has no enrollment yet, so rows use the sentinel `campaign_id: "pairing-spike"`, `actor_type: "harness"`, `actor_id: "ldah-admin@<asset>"`, and `command_family: "enrollment"`.
- Superseded hook: the D46 spike hook (`PairingSpikeActivity`, started from the CI script while the pairing dialog was open) is removed by Slice 6. It violated the D47.3 hard rule. Slice 6 CI drives the real in-app onboarding instead (D49).
- CI step 2 (D46, historical): `.github/scripts/emulator-pairing.sh` read the dialog with host-side `uiautomator` and started the debug activity in freeform. It is removed; `.github/scripts/emulator-onboarding.sh` replaces it.
- CI finding (Android 15): `WirelessDebuggingFragment.onPause()` removes the pairing dialog, and its dismiss listener calls `IAdbManager.disablePairing()`, which stops the pairing server. A normal `am start` pauses Settings, so the app gets `ECONNREFUSED` against the pairing port the dialog showed. The D46 spike worked around this with freeform (`--windowingMode 5`, multi-resume). That workaround is gone; the product path now follows D47.3: no Activity is started while the pairing dialog is open.
- CI finding (adb root): the activity is `exported=false`. Shell uid 2000 has no `START_ANY_ACTIVITY` permission (`ActivityManager.checkComponentPermission` grants unexported access only to root and system), so `am start` needs `adb root`. But with adbd as root the wireless debugging shell runs as uid 0, and the `id` check for `uid=2000(shell)` fails. The script runs the UI flow as the normal shell user, then `adb root` only to read the dialog and start the activity, then `adb unroot` immediately. The app retries connect-port discovery plus the `id` check for up to 25 s while the wireless debugging server restarts and the shell returns to uid 2000. On a real phone adbd runs as shell normally, so the first try passes.
- Step 0 probe result (emulator API 35, normal shell user, no root): `settings put global adb_wifi_enabled 1` reads back 1, then the system shows the "Allow wireless debugging on this network?" dialog; the value reads 0 until that dialog is accepted ("Always allow on this network" + Allow), then reads 1. `Settings.Global adb_wifi_port` is `null` on this image, and `getprop service.adb.tls.port` is empty for the shell user; the TLS listening port is only visible in `/proc/net/tcp6` LISTEN (for example 45917). The app's connect-port path therefore falls back to `NsdManager` discovery of `_adb-tls-connect._tcp`. With "Pair device with pairing code" open, the pairing server listens on all interfaces (`::`, for example 37489), the 6-digit code is `com.android.settings:id/pairing_code`, and the address is `10.0.2.16:<pairing port>` in `com.android.settings:id/ip_addr`. The emulator has `wlan0` at `10.0.2.16` and a cellular interface at `10.0.2.15`; pairing must use the Wi-Fi address.
- Pairing spike CI result (emulator API 35): pairing completed. Logcat shows `LDAH_PAIR_PAIRED name=ldah-admin@5d844bf6ac2f67f4` and `LDAH_PAIR_OK uid=2000`; the `id` shell check returned `uid=2000(shell)`. After the freeform activity closes, `ldah-admin@5d844bf6ac2f67f4` is visible under Paired devices on the Wireless debugging screen. See the `pairing-poll` artifact (`artifacts/pairing-poll.txt`, `artifacts/pairing-ui-*.xml`).
- Step 0 probe (`.github/scripts/emulator-probe.sh`): enables `adb_wifi_enabled` with `settings put global`, reads it back, lists listening ports and `adb_wifi_port` / `service.adb.tls.port`, opens Wireless debugging, and tries to read the pairing code and port from the dialog.

## Self-pairing findings (D47, D47b, D47c)

- INTERNET permission is required even for loopback sockets. Declared in the manifest.
- Use the address the pairing dialog displays. Do not derive it from the device interfaces (emulator: cellular `10.0.2.15` is wrong, WLAN `10.0.2.16` is right).
- **HARD RULE (D47.3): while the Settings pairing dialog is open the harness must never start an Activity.** `WirelessDebuggingFragment.onPause()` stops the pairing server on API 35. Overlays and the Accessibility service only. The onboarding progress UI is a `TYPE_APPLICATION_OVERLAY` view, and the debug entry activity finishes before Settings is opened.
- Connect-port discovery (D47.4): PRIMARY = the "IP address & Port" summary row on the Wireless debugging screen (host:port, for example `10.0.2.16:38807`). FALLBACK = `NsdManager` `_adb-tls-connect._tcp`. `Settings.Global adb_wifi_port` was null and `getprop service.adb.tls.port` is not readable as shell. `/proc/net/tcp6` is debug-only.
- CI-only: `adb root` to start the non-exported debug entry activity, then `adb unroot`; the adbd shell uid is 0 under root, so the app retries the shell check until the wireless shell is uid 2000. Product code never relies on `adb root`.
- Node-lookup rules (D47b), from `pairing-ui-03-wireless.xml`, implemented in `AccessibilityUi`:
  - the clickable node is the row container, not the text node (`android:id/title` has `clickable=false`; its parent layout is clickable). Find by text, walk up to the first clickable ancestor, perform `ACTION_CLICK` on it; fall back to `dispatchGesture` at the ancestor centre only if the action is refused.
  - toggle state lives on `android:id/switch_widget` (class Switch, checkable=true); the click target is `com.android.settings:id/switch_bar`. Read state from `switch_widget`, click `switch_bar`.
  - the label table carries BOTH strings: screen title / content-desc "Wireless debugging" AND the switch label "Use wireless debugging".
  - exact-text matching only, never substring. Two traps on this screen: a gear icon with `content-desc="Settings"`, and a "Pair device with QR code" row immediately above the one we want.
  - confirm the screen by package `com.android.settings` plus content-desc "Wireless debugging" before acting on any node (plus a marker that exists only on the debugging screen, because the Developer options switch also has content-desc "Wireless debugging").
  - never cache coordinates. Bounds are raw pixels, resolution/rotation dependent.
  - the list is a RecyclerView: if the target row is not in the tree, scroll forward and re-read rather than failing.
  - AOSP ids live in the phrasebook `app/src/main/res/raw/phrasebook_aosp_wireless_debugging.json`, not hard-coded in Kotlin: `android:id/title`, `android:id/summary`, `com.android.settings:id/switch_bar`, `com.android.settings:id/switch_text`, `android:id/switch_widget`, `com.android.settings:id/recycler_view`, `com.android.settings:id/pairing_code`, `com.android.settings:id/ip_addr`. This is the first phrasebook entry (`aosp_wireless_debugging`, version 1).
- Paired name (D47c): product path is `ldah-admin@<ASSET>` from the enrollment record (for example `ldah-admin@LAB-01`). The Android-ID hash form is the unenrolled fallback only. `enrollment.schema.json` carries the optional `asset_tag` field.

## Hardening (D48)

- The build job Gradle steps (assemble and unit tests) have one shell retry for transient Maven Central errors such as HTTP 429. No extra third-party action was added. The emulator job does not build: it downloads the debug APK artifact from the build job (`actions/download-artifact` pinned to a commit SHA), so it makes no Maven Central requests.
- The step-0 probe and the accessibility probe exit 0 always. The emulator job is informational only (`continue-on-error`), so neither probe gates the build.
- The four audit event types are present in `schemas/audit.schema.json` and in this README: `pairing_attempted`, `pairing_succeeded`, `pairing_failed`, `shell_verified`.

## Onboarding (D49, Slice 6)

- Code lives in `dev.ldah.harness.onboarding`. The harness walks Settings and pairs by itself. CI only installs, enables Accessibility, grants the overlay app-op, seeds an enrollment asset tag, starts the debug entry point and watches logcat.
- Accessibility service (`dev.ldah.harness.persistence.HarnessAccessibilityService`): capability bits in `res/xml/accessibility_service.xml`. Hard list (D51): `canRetrieveWindowContent`, `canPerformGestures`, `flagReportViewIds`, `flagRetrieveInteractiveWindows` (plus `flagIncludeNotImportantViews`). On connect it exposes the bound instance to the onboarding launcher. Its accessibility actions still stay within the C5/D22 scope: onboarding node actions only on the Settings screens named in the phrasebook.
- Onboarding state machine (`OnboardingController`). D50: steps 1-6 each write one `onboarding_step` row with `step` (int), `step_name` and `result` (`result.status`, `result.error_code`); failures carry `result.status: "failed"` and `result.error_code`. A failed step writes its row and stops. `pairing_attempted` is kept for the Kadb.pair call only. On success the ledger reads: 6 `onboarding_step` rows, then `pairing_attempted`, `pairing_succeeded`, `shell_verified` (step 7 writes the three pairing rows so the order matches this read).
  1. open Settings developer options via Intent (`ACTION_APPLICATION_DEVELOPMENT_SETTINGS`, `FLAG_ACTIVITY_NEW_TASK`)
  2. find "Wireless debugging" (exact text), click its clickable ancestor
  3. if the Use-wireless-debugging switch is not checked, click `switch_bar`; accept "Allow wireless debugging on this network?" (tick "Always allow on this network", then Allow)
  4. click "Pair device with pairing code" (exact text; never the QR row)
  5. read the code (id `pairing_code`, else exact 6-digit regex) and the address (id `ip_addr`); hand both to `SelfPairer` (host from the dialog)
  6. read the connect host:port from the "IP address & Port" summary row (`NsdManager` fallback), connect, verify uid 2000
  7. write the `pairing_succeeded` + `shell_verified` rows and log `LDAH_ONBOARD_OK name=ldah-admin@<asset> uid=2000`
- Progress UI is `OnboardingOverlay`: a `TYPE_APPLICATION_OVERLAY` view, never an Activity. The debug entry point is `dev.ldah.harness.onboarding.OnboardingDebugActivity` in `app/src/debug/`, `exported=false`. It starts onboarding and finishes at once.
- Audit rows use the enrollment `campaign_id` when a valid enrollment record exists (D52 A); until then they keep the `pairing-spike` sentinel campaign id.
- CI (`.github/scripts/emulator-onboarding.sh`, non-gating until stable for 3 runs): installs, sets `enabled_accessibility_services` and `accessibility_enabled 1` with `settings put secure`, sets `appops SYSTEM_ALERT_WINDOW allow`, seeds a valid `files/enrollment/record.json` via `run-as` (draft 5 record with `asset_tag: LAB-01`, `device_class: TEST_TARGET`, `campaign_id: campaign-ci`), starts `OnboardingDebugActivity` under `adb root` then `adb unroot`, polls logcat up to 120 s for `LDAH_ONBOARD_OK`, pulls the audit ledger off-device and re-verifies it with `.github/scripts/verify_ledger.py` (D52 B), dumps the final screen, and uploads artifact `onboarding-poll` (`onboarding-poll.txt`, `onboarding-ledger.jsonl`, `onboarding-ui-final.xml`, `onboarding-final.png`) even on failure.
- D49 probe result (emulator API 35, normal shell user): `settings put secure enabled_accessibility_services dev.ldah.harness/.persistence.HarnessAccessibilityService` and `settings put secure accessibility_enabled 1` both exit 0 and read back correctly. Android 13+ restricted settings did NOT block the shell write; `dumpsys accessibility` shows the service under `Enabled services` and `Bound services` in the same user, and `appops set dev.ldah.harness SYSTEM_ALERT_WINDOW allow` exits 0 with `SYSTEM_ALERT_WINDOW: allow`. So no platform refusal happened on this image; the probe ran against the pre-Slice-6 APK, so its `capabilities=1` did not yet include `canPerformGestures`. Artifact: `accessibility-probe`.
- D49 onboarding CI result (emulator API 35, run 51828337455, both jobs green): the in-app onboarding completed with `LDAH_ONBOARD_OK name=ldah-admin@LAB-01 uid=2000` about 18 s after start. Step 3 took the `allow_dialog_accepted` path (the script resets `adb_wifi_enabled` to 0 first, so the Allow dialog was real). Step 5 paired with the dialog host `10.0.2.16` and pairing port `38587`. Step 6 read connect port `35023` from the "IP address & Port" summary row (`connect_port_source=summary_row`), connected, and got uid 2000. Step 7 wrote `pairing_succeeded` and `shell_verified`; the audit ledger has 8 rows (6 `pairing_attempted` step rows + `pairing_succeeded` + `shell_verified`), all `success`. The paired-device name `ldah-admin@LAB-01` (from the seeded enrollment `asset_tag`, D47c) is visible under Paired devices on the Wireless debugging screen. Artifact: `onboarding-poll` (`onboarding-poll.txt`, `onboarding-ledger.jsonl`, `onboarding-ui-final.xml`, `onboarding-final.png`).
- Note for product runs: `flagReportViewIds` is required for phrasebook id lookups. Without it, `viewIdResourceName` is null and switch state / dialog ids cannot be read (seen in CI before the flag was added).

## Required Accessibility capability bits (D51, hard list)

The Accessibility service needs all of these bits in `app/src/main/res/xml/accessibility_service.xml`:

- `canRetrieveWindowContent`
- `canPerformGestures`
- `flagReportViewIds`
- `flagRetrieveInteractiveWindows`

Without `flagReportViewIds`, `AccessibilityNodeInfo.viewIdResourceName` is null and id-based matching fails SILENTLY: no error is raised, the id lookup just returns nothing. Keep the flag and keep the phrasebook ids in `res/raw/phrasebook_aosp_wireless_debugging.json`. The config also sets `flagIncludeNotImportantViews` so all rows of the Settings list are in the tree.

## D50 cleanups

- New audit event type `onboarding_step` with top-level fields `step` (int), `step_name` (string) and `result` (object with `status`, `error_code`). It is in `schemas/audit.schema.json` (draft 5) with a conditional: an `onboarding_step` row requires `step` and `step_name`. `action` stays `onboarding.step<N>.<name>`; step details stay in `after_state`.
- `pairing_attempted` is kept for the actual `Kadb.pair` call only (`action: "pairing.pair"`).
- Onboarding ledger read confirmed by CI: 6 `onboarding_step` rows (steps 1-6), then `pairing_attempted`, `pairing_succeeded`, `shell_verified`. `verify_ledger.py --expect-onboarding` checks this exact sequence.
- D50 CI result (run 51834966994, both jobs green): onboarding completed with `LDAH_ONBOARD_OK name=ldah-admin@LAB-01 uid=2000`; the ledger has 9 rows: seq 1-6 `onboarding_step` (step 1-6, `step_name` in order, `result.status: "success"`), seq 7 `pairing_attempted` (`action: "pairing.pair"`), seq 8 `pairing_succeeded`, seq 9 `shell_verified`. All rows carry `device_id: "LAB-01"`, `campaign_id: "campaign-ci"`, `actor_id: "ldah-admin@LAB-01"` from the seeded enrollment record. Off-device `verify_ledger.py` printed `chain: OK - 9 rows verified`, `onboarding ledger: OK`, `LEDGER VERIFY OK`. Artifact: `onboarding-poll` (run 51834966994).
- Contracts draft 5: `enrollment.schema.json` records `asset_tag` (optional, pattern `^[A-Za-z0-9._-]+$`) and says the record contains no secrets; `audit.schema.json` adds `onboarding_step`, `audit_chain_broken`, `step`, `step_name`. Tag: `v0.5-contracts`.
- `.gitignore` includes `ci-run/` (local copies of CI artifacts are never committed).

## Slice 7 guardrail core (D52)

- A. Enrollment (`dev.ldah.harness.enrollment`): `EnrollmentStore` loads `files/enrollment/record.json` (app-private) and validates it against `enrollment.schema.json` on startup (`HarnessApplication` -> `HarnessGuardrails.init`). Live fields: `asset_tag`, `device_class`, `campaign_id` (the campaign), `lab_networks`, plus the other required schema fields (`enrollment_id`, `device_id`, `enrolled_at`). The record contains no secrets; sealing at rest (D23) is deferred to the vault slice. A missing or invalid record gives the safe default `DeviceClass.UNENROLLED`: no capture families are allowed and every step is still audited. `UNENROLLED` is a runtime default; the schema stores only `LAB_INFRA` and `TEST_TARGET`.
- B. Persistent ledger (`dev.ldah.harness.audit`): append-only `files/audit/ledger.jsonl`, one canonical JSON row per line, origin chain as above. On startup `LocalAuditLog.openAndVerify` loads the file, recomputes the chain and: valid -> healthy; broken or unreadable -> appends the `audit_chain_broken` audit event and returns healthy = false, and `ScopeGate` refuses to arm any capture family until the chain is repaired. The file survives process death and reboot. There is no update or delete path.
- Off-device verify: `.github/scripts/verify_ledger.py` recomputes the RFC 8785 hash chain in Python from the pulled `onboarding-ledger.jsonl` (no app code used) and, with `--expect-onboarding`, checks the D50 ledger read. `emulator-onboarding.sh` runs it as part of the emulator job and exits nonzero when the chain or the read fails. It verified the real app-produced ledger (run 51834966994: `chain: OK - 9 rows verified`; also `chain: OK - 8 rows verified` on the older run 51828337455 ledger, where the D50 event check correctly reported a mismatch).
- D52 CI result (run 51834966994): process-start log `LDAH_GUARDRAILS device_class=TEST_TARGET campaign=campaign-ci asset=LAB-01 ledger_healthy=true`; onboarding succeeded as `ldah-admin@LAB-01`; pulled ledger re-verified off-device. CI ordering: the onboarding script force-stops the app, seeds `files/enrollment/record.json`, then enables Accessibility, so the app process starts after the record exists. The previous run (51832011495) started its process during the smoke launch before the seed: startup validation kept `device_class=UNENROLLED campaign=pairing-spike asset=<Android ID hash>` and the paired name fell back to the hash form. That run confirmed the safe-default path and the D50 ledger read (`chain: OK - 9 rows verified`), but not the enrolled path. The onboarding script also dismisses a boot-time "Pixel Launcher isn't responding" ANR dialog before it starts onboarding (run 51833022302 hit it during step 1).
- C. Scope gate (`dev.ldah.harness.scope.ScopeGate`): ONE choke point, `ScopeGate.allows(CommandFamily)` (and `denialReason`) driven by `DeviceClass` and ledger health. Deny by default: families not in the allow-set of the class are denied. Audit writes are not a command family; a denied call still writes a ledger row.

  | Command family | UNENROLLED | LAB_INFRA | TEST_TARGET |
  |---|---|---|---|
  | `enrollment` | allow | allow | allow |
  | `state_inventory` | deny | allow | allow |
  | `app_management` | deny | allow | allow |
  | `input_automation` | deny | allow | allow |
  | `screen` (mirror/screenshot/fixtures) | deny | allow | allow |
  | `notification_launch_fixtures` (notification/launch fixtures) | deny | allow | allow |
  | `sensor_probes` | deny | deny | allow |
  | `text_notification_capture` | deny | deny | allow |
  | `credential_vault` | deny | deny | allow |
  | `media_browser` | deny | deny | allow |
  | `persistence` (D71: privileges, keep-alive, guard budget, disarm) | deny | allow | allow |
  | `seat_registry`, `campaign`, `session`, `recovery`, `approval`, `validation`, `helper` | deny | deny | deny |

  With a broken ledger chain every family except `enrollment` is denied with `error_code: "ledger_chain_broken"`; a class denial uses `error_code: "scope_denied"`. Unit test `ScopeGateTest` covers every cell (3 classes x 18 families).
- D. Dispatcher stub (`dev.ldah.harness.commands.CommandDispatcher`): the single entry point `dispatch(family, action, args, commandId)`. It consults `ScopeGate`, writes one ledger row (`event_type: "command"`, `command_family` = family wire name, `result.status` = `denied` or `failed`, `result.error_code` = `scope_denied` / `ledger_chain_broken` / `not_implemented`, `options_hash` per D28) and returns a `DispatchResult`. No real commands exist yet: an allowed call is audited and returns `not_implemented`. Arguments are hashed, never stored. D59 revises the rows: a denial writes `command_rejected`, an allowed call writes `command_received` + `command_finished` (`duration_ms`, `after_state.implementation`) and runs a registered action handler; see Slice 10.
- Acceptance tests: `ScopeGateTest` (gate matrix), `EnrollmentTest` (record validation and safe default), `LocalAuditLogTest` (file persistence across reload, chain verify, tamper detection, `audit_chain_broken` event), `CommandDispatcherTest` (denied row, allowed stub row, broken-chain denial, options hash), plus the existing `AuditChainTest` / `AuditLedgerTest`.

## D53 facts from the D50/D52 runs

- The AVD sometimes boots behind a "Pixel Launcher isn't responding" ANR dialog. It can cover Settings during onboarding step 1. The CI onboarding script dismisses it with `Wait` before onboarding starts (settle loop in `emulator-onboarding.sh`; run 51833022302 hit it). The app itself never touches it.
- Enrollment must be seeded BEFORE the app process starts. The onboarding script force-stops the harness, writes `files/enrollment/record.json` via `run-as`, and only then enables Accessibility and starts the debug entry point, because `HarnessApplication` validates the record at process start (run 51832011495 started its process before the seed and stayed `UNENROLLED` with the hash-form name). On a real phone the same is true: the record arrives while the app is dead. The D55 relay config follows the same rule: force-stop, seed `files/relay/config.json`, then start.
- The Maven Central HTTP 429 retry wait is 45 s (`sleep 45` before the single D48 retry of `assembleDebug` and `testDebugUnitTest`).

## D54 contract schemas

Draft 6 adds the three schemas that were open points before:

- `schemas/command-envelope.schema.json`: the relay-signed command envelope (D20b, D28, D55). Required: `envelope_version` (1), `command_id`, `command`, `command_family`, `device_id`, `campaign_id`, `session_id`, `params`, `options_hash`, `issued_at`, `expires_at`, `signing_key_id`, `signature`. Optional: `operator_id`, `seat_id`, `approval_refs`. The signature is Ed25519 over the RFC 8785 canonical JSON of the envelope without `signature`.
- `schemas/seat.schema.json`: operator seat registry record (D11, D20b). A seat is never a target. No secret is stored: `client_cert_spki_sha256` (pin) and `token_id` (opaque id) only. `status` is `active` or `revoked`; `revoked` requires `revoked_at`.
- `schemas/approval.schema.json`: two-approval record for the D8 destructive actions and D13 release requests. `required_approvals` is 2; `status` is `pending`, `granted`, `denied` or `expired`; `granted` needs two granted approvals, `denied` needs one denied approval. The server checks that approver ids are distinct and differ from the requester.

`audit.schema.json` draft 6 adds the event type `command_rejected` (conditional: `result.status` is `denied` or `failed` and `result.error_code` is required) and the Slice 8 tunnel options object for `options_hash`. All six schema files parse as JSON. Tag: `v0.6-contracts`.

## Slice 8 relay + channel + ADB tunnel (D55)

### A. relay/

- `relay/` is a new top-level directory and not part of the Android build. Language: Node + TypeScript (as D55 requires, so ws-scrcpy-web can live on the same box later; Node is available in this environment and on the runner).
- Zero runtime dependencies: `package.json` has only the devDependencies `typescript` and `@types/node` (exact versions, `package-lock.json` committed). WebSocket framing (RFC 6455 server connection), RFC 8785 canonical JSON and Ed25519 signing use Node built-ins. `npm ci && npm run build` compiles to `relay/dist/` (gitignored); `npm test` runs the relay unit tests.
- `src/main.ts`: wss server (`--host 127.0.0.1 --port 8443 --cert cert.pem --key key.pem --log relay-log.jsonl --key-id relay-ci-1 --device-port 5555`). The Ed25519 command key is generated per process and its SPKI DER Base64 is printed as `RELAY_PUBKEY`; the certificate SPKI SHA-256 is printed as `RELAY_SPKI_PIN`; one local TCP listener per registered device binds `127.0.0.1:<ephemeral>` and prints `RELAY_TUNNEL_PORT device_id=<id> port=<port>`.
- `src/ws.ts` (WebSocket server connection), `src/protocol.ts` (envelope, signature, options hash), `src/jcs.ts` (RFC 8785). `relay/README.md` has the run steps.

### B. Harness -> relay channel

- `dev.ldah.harness.relay`: `PinnedTls` opens wss with certificate pinning. The self-signed per-run certificate is accepted only when SHA-256 of its SubjectPublicKeyInfo equals `spki_sha256` in the config (constant-time compare). Hostname verification (HTTPS endpoint identification) stays on, so the CI certificate carries SAN `IP:10.0.2.2, IP:127.0.0.1, DNS:localhost`.
- Config: release hard-codes `RELEASE_ENDPOINT` and the pinned relay key/pin in `RelayConfigStore`; the debug build may override them with the app-private file `files/relay/config.json` (`endpoint`, `spki_sha256`, `relay_public_key`, `device_port`, `heartbeat_ms`, `signing_key_id`) so CI can use a per-run certificate and key. The release constants are placeholders that fail closed (`isProvisioned()` false -> `LDAH_RELAY_DISABLED reason=not_provisioned`) until the production relay key is provisioned.
- `WebSocketClient`: minimal RFC 6455 client (masked client frames, fragmentation, ping/pong, close) over the pinned TLS socket. No new Android dependency, so dependency verification is unchanged.
- Registration: `{"type":"register","protocol":1,"device_id","asset_tag","device_class","campaign_id"}`; relay answers `{"type":"registered","device_id","campaign_id","signing_key_id"}`. device_id is the enrollment `device_id` (CI: `emulator-5554`); asset_tag is `LAB-01`; device_class and campaign come from the validated enrollment record.
- Heartbeat every `heartbeat_ms` (CI: 3000 ms); the read timeout is 3x the heartbeat, so a silent channel closes. Disconnect (EOF, write error, heartbeat timeout, server close) closes the tunnel and reconnects with exponential backoff 1 s, 2 s, 4 s ... max 30 s, reset after a successful registration.
- Command verification (`CommandEnvelopeVerifier`): Ed25519 against the pinned relay key, then envelope checks (`envelope_version` 1; non-empty `command_id`, `command`, `command_family`, `campaign_id`, `session_id`; `device_id` equal to this device; `options_hash` 64 lowercase hex; `params` object; `issued_at`/`expires_at` date-time; not expired). Unsigned -> `unsigned`; bad signature -> `signature_invalid`; field problems -> `envelope_invalid`; expired -> `envelope_expired`. Every rejection writes an audit row `command_rejected` (`action: relay.command_verify`, `command_family: validation`, `result.status: denied`, `result.error_code`, `reason`, `after_state.command` name only, never arguments) and returns `command_result` denied.
- Ed25519 on the device: pure-Kotlin RFC 8032 verifier (`Ed25519Pure`, `Ed25519Keys`). CI finding (run 51877103912): the platform has no Ed25519 provider on the API 35 emulator and the shipped Conscrypt 2.5.2 (D36, pinned for pairing) has no Ed25519 algorithm either (`NoSuchAlgorithmException: no such algorithm: Ed25519 for provider Conscrypt`). The verifier is the same math as Node's Ed25519, keeps the dependency set unchanged, and is checked against the RFC 8032 test vector 1 and the Node-produced relay envelope vector.
- D56 A: why a local implementation over a vetted library: no Ed25519 provider exists on the API 35 emulator (platform or the pinned Conscrypt), and a vetted JVM/Android Ed25519 library would add a native dependency and change the verified dependency set (D41). The local verifier is **verification-only**: it takes a 32-byte public key and a 64-byte signature; it holds no secret key and never signs. Its checks follow RFC 8032 section 5.1.7 and reject non-canonical inputs: `S >= L` is rejected (no signature malleability), a public key that re-encodes to the identity/small-order torsion point is rejected (`[8]A == identity`, which also rejects the identity key), the public key and R are each decoded strictly, and the two 32-byte encodings are compared with a fixed-loop constant-time equality (`constantTimeEquals`) instead of an early-return byte compare. Tests (`Ed25519VerifyTest`): RFC 8032 vector 1; `S >= L` and `S + L` malleability; torsion/identity public keys including a forged identity signature; wrong-length signature, truncated key, trailing bytes; valid signature under a wrong key; all-zero inputs (no crash); and the constant-time helper. Limit: the arithmetic runs on JVM `BigInteger`, which is not formally constant-time; the constant-time guarantee covers the final comparison only.

### C. ADB tunnel

- Wire: text JSON control messages; binary WebSocket frames are tunnel bytes. One active tunnel per device at a time.
- On a TCP client at the relay listener: relay creates `session_id` (UUID), sends the signed `tunnel.open` command (`command_family: session`, `options_hash` per D28) and buffers early TCP bytes. The harness checks `ScopeGate.relayTunnelDenial()` (enrolled LAB_INFRA/TEST_TARGET with a healthy ledger; UNENROLLED -> `scope_denied`; broken chain -> `ledger_chain_broken`), checks `params.device_port` and `options_hash`, dials `127.0.0.1:5555` on the device (5 s connect timeout; `device_dial_failed` on error), writes `adb_tunnel_opened`, sends `command_result ok` BEFORE starting the device->relay pump (so the relay is active before the first binary frame), then pipes bytes both ways until either side closes.
- On close: both sockets close. `adb disconnect` closes the runner-side TCP -> relay logs `adb_tunnel_closed` and sends a signed `tunnel.close` -> harness closes its device socket, writes `adb_tunnel_closed` (`reason: relay_close`) and sends `tunnel_closed`. If the device side closes first, the harness writes `adb_tunnel_closed`, sends `tunnel_closed`, and the relay logs `adb_tunnel_closed` with that reason. A channel loss closes any open tunnel (`reason: relay_disconnected`).
- A tunnel is a session (D21). Harness ledger rows: `adb_tunnel_opened` and `adb_tunnel_closed` with `session_id`, `options_hash`, `signing_key_id` (relay key), `initiator: controller`, `indicator_location: controller`, `command_family: session`, `reason` on close, and aggregate byte counters in `after_state` (no payload). Relay-side log (`artifacts/relay-log.jsonl`): the same two event types with `session_id`, `options_hash`, `device_id`, `campaign_id`, `reason`, `signing_key_id` ("ledger events on both ends").
- Relay command rejection error codes: `unsigned`, `signature_invalid`, `envelope_invalid`, `envelope_expired`, `options_hash_mismatch`, `device_port_mismatch`, `scope_denied`, `ledger_chain_broken`, `tunnel_already_open`, `device_dial_failed`, `unknown_command`.
- Debug entry: `dev.ldah.harness.relay.RelayDebugActivity` in `app/src/debug/`, exported=false, starts `RelayRunner` and stays in the foreground. Logcat tag `LdahRelay`: `LDAH_RELAY_CONFIG`, `LDAH_RELAY_CONNECTING`, `LDAH_RELAY_CONNECTED ... pin_ok=true`, `LDAH_RELAY_REGISTERED`, `LDAH_TUNNEL_OPENED`, `LDAH_TUNNEL_CLOSED`, `LDAH_COMMAND_REJECTED`, `LDAH_RELAY_DISCONNECTED`.
- D56 B: `WebSocketClient` keeps the minimal RFC 6455 implementation (tests pass, dependency set unchanged). `WsFrames.encode(opcode, payload, mask, fin = true)` now has an explicit `fin` flag. `WebSocketClientTest` covers a message split across frames, a ping / channel frame interleaved with data (the pong is checked, the data message is assembled), the close handshake, and a binary frame over 64 KB (70,000 bytes).
- D56 D: the tunnel listener binds `127.0.0.1` only. One concurrent tunnel per device: a second TCP client on the listener is refused with `RELAY_TUNNEL_BUSY` and a relay log row `{"event_type":"command_rejected","action":"relay.tunnel_open","command_family":"session","result":{"status":"denied","error_code":"tunnel_already_open"}}` (and `RELAY_TUNNEL_NO_CHANNEL` when the device has no channel). The harness also answers a second `tunnel.open` with `tunnel_already_open` (`RelayChannelTest.secondTunnelIsRefusedWithTunnelAlreadyOpen`).
- Unit tests (`RelayChannelTest`, 15 tests): a Node-produced signed envelope vector verifies on Kotlin (cross-language RFC 8785 + Ed25519), unsigned/tampered/wrong-key/expired/other-device rejections, the RFC 8032 test vector 1, Base64 round trip, WebSocket frame round trip and RFC accept key, debug config parse and fail-closed placeholder pin, tunnel gate denial per class and ledger health, a real loopback tunnel test (open, pipe both ways, close from relay, `adb_tunnel_opened` / `adb_tunnel_closed` rows with session_id, options_hash, signing_key_id, initiator, indicator_location), and the second-tunnel refusal. `Ed25519VerifyTest` (D56 A) and `WebSocketClientTest` (D56 B) are separate classes. Local total: 82 JVM unit tests, 0 failures; relay `npm test`: 4 tests, 0 failures.

### CI (`.github/scripts/emulator-relay.sh`, non-gating like the rest of the emulator job)

- The emulator job builds the relay after downloading the APK (`cd relay && npm ci && npm run build`). `emulator-all.sh` runs the relay script last.
- The relay script generates a self-signed EC P-256 certificate for the run (SAN `IP:10.0.2.2, IP:127.0.0.1, DNS:localhost`), computes its SPKI SHA-256 pin, starts the relay on the runner at `127.0.0.1:8443`, force-stops the app, seeds `files/relay/config.json` via `run-as` (endpoint `wss://10.0.2.2:8443`, the pin, `RELAY_PUBKEY`, device port 5555), sets CI-only `service.adb.tcp.port 5555` under `adb root` and starts `RelayDebugActivity` (exported=false needs `adb root`, CI only), then `adb unroot` so the guest adbd on 5555 runs as the shell user. It reads `RELAY_TUNNEL_PORT`, runs `adb connect 127.0.0.1:<tunnel_port>`, checks that `adb -s 127.0.0.1:<tunnel_port> shell id` contains `uid=2000(shell)`, runs `adb disconnect`, waits for the closes, pulls the ledger with `run-as`, runs `verify_ledger.py --expect-tunnel --relay-log artifacts/relay-log.jsonl` (chain recompute, tunnel rows with matching session_id/options_hash/controller initiator/relay signing key, opened before closed, relay log carries the same session_id/options_hash pair), stops the relay with SIGTERM and checks both sides logged the close. Artifact: `relay-tunnel` (`relay-poll.txt`, `relay-stdout.txt`, `relay-log.jsonl`, `relay-ledger.jsonl`, `relay-logcat.txt`, `relay-cert.pem`).
- Local relay check before CI: relay unit tests (`npm test`, 4 tests) pass and a local fake-harness run against `relay/dist/main.js` showed registration, a signed `tunnel.open` that verifies with `RELAY_PUBKEY`, TCP<->WebSocket binary piping in both directions, `adb_disconnect` closing the tunnel with a signed `tunnel.close`, and matching `adb_tunnel_opened` / `adb_tunnel_closed` rows in the relay log.

D55 CI result (run 51879042369, both jobs green; emulator API 35): the relay registered the harness (`RELAY_DEVICE_REGISTERED device_id=emulator-5554 asset_tag=LAB-01 device_class=TEST_TARGET campaign_id=campaign-ci`), pinned TLS connected (`LDAH_RELAY_CONNECTED endpoint=wss://10.0.2.2:8443 pin_ok=true`), signed `tunnel.open` verified (relay log carries the same session_id and `options_hash` `74b46516...c053`), the tunnel opened on relay port 45943, and `adb -s 127.0.0.1:45943 shell id` returned `uid=2000(shell)`. `adb disconnect` closed the tunnel (`RELAY_TUNNEL_CLOSED reason=adb_disconnect`; harness `LDAH_TUNNEL_CLOSED session=5a82b913-34e1-40f2-be01-5dc7d44147db reason=relay_close`), the relay stopped (`RELAY_STOPPED`), the harness logged `LDAH_RELAY_DISCONNECTED`, and the pulled ledger has 11 rows: the 9 onboarding rows plus seq 10 `adb_tunnel_opened` and seq 11 `adb_tunnel_closed` (`device_id: emulator-5554`, `campaign_id: campaign-ci`, `command_family: session`, `session_id: 5a82b913-34e1-40f2-be01-5dc7d44147db`, `options_hash: 74b46516b1f90b63a2d8910115547ab166a322c135c86f8393441e24d328c053`, `signing_key_id: relay-ci-1`, `initiator: controller`, `indicator_location: controller`, close `reason: relay_close`, `after_state` bytes_to_device 422 / bytes_to_relay 845). Off-device `verify_ledger.py --expect-tunnel --relay-log` printed `chain: OK - 11 rows verified`, `tunnel ledger: OK`, `relay log: OK ... matches the harness ledger`, `LEDGER VERIFY OK`. Artifact: `relay-tunnel` (`relay-poll.txt`, `relay-stdout.txt`, `relay-log.jsonl`, `relay-ledger.jsonl`, `relay-logcat.txt`, `relay-cert.pem`). The onboarding artifact of the same run also verified (`chain: OK - 9 rows verified`).

D55 CI findings (earlier runs of this slice):
- Run 51876087523: relay script checked the ledger before startup logcat (logcat was cleared after `am start`) and printed a false "enrollment record present: no" from a broken `sh -c` quoting. Both fixed: logcat is cleared before the start, the enrollment check reads the record, and a failed registration dumps relay logcat and crash logs.
- Run 51877103912: `NoSuchAlgorithmException: no such algorithm: Ed25519 for provider Conscrypt` on API 35. Fixed with the pure-Kotlin RFC 8032 verifier above.
- Run 51878169923: tunnel opened and `uid=2000(shell)` passed over it, but the ledger was pulled before the slow affine-coordinate Ed25519 verify of `tunnel.close` finished (10 rows, no close row). Fixed with extended twisted Edwards coordinates (no modular inversion in the scalar multiplication loop) and the script now waits for `LDAH_TUNNEL_CLOSED` before pulling the ledger. The ledger row's `device_id` is the enrollment `device_id` (`emulator-5554`); the onboarding rows of the same ledger use the asset tag (`LAB-01`) as `device_id` (D49 behavior).

## Slice 9 ws-scrcpy-web behind the relay tunnel (D57)

### PHASE0-01 (D33 fallback): reduced profile patch

- Upstream: `https://github.com/bilbospocketses/ws-scrcpy-web`, tag `v0.5.13`, commit `e5eb76e10194aa6396a6b250169e3bad283a9abc`. Requires Node >= 24 (workflow uses `actions/setup-node@a0853c24544627f65ddf259abe73b1d18a591444`, tag v5.0.0, SHA-pinned per D43).
- PHASE0-01 result: upstream v0.5.13 has **no configuration switch** for mirror-only (input), the ADB shell, the file manager, mDNS/network scanning, one operator session per device, or the listen address. The server registers `RemoteShell`, `FileListing` and the scan path handler unconditionally, forwards browser control messages to scrcpy-server, and calls `server.listen(port)` with no host. Only ports, TLS, `frameAncestors`, `allowedHosts`, `installMode`, `firstRunComplete`, `allowRemoteAdmin`, paths and scan tuning are configuration.
- D33 fallback: `tools/ws-scrcpy-web/ldah-reduced-profile.patch` is applied to the pinned commit at CI build time. Patch changes:
  - `src/server/ScrcpyConnection.ts`: mirror-only (every browser -> server message is dropped, so the control channel never reaches the device); one operator session per device (a second stream WebSocket for an active serial is closed with `4005` / `[LDAH] one operator session per device`, released when the session ends).
  - `src/server/index.ts`: `RemoteShell` (ADB shell) and `FileListing` (file manager) are not registered; the `/ws-scan` path handler (mDNS scan) is not registered.
  - `src/server/api/DeviceDiscoveryApi.ts`: `POST /api/devices/scan` and `GET /api/devices/scan/subnet` answer `403`.
  - `src/server/api/CapabilitiesApi.ts`: `/api/capabilities` reports `shell: false`, `shellReason: "disabled in the LDAH reduced profile"`.
  - `src/server/services/HttpServer.ts`: the HTTP and HTTPS listeners bind `127.0.0.1` only.
- Configuration (no patch): HTTPS with a per-run self-signed certificate at `<dataRoot>/tls/cert.pem` and `key.pem`; login on (first-user lockdown via `POST /api/users` with the instance token cookie from a loopback document GET, then `POST /api/auth/login`); `frameAncestors: ["https://controller.ldah.internal"]` (eventual controller origin; response `Content-Security-Policy: frame-ancestors 'self' https://controller.ldah.internal`); `firstRunComplete: true`, `installMode: "user"`; `WS_SCRCPY_NO_BROWSER=1`, `WS_SCRCPY_SKIP_BOOT_LATEST=1`; `ANDROID_ADB_SERVER_PORT=5038` so ws-scrcpy-web's bundled adb server is separate from the runner adb (5037).
- Local checks before CI: the patch applies cleanly to a clean checkout of the pinned commit (`git apply --check`); patched upstream type-checks and builds (`npx tsc --noEmit`, `npm run build` exit 0); a local patched run bound `127.0.0.1:8123` and `127.0.0.1:8444` only, returned the `frame-ancestors` header, reported `/api/capabilities` `shell: false`, answered `403` to the scan POST, completed lockdown and login, served the sign-in page before login and the embed page after login.

### CI (workflow + `.github/scripts/emulator-relay.sh`, non-gating emulator job)

- Workflow steps added to the emulator job: Node 24 (`setup-node` v5.0.0, pinned), clone ws-scrcpy-web at the pinned commit into `ws-scrcpy-web/` (gitignored), apply the patch, `npm ci`, stage the vendored scrcpy-server seed (`scripts/stage-seed-scrcpy-server.mjs`), pre-populate the documented dependencies folder (node symlink, bundled adb from Google platform-tools), `npm run build`, `npx playwright install --with-deps chromium` (upstream recipe: remove `/etc/apt/sources.list.d/google-chrome.list` first). `tools/**` is added to the workflow trigger paths. Artifact `ws-scrcpy-web`: `ws-scrcpy-frame.png` (D57 step 5 screenshot), `wssw-devicelist.txt`, `wssw-capture.txt`, `wssw-log.txt`, `wssw-stdout.txt`, `wssw-data/logs/ws-scrcpy-web.log`.
- `emulator-relay.sh` gains a Slice 9 stage after the Slice 8 ledger verification, while the relay and its tunnel listener stay up: start ws-scrcpy-web with the D21 configuration above; lockdown and login; connect ws-scrcpy-web's bundled adb (`dependencies/adb/adb`, server port 5038) to the relay tunnel endpoint `127.0.0.1:<port>`; confirm ws-scrcpy-web sees the device through the multiplexed device-list WebSocket (`/?action=multiplex`, channel code `GTRC`; `tools/ws-scrcpy-web/device-list.mjs`); open `/embed.html?device=<serial>&codec=h264&audio=false&keyboard=false` in headless Chromium (Playwright), wait for decoded frames, screenshot the page (`artifacts/ws-scrcpy-frame.png`), and while the stream is live run `adb -s <serial> shell ps -A` over the bundled adb to confirm `com.genymobile.scrcpy.Server` runs as the shell user (`user: shell`) and record `/proc/uptime` (boot-to-frame); then `adb disconnect`, wait for the second tunnel close on both sides, pull the ledger and re-run `verify_ledger.py --expect-tunnel --relay-log` (two tunnel pairs), stop ws-scrcpy-web, and stop the relay. Result lines: `RESULT: ws-scrcpy-web device list saw the relay tunnel endpoint`, `RESULT: ws-scrcpy-web page decoded frames, screenshot artifacts/ws-scrcpy-frame.png`, `RESULT: com.genymobile.scrcpy.Server running as the shell user on the device`, `RESULT: ledger shows the ws-scrcpy-web tunnel open/close pair`.
- D57 CI result (run 51890117206, both jobs green; emulator API 35): ws-scrcpy-web listed `127.0.0.1:8123` and `127.0.0.1:8444` only; lockdown and login `{"ok":true}`; `Content-Security-Policy: frame-ancestors 'self' https://controller.ldah.internal`; `/api/capabilities` `{"shell":false,"shellReason":"disabled in the LDAH reduced profile"}`; scan POST refused `{"error":"device scanning is disabled in the LDAH reduced profile"}`. Its bundled adb (server port 5038) connected to the relay tunnel endpoint (`RELAY_TUNNEL_PORT device_id=emulator-5554 port=40069`, `connected to 127.0.0.1:40069`), and the multiplexed device list saw it (`LDAH_SCRCPY_DEVLIST {"ok":true,"device":"127.0.0.1:40069","listed":[{"udid":"127.0.0.1:40069","state":"device"}],...}`). The embed page in headless Chromium rendered a frame: status `connected · h264 · 446x992`, `frames: 11`, first decoded frame logged by `WebCodecsPlayer` (`display=446x992 coded=448x994`), screenshot `artifacts/ws-scrcpy-frame.png` (20,449 bytes) in artifact `ws-scrcpy-web` (with `wssw-capture.txt`, `wssw-devicelist.txt`, `wssw-log.txt`, `wssw-data/logs/ws-scrcpy-web.log`); the screenshot shows the emulator screen (status bar, the `LDAH` app, the embed page's right-hand toolbar). Boot-to-frame: device `/proc/uptime` 204 s at frame time (the device had already run the earlier emulator stages); scrcpy session started 03:32:29.262Z, first config/keyframe 1459/1460 ms, first media frame 1511 ms later, browser decoded frame right after; the session lasted 3311 ms (server 10 frames, browser 11 decoded). Device process check while streaming: `shell 5449 sh sh -c CLASSPATH=/data/local/tmp/scrcpy-server.jar app_process / com.genymobile.scrcpy.Server 5.0 max_size=992 max_fps=15 audio=false scid=281b7098 ...` (user `shell`). `adb disconnect` closed the stream tunnel: second tunnel session `71c92ffc-72a2-4cbb-82cd-8e7eb5669ee0`, seq 12 `adb_tunnel_opened` / seq 13 `adb_tunnel_closed` (`reason: relay_close`, `bytes_to_device: 737245`, `bytes_to_relay: 73608`); ledger has 13 rows (`chain: OK - 13 rows verified`, `tunnel ledger: OK - 2 tunnel session(s)`), relay log `opened=2 closed=2`, `LEDGER VERIFY OK`; relay stopped cleanly. Final result lines: `RESULT: ws-scrcpy-web device list saw the relay tunnel endpoint`, `RESULT: ws-scrcpy-web page decoded frames, screenshot artifacts/ws-scrcpy-frame.png`, `RESULT: com.genymobile.scrcpy.Server running as the shell user on the device`, `RESULT: ledger shows the ws-scrcpy-web tunnel open/close pair`, `RESULT: relay channel + ADB tunnel + ws-scrcpy-web stream completed (...)`.
- D57 CI findings (earlier runs of this slice):
  - Run 51886549091: the ws-scrcpy-web stdout redirect was relative inside the `cd ws-scrcpy-web` subshell, so the redirect failed and the server never started. Fixed with an absolute artifacts path (`ART="$PWD/artifacts"`).
  - Run 51887478785: ws-scrcpy-web started and the device list saw the tunnel endpoint, but the embed page requested `ws://127.0.0.1:8444/...` (the embed page defaults to `secure=false`), the HTTPS listener closed the handshake (`WebSocket closed with code 1006`). Fixed with `secure=true` in the embed URL.
  - Run 51888400540: the page decoded 11 frames and wrote the screenshot; the ps check found no scrcpy line because plain `ps -A` truncates NAME when stdout is a pipe. The probe now runs as soon as frames arrive (the stream lives only while the page is connected) and reads `ps -A -o USER,PID,NAME`.
  - Run 51889259952: the probe ran during the stream but the Android 15 kernel comm is `app_process`, not `com.genymobile.scrcpy.Server` (both `app_process` rows were user `shell`). Fixed by reading `ps -A -o USER,PID,NAME,ARGS` (full command line, matched on `com.genymobile.scrcpy.Server`) with a `/proc/<pid>/cmdline` fallback.
  - Upstream log notes: `NodePtyResolver` reports `remote shell unavailable`, consistent with the disabled shell; the `cookiePolicy` warning is for the plain HTTP probe only (all functional checks use HTTPS).

## D58 (review follow-up on slice 9)

- `scrcpy_server_started` / `scrcpy_server_stopped` (D21): emitted by the harness itself. While a tunnel is open, `ScrcpyServerWatcher` polls the device with its own shell (`sh -c "ps -A -o USER,PID,NAME,ARGS"`, 750 ms; logcat `LDAH_SCRCPY_POLL session=... ps_lines=... other_users=... scrcpy=...`). The match is on the argv token `com.genymobile.scrcpy.Server` because the Android 15 kernel comm is `app_process`. One row each per tunnel session: `started` when the process first appears, `stopped` when it disappears (`reason: process_gone`) or when the tunnel closes (`reason` = the tunnel close reason). Rows carry `session_id`, `signing_key_id`, controller `initiator`/`indicator_location`, and `options_hash` for the D28 scrcpy-server options object `{"args":[...],"scrcpy_server_version":"<version>"}` built from the observed argv (tokens after the marker: first token is the version, for example `5.0`, the rest are the argument strings). `after_state`: `pid`, `user`, `comm`, `scrcpy_server_version`, `matched`. Arguments are hashed, never stored. Logcat: `LDAH_SCRCPY_SERVER_STARTED`, `LDAH_SCRCPY_SERVER_STOPPED`. Unit tests: `ScrcpyServerWatcherTest` (parse argv/comm, started+stopped pair on tunnel close, process gone while the tunnel stays open, no rows when the poll never sees scrcpy-server).
- `frame-ancestors` placeholder stays at `https://controller.ldah.internal` in slice 9; slice 11 resolves it to the relay origin (`https://127.0.0.1:8443` in CI, see D61 below).
- The four slice 9 CI findings (relative redirect path in the `cd` subshell, embed URL `secure=true`, pipe-truncated `ps -A`, Android 15 comm name `app_process`) are recorded in the Slice 9 findings list above.

D58 CI result (run 51895877192, emulator API 35): the watcher polled 13 times during the 10 s ws-scrcpy-web stream but the ledger has 0 `scrcpy_server_started` and 0 `scrcpy_server_stopped` rows. The poll line shows why: `LDAH_SCRCPY_POLL session=... ps_lines=4 scrcpy=none sample=USER PID NAME ARGS | u0_a209 ... dev.ldah.harness ... | u0_a209 ... sh ... | u0_a209 ... ps`, `LDAH_SCRCPY_POLL_SUMMARY ... polls=13 scrcpy_seen=no`. The harness app uid (untrusted app, `hidepid` on `/proc`) sees only its own processes; in the same run `adb shell ps` shows `shell ... sh -c CLASSPATH=/data/local/tmp/scrcpy-server.jar app_process / com.genymobile.scrcpy.Server 5.0 ...`. So polling from the harness app cannot see scrcpy-server on this platform without a new protocol or privilege. D58 fallback applied: the reason is recorded, the watcher stays in the code (unit tests cover the visible case; rows are emitted when the process list is visible) and the two rows are left for the controller slice. CI prints `RESULT: WARN ...` for the absent rows, not a failure.

## Slice 10 operator command channel and input family (D59)

Design rule: the mirror stays mirror-only. Touch is our own command: relay -> harness -> Accessibility / `input` tap. Every input is an audited command, gated by the scope gate.

### A. Relay operator API (HTTPS, same certificate)

- `POST /v1/devices/{device_id}/commands`, body `{"family":"input","action":"tap|swipe|key","args":{...}}`, header `Authorization: Bearer <token>`. CI authenticates with a static per-run operator token (`--operator-token`, random hex, never printed); seat identity comes later. Token check compares SHA-256 digests with `crypto.timingSafeEqual`. Missing/wrong token 401; unknown path 404; wrong method 405; invalid body 400; unknown or offline device 409.
- `relay/src/commands.ts` validates exactly: tap `{x,y}`, swipe `{x1,y1,x2,y2,duration_ms}`, key `{key: "back"|"home"|"recents"}`; integers in 0..20000 (duration 0..60000); no extra fields.
- The relay signs an Ed25519 envelope with the existing process key: `command: "input.<action>"`, `command_family: "input_automation"`, `params: args`, `options_hash: SHA-256(RFC 8785 args)` (D28), fresh `command_id` and `session_id`, and pushes it down the open device channel. The POST waits for the harness `command_result` (default 15 s, `--command-timeout-ms`) and returns `{command_id, status, error_code, duration_ms, implementation}`; `status` is `ok`, `failed`, `denied` or `timeout` (timeout answers 504). Log lines: `RELAY_OPERATOR_COMMAND`, `RELAY_OPERATOR_RESULT`, `RELAY_OPERATOR_COMMAND_REJECTED`, `RELAY_OPERATOR_AUTH_REJECTED`.
- Relay `register` now also accepts `device_class: "UNENROLLED"`: a device without a valid enrollment record can still connect, and the harness scope gate denies its input commands and writes the audit row (D59 denied case). The relay still only format-checks the claim (D56 C).

### B. Harness command path

- `RelayClient`: after signature verification, `tunnel.open` / `tunnel.close` go to the tunnel as before (with the tunnel options hash check); `input.*` goes to the `input` path; anything else is rejected `unknown_command`.
- Input path: `command_family` must be `input_automation`; the envelope `options_hash` must equal `SHA-256(RFC 8785 params)` (otherwise `options_hash_mismatch` rejection row); then `CommandDispatcher.dispatch(family, action, args, commandId, signingKeyId, sessionId)`.
- `CommandDispatcher` (the single choke point, extended stub): `ScopeGate.denialReason(INPUT_AUTOMATION)` decides. Allowed on LAB_INFRA and TEST_TARGET; UNENROLLED -> `scope_denied`; broken ledger chain -> `ledger_chain_broken`.
- Ledger rows: denial -> one `command_rejected` row (`action: "input.tap"`, `command_family: "input_automation"`, `result.status: "denied"`, `result.error_code`, `options_hash`, `signing_key_id`, `session_id`, controller `initiator`/`indicator_location`, `after_state.command`). Allowed -> `command_received` (`result.status: "queued"`) then `command_finished` (`duration_ms`, `result.status: "success"|"failed"`, `result.error_code` on failure, `after_state.implementation`: `accessibility` | `shell` | `none`). Arguments are hashed only (`options_hash`), never stored. `audit.schema.json` draft 7 adds `command_received`, `command_finished` and requires `duration_ms` on `command_finished`.
- `InputExecutor` (`dev.ldah.harness.commands`): tap and swipe use Accessibility `dispatchGesture` (waits for the gesture result callback, 3 s timeout); key uses `performGlobalAction` (back / home / recents). Shell `input` is the fallback. The outcome records which one ran (`accessibility` first, `shell` only when Accessibility is unbound or refused/cancelled, `none` + `input_failed` when both fail).
- The harness answers `command_result` with `status` `ok` / `failed` / `denied`, `error_code`, `duration_ms` and `implementation`; the relay logs and returns them.
- Unit tests: `CommandDispatcherTest` (received/finished pair, rejected row, duration, implementation, cross-language tap options hash), `InputExecutorTest` (argument validation, accessibility first, shell fallback, both failing), `relay/src/commands.test.ts` (request validation, options hash, signed `input.tap` envelope).

### C. CI acceptance (`.github/scripts/emulator-relay.sh`, non-gating emulator job)

- Slice 10 stage runs after Slice 9 with the relay still up: takes a `uiautomator dump` of the foreground debug activity and reads the tap coordinates from the dump (`tools/relay/ui.py pick ... LDAH_TAP_TARGET`: the centre of the debug-only button `LDAH_TAP_TARGET`, never hard-coded). The debug activity also shows a counter label `TAPS=<n>`; the button increments it. POSTs `input` `tap` at that centre over HTTPS with the operator token (one retry loop if the channel is briefly reconnecting), measures the round-trip (relay POST -> result), takes a second dump and requires `TAPS=1` (the diff `TAPS=0` -> `TAPS=1` is printed too).
- Denied case: force-stops the harness, removes `files/enrollment/record.json`, restarts `RelayDebugActivity`, waits for the new `RELAY_DEVICE_REGISTERED` (`device_class=UNENROLLED`), POSTs a tap and expects `status: denied`, `error_code: scope_denied`.
- Pulls the ledger and runs `verify_ledger.py --expect-tunnel --relay-log ... --expect-command <command_id> --expect-denied`: chain, both tunnel pairs, `command_received` -> `command_finished` for the tap (input_automation, relay key, controller initiator, options_hash, result success, `duration_ms`, `after_state.implementation`) and a `command_rejected` row with `scope_denied`. Artifacts added to `relay-tunnel`: `input-before.xml`, `input-after.xml`, `input-command.json`.

D59 CI result (run 51894029142 and 51895877192, emulator API 35):
- Allowed tap (run 51895877192): target from the dump `{"text":"LDAH_TAP_TARGET","x":540,"y":1320,"bounds":[63,1257,1017,1383]}`; POST response `{"command_id":"790877ed-aea4-42a1-b245-5d5d6e912234","duration_ms":164,"error_code":null,"implementation":"accessibility","status":"ok"}`. Round-trip latency relay POST -> result: 233 ms (harness executor 164 ms, Accessibility path). Screen diff `{"changed":true,"added":["TAPS=1"],"removed":["TAPS=0"]}`. Logcat `LDAH_COMMAND_FINISHED command_id=790877ed-... command=input.tap status=ok error_code= duration_ms=164 implementation=accessibility`. Ledger: seq 14 `command_received`, seq 15 `command_finished` (`command_family: input_automation`, `signing_key_id: relay-ci-1`, `initiator`/`indicator_location: controller`, `duration_ms: 164`, `after_state.implementation: "accessibility"`, options_hash `2cc95a7c9cf87cce54eea3b367394662ab8e12273af22bf8f57dc2a7472b2b1d`).
- Denied case (UNENROLLED, same run): enrollment record removed, `LDAH_GUARDRAILS device_class=UNENROLLED campaign=pairing-spike asset=aa80d7482922a6d9 ledger_healthy=true enrollment=record_missing`; relay registered `device_id=aa80d7482922a6d9 device_class=UNENROLLED`; POST response `{"command_id":"bc1b4da5-ac75-4a69-a02f-cdff8f48dded","duration_ms":0,"error_code":"scope_denied","implementation":null,"status":"denied"}`; round-trip 62 ms; ledger seq 16 `command_rejected` (`action: input.tap`, `command_family: input_automation`, `result.status: denied`, `error_code: scope_denied`, same options_hash, controller initiator, `signing_key_id: relay-ci-1`).
- Off-device verify: `chain: OK - 16 rows verified`, `tunnel ledger: OK - 2 tunnel session(s)`, `relay log: OK - opened=2 closed=2`, `command ledger: OK`, `denied ledger: OK`, `LEDGER VERIFY OK`.

Final CI run 51896895851 (both jobs green: `build` success, `emulator-smoke` success): all `RESULT:` lines pass. Tap `command_id=d00fec8c-216f-4ced-8312-72af7ffcc844`, harness `duration_ms=134`, round-trip relay POST -> result 190 ms, `implementation=accessibility`, dump diff `TAPS=0` -> `TAPS=1`; UNENROLLED device `020c635865f8ad93` denied with `scope_denied` in 49 ms; ledger 16 rows with `command_received` seq 14, `command_finished` seq 15, `command_rejected` seq 16; `verify_ledger.py` printed `chain: OK - 16 rows verified`, `command ledger: OK`, `denied ledger: OK`, `LEDGER VERIFY OK`. D58 prints only the WARN line above (the app uid cannot see other-uid processes). Artifact: `relay-tunnel` (`input-before.xml`, `input-after.xml`, `input-command.json`, `relay-ledger.jsonl`, `relay-poll.txt`, `relay-logcat.txt`).

D59 CI findings (earlier runs of this slice):
- Run 51894029142: the allowed tap POST hit 409 `device_not_registered`. The harness channel had dropped with `LDAH_RELAY_DISCONNECTED reason=SocketException` about 9 s after the last tunnel traffic, while the CI was opening Android Settings (the app was backgrounded). Fix: the debug-only `RelayDebugActivity` carries the tap target and counter, so the harness stays in the foreground during the check; the CI retries a 409 for up to 10 s while the channel reconnects; the disconnect log now carries `detail=` and `heartbeats_sent=`/`heartbeat_acks=`.
- Run 51894029142: the harness Accessibility service was not bound after the Slice 8 `am force-stop`; the Slice 10 stage re-asserts `enabled_accessibility_services`/`accessibility_enabled` and waits for `LDAH_A11Y_CONNECTED` (run 51895877192 shows `LDAH_A11Y_CONNECTED`).
- Run 51894029142: `date +%s%3N` printed a negative latency for the denied call (`-780 ms`); both round-trips now use `date +%s%N` with integer division.
- Run 51895877192: the denied result check matched `"status":"denied"` before `"error_code":"scope_denied"` in the relay's canonical JSON (keys sorted, `error_code` first) and printed `FAIL UNENROLLED denial not observed` although the response and ledger row were correct; the check now tests both substrings separately.

## D60 small closures and Slice 11 controller page (D61)

### A. D60 closures

1. **Heartbeat / channel drop (README answer).** The CI now captures, after the Slice 10 tap: the harness process state (`dumpsys activity processes ... dev.ldah.harness`), the `LdahRelay` connect / disconnect / heartbeat logcat lines, and the count of `LDAH_RELAY_DISCONNECTED` lines (`artifacts/relay-heartbeat.txt`).
   - Result in the green run (51905940580): `disconnect_count=0`. Logcat has `LDAH_RELAY_CONNECTED ... pin_ok=true` and `LDAH_RELAY_REGISTERED` and no disconnect until the relay is stopped at the end of the run: `LDAH_RELAY_DISCONNECTED reason=server_closed heartbeats_sent=8 heartbeat_acks=8` (a clean close, caused by the relay stop). The next line is the expected reconnect attempt `ConnectException ... ECONNREFUSED` (relay gone).
   - Process state at that point: `*APP* UID 10209 ProcessRecord{76501b4 5166:dev.ldah.harness/u0a209} ...` while the debug-only `RelayDebugActivity` is the foreground activity and Accessibility is bound. The process is not cached.
   - The one observed drop (run 51894029142) happened while the CI had opened Android Settings, so the harness app was in the background. It was logged as `reason=SocketException`: an I/O error on the WebSocket, not a normal close. That build did not log the exception detail or the heartbeat counters. After the harness stays in the foreground (tap target in `RelayDebugActivity`), it did not reproduce in any later run (51895877192, 51896895851, 51902089350, 51904245313, 51905940580); every heartbeat sent was acked. A backgrounded / cached process state was not tested again.
2. **Shell fallback through the Kadb shell.** `InputExecutor.kt` `KadbShellInput` (replaces `ShellInput`) runs `input` through `Kadb.create("127.0.0.1", devicePort).shell(command)` with the harness Kadb key (`KadbCert.configure` with `SealedKeyStore`) and requires exit code 0; a failure logs `LDAH_SHELL_INPUT_FAILED`. The command runs in the Kadb shell session (UID 2000), not in the app process. New test `InputExecutorTest.withAccessibilityDisabledTheFallbackPathIsExercised` (Robolectric, Accessibility disabled, asserts the shell path).
3. **Static operator token is temporary.** The operator API uses a static per-run token (`--operator-token`) and the controller page keeps it in `sessionStorage`; seat identity and seat tokens come in a later slice (see Open points).
4. **`ScrcpyServerWatcher`.** The in-app watcher code and its test stay. On API 35 the app uid sees only its own processes (`hidepid`), so the `scrcpy_server_started` / `scrcpy_server_stopped` rows now come from the controller side (relay ADB poll, part B below).

CI acceptance (D60 stages in `.github/scripts/emulator-relay.sh`, result values from run 51905940580):
- Accessibility disabled (`settings put secure accessibility_enabled 0`, `settings delete secure enabled_accessibility_services`), then POST `input` `tap`: response `{"command_id":"ce4b4487-684a-4e13-b55f-db3eef6bc0b1","duration_ms":446,"error_code":null,"implementation":"shell","status":"ok"}`; dump shows `TAPS=2` (the accessibility tap had made `TAPS=1`); logcat `LDAH_COMMAND_FINISHED ... implementation=shell`; Accessibility is re-enabled after. Ledger: `command_received` seq 16 -> `command_finished` seq 17, `after_state.implementation: "shell"`.
- `verify_ledger.py` adds `--expect-shell-command <id>` (same check as `--expect-command`, requires `implementation: "shell"`).

### B. Slice 11: controller page v0, sessions, touch overlay (D61)

Relay (`relay/src/main.ts`, `relay/src/scrcpy.ts`, `relay/web/`):
- New args: `--wssw-origin <url>` (ws-scrcpy-web origin for the page CSP), `--adb-bin <path>` and `--adb-server-port <n>` (bundled adb used for the scrcpy observation).
- `register` accepts optional `display: {w, h}` (integers 1..20000). The harness reads the display size with `WindowManager` / `currentWindowMetrics` (API 30+) and logs `LDAH_DISPLAY width=1080 height=2400` before connecting.
- Registry keeps offline devices (`online: false`, `last_seen`) so the device list can show them. The heartbeat timeout loop checks only online channels (`device.online && device.ws`), never offline registry records.
- `GET /`, `/controller.js`, `/controller.css`: controller page, no auth (it has the operator token box, token kept in `sessionStorage`). CSP: `default-src 'self'; script-src 'self'; style-src 'self'; frame-src 'self' <wssw-origin>; frame-ancestors 'none'; base-uri 'none'; form-action 'none'`.
- `GET /v1/devices` (Bearer token): `{devices: [{device_id, asset_tag, device_class, campaign_id, online, last_seen, display, session, tunnel_state, tunnel_endpoint}]}`.
- `POST /v1/devices/{id}/commands`: as Slice 10; when a session is open, the command uses the session's `session_id` (and writes rows with that id).
- `POST /v1/devices/{id}/sessions`: signs and sends `session.start` (`command_family: session`, params `{}`, options_hash `44136fa3...` = SHA-256 of `{}`). Errors: `403 session_denied` (scope gate refused), `409 device_not_registered`, `409 tunnel_not_open`, `409 session_already_open` (with the open `session_id`). On success `200 {session_id, device_id, asset_tag, display, tunnel_endpoint, ws_scrcpy_url}` where `ws_scrcpy_url` is `<wssw-origin>/embed.html?device=<127.0.0.1:tunnel_port>&codec=h264&audio=false&keyboard=false&maxSize=1024&secure=true`. The relay starts the scrcpy ADB watch for the session.
- `DELETE /v1/devices/{id}/sessions/{session_id}`: signs and sends `session.end` (params `{"reason":"controller_closed"}`; reason allowlist `controller_closed|session_timeout|device_disconnected`). `404 session_not_found`, `200 {session_id, status: ok, duration_ms, error_code}`, `502` when the device result is not ok. The relay stops the scrcpy watch.
- Relay-side scrcpy observation: while a session is open the relay polls `adb -s 127.0.0.1:<tunnel_port> shell ps -A -o USER,PID,NAME,ARGS` every 750 ms (`ANDROID_ADB_SERVER_PORT=<adb-server-port>`, bundled adb). On a transition it writes relay-log rows (`scrcpy_server_started` / `scrcpy_server_stopped`) and sends signed `scrcpy.server.started` / `scrcpy.server.stopped` envelopes (`command_family: screen`, `session_id` = controller session, `options_hash` from the observed argv, params `{version, pid, user, comm[, reason]}`). Logs: `RELAY_SCRCPY_POLL_START`, `RELAY_SCRCPY_SERVER_STARTED`, `RELAY_SCRCPY_SERVER_STOPPED`, `RELAY_SCRCPY_POLL_STOP ... polls=<n> scrcpy_seen=yes|no`.
- If the device channel or tunnel closes during a session, the relay clears the session, stops the watch (sends `scrcpy.server.stopped` with `process_gone`/`device_disconnected` when a process was seen) and writes a relay-log `session_ended` row (`reason: device_disconnected`). No `session.end` command is sent to the harness in that path (see Open points).

Harness (`RelayClient.kt`, `RelayAudit.kt`, `RelayRunner.kt`):
- `session.start` / `session.end` are handled with the relay-tunnel denial gate (`sessionGate = { guard.scopeGate.relayTunnelDenial() }`); an unknown session answers `session_not_active`. `sessionStart` / `sessionEnded` rows: `event_type` `session_started` / `session_ended`, `command_family: session`, `action: session.start` / `session.end`, `initiator: controller`, `indicator_location: controller`, `session_type: mirror`, `actor_type: harness`, `signing_key_id` relay key.
- `scrcpy.server.started` / `scrcpy.server.stopped`: rows `scrcpy_server_started` / `scrcpy_server_stopped` (`command_family: screen`, `action: scrcpy.server.start` / `scrcpy.server.stop`, same initiator / indicator, `after_state: {comm, matched, pid, scrcpy_server_version, source: "relay_adb", user}`; stopped adds `reason`).

Controller page (`relay/web/index.html`, `controller.js`, `controller.css`):
- Device list: one button per device with asset tag, device id, online / offline, device class, campaign, last seen, tunnel state, display and session id. Clicking a device opens a session.
- Session chip: device (asset tag and id), elapsed `mm:ss`, `End session` button, and the last command result (`tap (x,y): ok · accessibility · 177 ms`, shown for 10 s, cleared by the 10 s timer).
- Stream: the ws-scrcpy embed is loaded in an iframe (`frame-src` allows the ws-scrcpy origin). The iframe fills a 320 px wide stage whose aspect ratio is the reported device display.
- Touch overlay: a transparent layer over the stage. `pointerdown`/`pointerup` with less than 8 px movement -> `input.tap`; otherwise `input.swipe` with `x1,y1 -> x2,y2` and `duration_ms` clamped to 100..1500 ms. CSS point -> device pixel rule (mirrors the ws-scrcpy embed layout for v0.5.13): `TOOLBAR_PX = 3.715 * 16 = 59.44` (the `.control-buttons-list` width); `scale = min((vw - TOOLBAR_PX) / dw, vh / dh)`; `videoW = dw * scale`, `videoH = dh * scale`; `videoX = vw - TOOLBAR_PX - videoW`; `videoY = (vh - videoH) / 2`; device pixel = `(client - overlay.left - videoX) / scale`, clamped to `0..dw-1` / `0..dh-1`. The mapping constants were checked against the ws-scrcpy embed in the CI run: stage `320 x 711`, device `1080 x 2400`, `scale 0.241259...`, `videoX 0`, `videoY 65.99`; a tap at the dump's button centre `(540, 1320)` produced `input.tap {x:540, y:1320}` and the dump changed `TAPS=0` -> `TAPS=1`.
- Test hooks: `window.__ldahController.{getState, mapDeviceToClient, clientToDevice, layout}`.

ws-scrcpy-web (`tools/ws-scrcpy-web/ldah-reduced-profile.patch`, `tools/ws-scrcpy-web/README.md`): the `frameAncestors` config value is now the relay origin (CI: `https://127.0.0.1:8443`). The patch adds `isFrameAncestorOrigin(origin)` in `src/server/security/frameGuard.ts` and lets `isRequestAllowed` in `src/server/security/originGuard.ts` accept it. The embed document itself is served from the ws-scrcpy origin, so its own stream WebSocket is same-origin; the patch lets a request that carries the frame-ancestor origin pass too. `frame-ancestors` header in CI: `Content-Security-Policy: frame-ancestors 'self' https://127.0.0.1:8443`.

CI acceptance (`.github/scripts/emulator-relay.sh`, non-gating emulator job):
- Slice 11 stage restores `files/enrollment/record.json` from `artifacts/enrollment-record.json`, clears logcat (keeping the earlier `LdahRelay` logcat for the final checks), snapshots the relay stdout line count, restarts `RelayDebugActivity` (adb root, start, unroot), waits for the new `RELAY_DEVICE_REGISTERED` and `RELAY_TUNNEL_PORT` lines in the tail.
- Starts a fresh ws-scrcpy-web with `frameAncestors: ["https://127.0.0.1:8443"]`, lockdown + login, checks the header, connects the bundled adb to the new tunnel port, waits for `RELAY_TUNNEL_OPENED`, dumps the target (`artifacts/controller-before.xml`).
- `tools/relay/controller.mjs` (Playwright, Chromium headless): signs in on ws-scrcpy-web (8444) first (cookies are host-scoped), then on the relay page (8443) with the operator token; checks the device is listed; clicks the device button; waits for `#session` and the embed iframe; counts decoded frames with a `VideoDecoder` wrapper in the embed frame (`context.addInitScript`); waits for the first decoded frame; reads the tap target `(540, 1320)` from the dump; calls `__ldahController.mapDeviceToClient(540, 1320)` and clicks the overlay there; reads the chip result; waits for the POST result; dumps the device again (`artifacts/controller-after.xml`); clicks `End session` and waits for the session section to hide; prints `LDAH_CONTROLLER_DRIVER {...}`; exit 0 only when every check passed.
- Pulls the ledger, final `LdahRelay` logcat (with the early part appended), checks the relay scrcpy poll, disconnects the bundled adb, waits for the controller-stream tunnel close, stops ws-scrcpy-web, and runs `verify_ledger.py --expect-tunnel --relay-log ... --expect-denied --expect-session --expect-scrcpy --expect-command <tap id> --expect-shell-command <shell id>`. New checks: `--expect-session` (`session_started` -> `session_ended` for one session id, initiator and indicator both `controller`) and `--expect-scrcpy` (one `scrcpy_server_started` / `scrcpy_server_stopped` pair for the controller session, same options_hash, version in `after_state`, and relay-log `scrcpy_server_started` / `scrcpy_server_stopped` rows; now FAIL, not WARN, when absent).

D61 CI result (run 51905940580, commit 385ad38; both jobs success):
- Driver: `login: true`, `controllerLoaded: true`, `deviceListed: true`, device text `LAB-01 emulator-5554 online · TEST_TARGET · campaign-ci · last seen 2026-12-26 06:04:40Z · tunnel active display 1080x2400 · session none`; `sessionStarted: true`, `sessionId: 0034c4e2-4f72-4773-a68d-4db37aebf880`; embed `https://127.0.0.1:8444/embed.html?device=127.0.0.1%3A36345&codec=h264&audio=false&keyboard=false&maxSize=1024&secure=true`; `frames: 5`, `status: connected · h264 · 316x704`; `mapping: {vw:320, vh:711, dw:1080, dh:2400, scale:0.24125925925925926, videoX:0, videoY:65.98888888888888}`; `tapResult: {action: tap, args: {x:540, y:1320}, status: ok, error_code: null, implementation: accessibility, duration_ms: 150, latency_ms: 177, command_id: 094cac57-5af5-4156-ad0a-bce12af16761, session_id: 0034c4e2-...}`; `chipText: "tap (540,1320): ok · accessibility · 177 ms"`; `counterBefore: TAPS=0`, `counterAfter: TAPS=1`; `sessionEnded: true`; `shot: true`; `passed: true`.
- Relay stdout: `RELAY_SESSION_STARTED session_id=0034c4e2...`; `RELAY_SCRCPY_POLL_START ... serial=127.0.0.1:36345`; `RELAY_SCRCPY_SERVER_STARTED ... pid=5859 user=shell version=5.0`; `RELAY_SESSION_ENDED ... reason=controller_closed duration_ms=5876`; `RELAY_SCRCPY_SERVER_STOPPED ... reason=session_ended`; `RELAY_SCRCPY_POLL_STOP ... polls=7 scrcpy_seen=yes reason=session_ended`.
- Ledger (26 rows, chain OK): seq 20 `session_started`; seq 21 `scrcpy_server_started` (options_hash `2000cc39...`, `after_state {comm: sh, matched: com.genymobile.scrcpy.Server, pid: 5859, scrcpy_server_version: "5.0", source: relay_adb, user: shell}`); seq 22 `command_received` and seq 23 `command_finished` (`input.tap`, session_id `0034c4e2...`, `implementation: accessibility`, `duration_ms: 150`); seq 24 `session_ended` (`reason: controller_closed`); seq 25 `scrcpy_server_stopped`; seq 26 `adb_tunnel_closed`. Rows 20, 21, 22, 23, 24, 25 have `initiator: controller`, `indicator_location: controller`, `actor_type: harness`, `signing_key_id: relay-ci-1`.
- `verify_ledger.py`: `chain: OK - 26 rows verified`, `tunnel ledger: OK - 3 tunnel session(s)`, `relay log: OK - opened=3 closed=3`, `command ledger: OK`, `shell fallback ledger: OK`, `controller session ledger: OK - 1 controller session(s); session_id=0034c4e2-... seq 20 started -> seq 24 ended reason=controller_closed`, `scrcpy observation ledger: OK - 1 scrcpy-server start/stop pair(s); session_id=0034c4e2-... options_hash=2000cc39... version=5.0 seq 21 started -> seq 25 stopped`, `denied ledger: OK`, `LEDGER VERIFY OK`.
- All `RESULT:` lines pass; artifacts in `relay-tunnel`: `controller-before.xml`, `controller-after.xml`, `controller-page.png`, `controller-driver.txt`, `wssw11-stdout.txt`, `wssw11-cookies.txt`, `wssw-data/logs/ws-scrcpy-web.log`, `relay-heartbeat.txt`, `relay-scrcpy-poll.txt`, `relay-ledger.jsonl`, `relay-log.jsonl`, `relay-poll.txt`, `relay-stdout.txt`, `relay-logcat.txt`.

D61 findings (earlier runs of this slice):
- Run 51902089350: D60 shell fallback already worked (`implementation=shell`, 676 ms, `TAPS=2`). Slice 11 skipped the controller page: the offline registry record for the UNENROLLED device was timed out again every second (`RELAY_HEARTBEAT_TIMEOUT` spam) and the CI snapshotted the relay stdout after the enrolled app had already registered, so the new tunnel port was not found. Fix: the heartbeat loop skips offline records; the snapshot is taken before `am start`. That run also failed the final tunnel-close and ledger checks because the slice 11 `logcat -c` removed the earlier `LDAH_TUNNEL_CLOSED` lines and the ledger verify had no session rows; fix: keep the pre-slice-11 logcat (`relay-logcat-early.txt`, appended to `relay-logcat.txt`) and wait 2 s after the controller tunnel closes before pulling the ledger. Process state capture widened to `grep -A16`.
- Run 51904245313: session rows, scrcpy rows, tunnel close and controller session page all worked, but the driver failed its last check: `#session` had `display: flex`, which overrode the HTML `hidden` attribute, so `waitFor state hidden` never passed after `End session` (the ledger had `session_ended` and the relay logged `reason=controller_closed`). Fix: `[hidden] { display: none !important; }` in `controller.css`.
- Run 51905940580: first all-green run of D60 and D61.

## D62 closures, Slice 12 device state and app management (D63), D64 notes

### D62: three open points closed

1. **`session.end` when the device disconnects mid-session.** The relay now signs `session.end` with reason `device_disconnected` when the device channel or tunnel is gone while a controller session is open (`endSessionOnDisconnect` in `relay/src/main.ts`: tunnel close message, TCP client close from `adb disconnect`, device disconnect; log `RELAY_SESSION_DISCONNECT_END`). The harness handles it like any `session.end` (`session_ended`, reason `device_disconnected`, controller initiator / indicator, relay `signing_key_id`) and closes the tunnel. If the relay channel itself is lost (relay stop, heartbeat timeout), the harness ends every session still open itself (`endActiveSessionsLocally`, log `LDAH_SESSION_ENDED ... source=harness`; row `session_ended` with reason `device_disconnected`, `after_state.closed_by: harness`, `signing_key_id` = the relay key that signed `session.start`). `verify_ledger.py` adds `--expect-disconnect-session <session_id>`. CI (`emulator-relay.sh`): reconnects the bundled adb to the tunnel, opens a session over the API, runs `adb disconnect`, waits for `RELAY_SESSION_ENDED ... reason=device_disconnected`, and verifies the harness row off-device. Unit tests: `RelayChannelTest.d62LocalSessionEndRowKeepsControllerInitiatorAndRelayKey`.
2. **Backgrounded-drop repro.** CI stage after the ledger pull: starts Android Settings (`am start -a android.settings.SETTINGS`) so the harness goes to the background, waits 45 s, records the harness process state (`dumpsys activity processes ... dev.ldah.harness`), the `LDAH_RELAY_DISCONNECTED` count before and during, the connect / disconnect / heartbeat logcat lines and the logcat around any disconnect into `artifacts/relay-background.txt`, then brings `RelayDebugActivity` back to the foreground before the relay stops. Result values are recorded below (CI result section).
3. **ws-scrcpy patch is a migration on version bump.** See `tools/ws-scrcpy-web/README.md`: a ws-scrcpy-web version bump means re-apply `ldah-reduced-profile.patch`, re-run `npx tsc --noEmit`, and re-run the CI stream check (`tools/ws-scrcpy-web/capture.mjs` and `tools/relay/controller.mjs`).

### D63: Slice 12 device state and app management (the admin half)

Families, through the UID-2000 Kadb shell (`KadbShell`, shared with the input fallback; `KadbShellInput` now takes the `ShellConnection`):

- `state.get` (`state_inventory`, args `{}`): one shell script prints `dumpsys battery`, `df -k /data`, `/proc/uptime`, keyguard lines from `dumpsys window`, `mResumedActivity` from `dumpsys activity activities`, `wm size`. Response / `after_state`: `battery_percent`, `charging`, `storage_free_kb`, `storage_total_kb`, `uptime_sec`, `locked`, `foreground_pkg`, `display {w, h}`.
- `app.list` (`app_management`, args `{}`): `dumpsys package packages | grep -E 'Package \[|versionName=|firstInstallTime=|userId=|User 0:|Application Label'`; each package: `package`, `label`, `version`, `uid`, `installed_at`, `enabled` (User 0 `enabled=0|1`). Android has no shell command for application labels: the label is read from an `Application Label:` line when present, otherwise it is the package name (the ledger `after_state` stores only `package_count`; the list goes in `command_result.data`).
- `app.action` (`app_management`, args `{package, action}`): `force-stop` -> `am force-stop`, `clear-data` -> `pm clear`, `enable` -> `pm enable`, `disable` -> `pm disable-user --user 0`. Not in this slice: uninstall / factory reset / disarm (D8 destructive -> approval slice).
- `perm.action` (`app_management`, args `{package, permission, action}`): `grant` -> `pm grant`, `revoke` -> `pm revoke`.
- Package and permission names must match `^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$`; nothing from the request reaches the shell as free text. Arguments are hashed (`options_hash`, D28), never stored.
- Gate: `ScopeGate` already allows `state_inventory` and `app_management` for `LAB_INFRA` and `TEST_TARGET`; `UNENROLLED` denies with `scope_denied` (and a broken chain denies with `ledger_chain_broken`).
- Wire: operator body `{family: input|state|app|perm, action, args}` (`relay/src/commands.ts` `validateOperatorCommand`); commands `state.get`, `app.list`, `app.action`, `perm.action`; `command_family` `input_automation` / `state_inventory` / `app_management`; `command_result` now carries `data` (the response payload; null for input); the relay HTTP response includes `data`.
- Harness: `RelayClient` routes the four commands through the same options-hash check and `CommandDispatcher` (single choke point); `ExecutionOutcome` adds `after` (small fields for `after_state`) and `response` (payload for `command_result.data`, never in the ledger); `DispatchResult.response` carries it back. Ledger rows: `command_received` -> `command_finished` with `after_state.implementation: shell` and the fields above.
- Controller Tools panel (`relay/web/`): `Refresh state` -> state block (battery %, charging, storage free/total MB, uptime, lock state, foreground package, display); `Load apps` + search box -> app list (label/package, version, uid, enabled, installed at) with per-app buttons Force stop, Clear data, Enable, Disable, Grant CAMERA, Revoke CAMERA; `#toolResult` shows the last command result (`family action: status · implementation · latency ms`). Device id for tool calls is the open session's device, else the first online device. Test hooks: `window.__ldahController.getTools()`.
- Unit tests: `DeviceCommandsTest` (parsers, state script, app list, action validation and injection rejection, shell failure, dispatcher gate + response kept out of the ledger), `relay/src/commands.test.ts` (operator plan mapping, unsafe package / permission rejection).

CI acceptance (D63 in `emulator-relay.sh`, non-gating emulator job):
- UNENROLLED stage also POSTs `{"family":"state","action":"get","args":{}}` and requires `status: denied`, `error_code: scope_denied`; `verify_ledger.py --expect-tool-denied` checks the `command_rejected` row (`state_inventory`, `scope_denied`).
- After the controller session: `state.get` (requires battery %, storage and foreground in `data`), `app.list` (requires `dev.ldah.harness` in `data.packages`); a disposable emulator package that declares CAMERA (candidate list `com.android.camera2`, `com.google.android.GoogleCamera`, `com.android.gallery3d`, `com.android.deskclock`, `com.android.calculator2`) gets force-stop, clear-data, grant CAMERA, revoke CAMERA; `dumpsys package` must show `stopped=true` after force-stop and clear-data, `android.permission.CAMERA: granted=true` after grant and `granted=false` after revoke.
- The Playwright controller driver also clicks `Refresh state`, `Load apps`, filters the app list with the search box, and requires the state block, the list containing `dev.ldah.harness`, and the search filter to work (driver result fields `toolsState`, `toolsStateText`, `toolsAppsCount`, `toolsAppsHasHarness`, `toolsSearchCount`, `toolsToolsOk`).
- `verify_ledger.py --expect-tool-command <id>` (state.get, app.list, force-stop, clear-data, grant, revoke): `command_received` -> `command_finished`, family `state_inventory` / `app_management`, controller initiator, relay `signing_key_id`, options_hash, success, `duration_ms`, `after_state.implementation: shell`, and no `packages` list in `after_state`.

### D64: two small additions

- **Android developer verification (README note).** The global rollout of Android developer verification begins in January 2027: 7 distributors at first, expanding over months, full coverage targeted for 1 March 2027. ADB installs are exempt (`adb install`, and `pm install` over the harness shell). An app installed before enforcement starts does not exempt its future updates: the harness update path stays ADB (`pm install` over its own UID-2000 shell). Fallback registration for hand installs: the free limited-distribution developer account (50 devices, no government ID).
- **Pairing connect-host fallback (D64 b).** `SelfPairer.connect(port)` tries `127.0.0.1` first; if the connection is refused (`ConnectException`, also through a cause chain), it retries against the device's own `wlan0` IPv4 address. Any other error is not retried. This is the hedge for the unshipped proposal (Issue 526109803) that adbd bind only to wlan0. Helpers: `SelfPairer.connectHostOrder`, `isConnectionRefused`, `connectHosts`; test `SelfPairerTest` (order, refused loopback falls back to wlan0, first-host success does not try wlan0, non-refused error is not retried).

D62/D63 CI result (runs 51912517763 and 51913996358, commit 09f0a4e; both jobs success, 0 `RESULT: FAIL` lines):
- **D63 state/app/perm.** `state.get` response `{"battery_percent":100,"charging":true,"display":{"h":2400,"w":1080},"foreground_pkg":"dev.ldah.harness","locked":false,"storage_free_kb":4800700,"storage_total_kb":6082144,"uptime_sec":261}`, `implementation: shell`, 66 ms. `app.list` returned 243 packages, `dev.ldah.harness` entry `{"enabled":true,"installed_at":"2026-12-26 07:17:51","label":"dev.ldah.harness","package":"dev.ldah.harness","uid":10209,"version":"0.1.0-skeleton"}` (run 51912517763 had `uid: null`; fixed by also reading `pm list packages -U`). Disposable package `com.android.camera2`: force-stop -> `dumpsys package` `stopped=true`; clear-data -> response `output: Success`, `stopped=true`; grant CAMERA -> `android.permission.CAMERA: granted=true`; revoke CAMERA -> `granted=false` (all `status: ok`, `implementation: shell`). UNENROLLED device denied `state.get` with `{"error_code":"scope_denied","status":"denied"}`.
- **Controller Tools panel (Playwright driver).** `toolsState` `{battery_percent:100, charging:true, display:{w:1080,h:2400}, foreground_pkg:"dev.ldah.harness", locked:false, storage_free_kb:4909468, storage_total_kb:6082144, uptime_sec:281}`; `toolsStateText` `battery 100% · charging yes · storage 4688 MB free / 5940 MB · uptime 256 s · lock unlocked · foreground dev.ldah.harness · display 1080x2400`; `toolsAppsCount: 243`, `toolsAppsHasHarness: true`; search `dev.ldah.harness` -> `toolsSearchCount: 1`, row text `dev.ldah.harness / version 0.1.0-skeleton · uid 10209 · enabled · installed ... / Force stop / Clear data / Enable / Disable / Grant CAMERA / Revoke CAMERA`; `toolsResultText: app list: ok · shell · 303 ms`; `toolsOk: true`, `passed: true` (controller session `24debb97-...`, frames 5, `TAPS=0` -> `TAPS=1`).
- **D62 disconnect session.** Tunnel dropped with `adb disconnect`: relay `RELAY_SESSION_DISCONNECT_END`, `RELAY_SESSION_ENDED ... session_id=bbd15f11-0b87-4427-bee8-357af2c07742 reason=device_disconnected`; harness logcat `LDAH_SESSION_ENDED session=bbd15f11-... reason=device_disconnected`; ledger seq 45 `session_started` -> seq 47 `session_ended` reason `device_disconnected`; verify `disconnect session ledger: OK`.
- **D62 backgrounded-drop repro (45 s in the background).** Settings in front (`foreground_after_start: com.android.settings`); process state `*APP* UID 10209 ProcessRecord{... dev.ldah.harness/u0a209} ... rssProcState=20`; `disconnect_count_before=0`, `disconnect_count_during=0`; no `LDAH_RELAY_DISCONNECTED` line, no `SocketException`; the relay channel stayed connected (heartbeat sends continued) while the process was cached. Observed cause of the earlier one-off drop remains a `SocketException` on the channel while the app was in the background; it did not reproduce in a controlled 45 s background run (`artifacts/relay-background.txt`).
- **Off-device verify (47 rows, chain OK):** `tool denied ledger: OK - seq 19 command_rejected action=state.get family=state_inventory error_code=scope_denied`; `tool command ledger: OK` for `state.get` (seq 32 -> 33, 66 ms), `app.list`, `app.action` force-stop (seq 36 -> 37, 62 ms), `app.action` clear-data (seq 38 -> 39, 36 ms), `perm.action` grant (seq 40 -> 41, 17 ms), `perm.action` revoke (seq 42 -> 43, 18 ms) - all `implementation=shell`, controller initiator, relay `signing_key_id`, options_hash; `controller session ledger: OK - 2 controller session(s)`; `scrcpy observation ledger: OK`; `denied ledger: OK`; `LEDGER VERIFY OK`. Artifacts in `relay-tunnel`: `state-command.json`, `state-summary.txt`, `apps-command.json`, `apps-summary.txt`, `tool-force-stop.json`, `tool-clear-data.json`, `tool-grant.json`, `tool-revoke.json`, `disconnect-session.json`, `relay-background.txt`, `controller-driver.txt`.

### D65: review notes

1. **`app.list` `label`.** The label may be the package name: Android has no shell command for application labels, and resolving a label needs package visibility (`QUERY_ALL_PACKAGES`), which we chose not to request (D37). So `label` is the package name unless the build prints an `Application Label:` line, and the controller shows the package name. This note replaces the earlier wording that called it a later refinement.
2. **Backgrounded-drop note.** The earlier one-off channel drop is not reproducible in the cached state; the keep-alive / foreground-service slice makes it moot (a foreground service keeps the process and socket alive in the background). The D62 45 s background run recorded `rssProcState=20` (cached) with `disconnect_count 0 -> 0`; see `artifacts/relay-background.txt`.

### D66: Slice 13 seat identity, two-admin approval, first destructive action (`app.uninstall`)

#### A. Seat registry (relay-side)

- `relay/src/seats.ts`: seat record `{seat_id (uuid), operator_id, display_name, role: operator|approver, status: active|revoked, client_cert_spki_sha256 (null for CLI bootstrap), token_id, token_sha256, enrolled_by, enrolled_at, revoked_at}` in a JSON seat file `{seats: [...]}` (`seat.schema.json` draft 10). The token format is `<token_id>.<secret>`; only the SHA-256 of the secret is stored (`token_sha256`), the token is printed once by the CLI and never stored or logged.
- CLI: `node relay/dist/seats.js --seats <path> create --name <name> --operator-id <id> --role operator|approver [--enrolled-by <id>]` prints one JSON line with the seat and the token; `revoke --seat-id <id>` sets `status: revoked` + `revoked_at`; `list` prints the public seats (no token, no hash).
- Relay auth: per-seat bearer tokens replace the D59 static `--operator-token` (flag removed; `--seats <path>` added, default `seats.json`). The relay reloads the seat file when its mtime changes, so a revoked seat is rejected on the next request (`401`, log `RELAY_SEAT_AUTH_REJECTED reason=seat_revoked`). Any active seat may use the device, command and session endpoints; only role `approver` may decide approvals. `operator_id` and `seat_id` of the authenticated seat go into the signed command envelopes (`operator_id`, `seat_id`) and the relay log rows.
- CI: the script creates three seats (A requester `op-a` role operator, B `op-b` and C `op-c` role approver) before the relay starts; tokens stay in shell variables and are never printed. `artifacts/seats.json` is uploaded (hashes only). After the flow the script revokes seat B and requires its token to get `401`.

#### B. Two-admin approval flow

- `relay/src/approvals.ts`: `DESTRUCTIVE_APPROVAL_ACTIONS = {"app.uninstall": "uninstall_enrolled_app"}` (D8 list below), `REQUIRED_APPROVALS = 2`, TTL 15 min. An approval request is pending with `approvals: []`; the requester's own seat or operator is refused before the role check (`403 self_approval_forbidden`); a non-approver seat gets `403 approver_role_required`; the same approver twice gets `409 already_approved`; a closed or expired request gets `409 approval_closed` / `409 approval_expired`.
- `POST /v1/devices/{id}/commands` with `{"family":"app","action":"uninstall","args":{"package":"..."}}` does not send anything to the device: the relay opens an approval request and returns `202` `{status: pending, approval_id, action: uninstall_enrolled_app, command: app.uninstall, package, device_id, requested_by, required_approvals: 2, expires_at}`. It sends a signed `approval.requested` command (family `approval`, params `{approval_id, action, requested_by, command, package}`, D28 options hash of the params) so the harness writes the `approval_requested` audit row.
- `GET /v1/approvals` lists requests (`approvalView`: request id, action, command, package, device, requester, status, approvals so far, approval_refs). `POST /v1/approvals/{id}/decisions` with `{decision: granted|denied, note?}`: the relay sends a signed `approval.granted` / `approval.denied` command (family `approval`), the harness writes `approval_granted` / `approval_denied` (actor_type `approver`, `operator_id` = approver). One grant returns `200 {status: pending, approvals: 1, required_approvals: 2}`; a deny closes the request (`status: denied`, one approval record, nothing sent to the device).
- On the second granted approval the relay builds two schema-shaped approval records (`approval.schema.json`: one per approver, each with both decisions, `status: granted`, `required_approvals: 2`), uses their two distinct ids as `approval_refs`, and signs the destructive `app.uninstall` envelope (`command_family: app_management`, params `{package}`, `operator_id`/`seat_id` of the requester seat, `command_id` fixed at request time, two `approval_refs`) and pushes it to the device. The response is `200 {status: granted, approvals: 2, approval_refs: [id1, id2], command_id, command_status, error_code, implementation, data}`.
- CI-only test hook (`--test-hooks`, otherwise `404`): `POST /v1/devices/{id}/_test/unapproved-uninstall {package}` signs `app.uninstall` with `approval_refs: []` to test the harness gate.
- Controller (`relay/web/`): every app row has a destructive **Uninstall** button (`data-testid="app-uninstall"`) that posts `app/uninstall`; `#toolResult` shows `app uninstall <pkg>: pending · approval <id> (2 approvals required)`. New **Pending approvals** section (`#approvals`, `#approvalList`, `#approvalsBtn`, `#approvalResult`, `data-testid="approvals-panel"`): each request shows action, status, approvals count, requester, device, package, request id, and for a pending request **Approve** / **Deny** buttons that call the decisions endpoint. Hooks: `window.__ldahController.getApprovals()`.
- Playwright driver (`tools/relay/controller.mjs`): with `UNINSTALL_PKG` set, clicks Uninstall for that package in the Tools panel, requires `httpStatus: 202`, `approvalStatus: pending`, an `approvalId`, and the request listed in the approvals screen with an Approve button (`approvalId`, `approvalStatus`, `approvalHttpStatus`, `approvalResultText`, `approvalsCount`, `approvalsScreenOk`).

#### C. Harness destructive gate

- `VerifiedCommand` adds `operatorId`, `seatId`, `approvalRefs` (envelope `approval_refs` must be an array of non-empty strings).
- `CommandDispatcher.dispatch` adds `approvalRefs` and `destructiveAction`. A destructive action with fewer than two distinct approval_refs is rejected before any handler runs: error code `approval_required`, one `command_rejected` row (action `app.uninstall`, family `app_management`, relay `signing_key_id`, D28 `options_hash`, controller initiator/indicator, `destructive_action: null` because that field requires two approval_refs in `audit.schema.json`, `approval_refs` = the distinct refs the envelope carried). Allowed destructive commands write `command_received` and `command_finished` with `destructive_action: uninstall_enrolled_app` and the two `approval_refs`.
- `DeviceCommands.kt`: `app.uninstall` (family `app_management`, args `{package}`) runs `pm uninstall --user 0 <package>` through the UID-2000 Kadb shell (`implementation: shell`, `after_state` = package, action `uninstall`, detail). `RelayClient` maps `app.uninstall` to the destructive action `uninstall_enrolled_app`; the other D8 actions are wired to the same gate when they are added.
- Approval rows (`RelayAudit`): `approval_requested` (actor_type `operator`, `operator_id` = requester, family `approval`, `approval_refs: [approval_request_id]`), `approval_granted` / `approval_denied` (actor_type `approver`, `operator_id` = approver, family `approval`, `approval_refs: [approval_request_id]`, `after_state` = approval_id, approver_id, decision, optional approval_record_id). Signed `approval.*` commands are handled in `RelayClient.handleApprovalCommand` (family `approval`, options hash check).
- Schemas: `seat.schema.json` draft 10 adds `role`, `token_sha256`, `enrolled_by`, makes `client_cert_spki_sha256` nullable; `audit.schema.json` draft 10 adds approval flow rules (`approval_requested`: actor_type operator, family approval, >= 1 approval_refs; `approval_granted`/`approval_denied`: family approval, >= 1 approval_refs; destructive rows already require >= 2 approval_refs). Draft 11 (D67/D68) adds no new event types or required fields: `hold_campaign` / `resume_campaign` (family campaign, operator actor), `campaign_ended` (family campaign, reason `release` or `campaign_ends_at`, release effects in `after_state`), `release_requested` (family enrollment, two approval_refs) and `release_code_entered` (family enrollment, action `release.code`, failed `wrong_code`/`code_expired` with `after_state.attempts`; typed digits never stored); denial codes `campaign_held`, `campaign_released`, `campaign_ended`.
- Unit tests: `relay/src/seats.test.ts`, `relay/src/approvals.test.ts`, `relay/src/commands.test.ts` (app.uninstall plan, envelope fields), `CommandDispatcherTest` (destructive gate with 0/1/duplicate refs, allowed with two refs, non-destructive rows unchanged), `RelayChannelTest` (approval rows, rejected destructive row, envelope approval_refs parsing), `DeviceCommandsTest` (app.uninstall command, injection rejection, dispatcher gate before the handler).

#### D8 destructive list (README)

Destructive actions (D8), in one list: `app.uninstall` (implemented in this slice), `factory_reset`, `disarm_persistence`, `revoke WRITE_SECURE_SETTINGS`, `forget ADB pairing`. Only `app.uninstall` is implemented now; the other four are refused as unknown commands and are wired to the same two-approval gate when they are added (destructive action names `factory_reset`, `disarm_persistence`, `revoke_write_secure_settings`, `forget_adb_pairing` already exist in `approval.schema.json` and `audit.schema.json`).

#### CI acceptance (D66 in `emulator-relay.sh`, non-gating emulator job)

1. Three seats created; relay started with `--seats artifacts/seats.json --test-hooks`. The controller driver signs in as seat A, opens a session, and clicks **Uninstall** for the disposable package (`com.android.calculator2`, `com.android.deskclock`, `com.android.calendar`, `com.android.gallery3d` or `com.android.camera2`, first present) -> `202` pending; the Pending approvals screen lists the request.
2. Seat A's own approval attempt: `403 self_approval_forbidden`. Seat B approves: `200`, still `pending` (1 of 2), package still listed by `pm list packages`. Seat C approves: `200`, `status: granted`, `command_status: ok`, two distinct `approval_refs`; the package is gone from `pm list packages`; the script restores it with `cmd package install-existing` and requires it back (`D66` result lines).
3. Revoked seat token: after revoking seat B, its token gets `401`.
4. Negative (harness gate): `_test/unapproved-uninstall` -> relay `status: denied`, `error_code: approval_required`; `verify_ledger.py --expect-unapproved-rejection` checks the `command_rejected` row (`app.uninstall`, `app_management`, `approval_required`, fewer than two `approval_refs`, `destructive_action: null`, controller initiator/indicator, relay key, options_hash).
5. `verify_ledger.py --expect-approval-flow <pkg>`: `approval_requested` (operator) -> two `approval_granted` rows from two distinct approvers (neither the requester) -> `command_received` -> `command_finished` for `app.uninstall` with two distinct `approval_refs`, `destructive_action: uninstall_enrolled_app`, success, `implementation: shell`, `after_state.package = <pkg>`.

D66 CI result (run 51919133543, commit 5dd3764f; both jobs success, 0 `RESULT: FAIL` lines; run 51917923510 had every relay/harness D66 check green but the controller driver failed because `relay/web` was left out of that commit, fixed in 5dd3764f):
- **Seats.** `seats.json` holds three seats (A `op-a` operator, B `op-b` approver, C `op-c` approver) with `token_sha256` only; tokens never appeared in the log or artifacts. Revoked seat B (`status: revoked`, `revoked_at` set) -> its token returned `401` (`RESULT: revoked seat token rejected immediately (HTTP 401) (D66)`).
- **Controller driver, Tools panel Uninstall.** `app-uninstall` button present (`toolsSearchText` ends `... / Revoke CAMERA / Uninstall`); `approvalHttpStatus: 202`, `approvalStatus: pending`, `approvalId: 8d6daf23-31d6-4c26-a39f-030008a72c41`, `approvalResultText: "app uninstall (com.android.camera2): pending · approval 8d6daf23-... (2 approvals required) · 31 ms"`, `approvalsCount: 1`, `approvalsScreenOk: true`, `approvalOk: true`, `passed: true` (also `toolsOk: true`, `TAPS=0` -> `TAPS=1`). `approvals-pending.json`: one pending request `{action: uninstall_enrolled_app, approval_id: 8d6daf23-..., approvals: [], command: app.uninstall, device_id: emulator-5554, package: com.android.camera2, requested_by: op-a, requested_by_name: Requester A, required_approvals: 2, expires_at: 2026-12-26T08:26:05.588Z}`.
- **Two-admin approval.** Seat A self-approval -> `403 {"approval_id":"8d6daf23-...","error":"self_approval_forbidden"}` (`approval-self.json`). Seat B grant -> `200 {"approvals":1,"required_approvals":2,"status":"pending","approval_refs":[]}` (`approval-b.json`); package still in `pm list packages` and no `app.uninstall` was sent. Seat C grant -> `200 {"status":"granted","approvals":2,"command_status":"ok","implementation":"shell","error_code":null,"approval_refs":["655aed46-97fe-425e-815c-84aa09d816d4","548cd8b0-2245-462e-bf4a-4d50c2153ef7"],"data":{"action":"uninstall","output":"Success","package":"com.android.camera2"}}` (`approval-c.json`); `com.android.camera2` gone from `pm list packages` and restored with `cmd package install-existing` (`RESULT: two-admin approval for app.uninstall: ... (D66)`).
- **Harness gate negative.** `_test/unapproved-uninstall` -> `{"status":"denied","error_code":"approval_required","implementation":null}` (`tool-unapproved-uninstall.json`); `RESULT: harness rejected a signed app.uninstall without two approval_refs (approval_required, audited) (D66)`.
- **Ledger (49 rows, chain and all checks OK).** `approval flow ledger: OK - seq 31 approval_requested (8d6daf23-31d6-4c26-a39f-030008a72c41) -> seq 45/46 approval_granted by ['op-b', 'op-c'] -> seq 47 command_received app.uninstall -> seq 48 command_finished success implementation=shell package=com.android.camera2 approval_refs=['548cd8b0-2245-462e-bf4a-4d50c2153ef7', '655aed46-97fe-425e-815c-84aa09d816d4']`; `unapproved rejection ledger: OK - seq 49 command_rejected app.uninstall family=app_management error_code=approval_required approval_refs=[] destructive_action=null`; `LEDGER VERIFY OK`. Row 31 is `approval_requested` actor_type `operator`, `operator_id: op-a`; rows 45/46 are `approval_granted` actor_type `approver`, `operator_id: op-b` and `op-c`; rows 47/48 carry `destructive_action: uninstall_enrolled_app` and the two approval record ids; row 49 has `destructive_action: null`.
- **Relay log.** `RELAY_APPROVAL_REQUESTED`, two `RELAY_APPROVAL_GRANTED approvals=1` -> `approvals=2 status=granted`, `RELAY_APPROVED_COMMAND_SENT ... approval_refs=<two ids>`, `RELAY_APPROVED_COMMAND_RESULT ... status=ok implementation=shell`, `RELAY_TEST_UNAPPROVED_UNINSTALL ... approval_refs=none`, `RELAY_SEAT_AUTH_REJECTED reason=seat_revoked`. Relay log rows `approval_requested` and two `approval_granted` each carry `approval_refs: [8d6daf23-...]`. `artifacts/tool-uninstall.json` is not in the artifact: the driver opened the request, so the curl fallback that writes that file did not run; the request id and 202 are in `controller-driver.json`.

### D67: review notes

1. **CI test hooks are gated by an explicit flag.** `--test-hooks` is a plain boolean flag and is off by default. Without it the relay has no `/v1/devices/{id}/_test/*` route: a request returns `404 {"error":"not_found"}` before authentication (log line `RELAY_TEST_HOOKS_BLOCKED`). With it, startup logs `RELAY_TEST_HOOKS_ENABLED` and `RELAY_READY ... test_hooks=on`; without it, `test_hooks=off`. The emulator job passes the flag for the harness negative check; a production relay does not. The local smoke (`ci-run/d68-smoke.sh`) starts a relay without the flag and checks that `POST .../_test/unapproved-uninstall` with a valid seat token returns `404`.
2. **Stage the whole tree.** Commits use `git add -A` (with build outputs ignored by `.gitignore`), so static files such as `relay/web/` cannot be left out of a commit again.

### D68: Slice 14 release code, campaign lifecycle, and the way out

#### A. Campaign state machine (harness)

- `app/src/main/kotlin/dev/ldah/harness/campaign/Campaign.kt`: `CampaignPhase` = `active -> hold -> active -> released -> (ends_at) -> campaign_ended`, persisted in `files/campaign/state.json` (`CampaignStore`) and loaded at startup by `HarnessGuardrails` into `ScopeGate`.
- `POST /v1/devices/{id}/campaign/hold` and `.../resume` (relay): operator role only (`403 operator_role_required` for an approver seat), **no approvals**. The relay signs `campaign.hold` / `campaign.resume` (`command_family: campaign`, params `{}`). The harness writes `hold_campaign` / `resume_campaign` rows (`actor_type: operator`, `operator_id`, `approval_refs: []`), ends every open controller session (`session_ended` reason `campaign_held`), closes tunnels and clears its scrcpy watch. While held, the tunnel and the `session` / `screen` families return `campaign_held`; the enrollment record is kept; resume returns to `active`. The relay closes its own session and logs `RELAY_CAMPAIGN_HELD` / `RELAY_CAMPAIGN_RESUMED`.
- `campaign.ends_at` (relay time): relay flag `--campaign-ends-at <ISO-8601>`. The relay sends `campaign_ends_at` in the `registered` message and, when its clock passes the deadline, sends each device the signed `campaign.ended` (`command_family: campaign`, params `{ends_at, reason: campaign_ends_at}`), closes the relay session and writes a relay-log `campaign_ended` row (`RELAY_CAMPAIGN_ENDED`). The harness ends sessions (`session_ended` reason `campaign_ended`), closes tunnels, writes the `campaign_ended` row, sets phase `campaign_ended` and blocks every family except enrollment (`error_code: campaign_ended`). The harness also schedules a local timer from `campaign_ends_at` as defense in depth.

#### B. Release flow (D13 three-factor path)

- Controller page **Release** card ("Request release", `data-testid="release-request"`) -> `POST /v1/devices/{id}/release` -> approval request with action `release_requested` (same D66 two-approver flow; requester self-approval refused; `202` pending).
- On the **second approval** the relay issues a 6-digit one-time code (`relay/src/release.ts`, zero-padded `000000`..`999999`, TTL 10 min `RELEASE_CODE_TTL_MS`) and a challenge id. The code is shown **to the approvers only**: in the second approver's decision response (`release_code`, `release_code_expires_at`, `challenge_id`) and in `GET /v1/approvals` only for `role: approver` seats that are not the requester (the operator/requester view returns `null`). The plaintext code is never logged, never sent to the device and redacted from CI artifacts.
- The relay sends the harness the signed `release.challenge` (`command_family: campaign`, params `{challenge_id, code_hash, expires_at, approval_id}`, envelope `approval_refs` = the two approval record ids). `code_hash` is SHA-256 lowercase hex of `<challenge_id>:<code>` (UTF-8); the harness computes the same value (`ReleaseCodes`). The harness rejects fewer than two distinct `approval_refs` (`approval_required`), stores only the hash, expiry and refs in `files/campaign/challenge.json`, and writes the `release_requested` row (`command_family: enrollment`, two `approval_refs`, `after_state.challenge_id/expires_at`).
- **Harness Settings screen** (`SettingsActivity`): shows enrollment class and campaign state; "Enter release code" field (`content-desc: release_code_input`, numeric, 6 digits) and "Submit code" button (`release_code_submit`); result text `RESULT=...`. The typed digits are verified locally (`ReleaseEvaluator`) against the stored hash and expiry. Wrong digits (`wrong_code`), non-6-digit input or an expired code (`code_expired`) are audited as `release_code_entered` with `result.status: failed`, the attempt count in `after_state.attempts`, and no release; the enrollment stays.
- On success the harness executes the **release effect set**, each effect recorded in `campaign_ended` `after_state`: revoke `WRITE_SECURE_SETTINGS` (`pm revoke` via the UID-2000 shell), remove the device admin (`dpm remove-active-admin`), disable the accessibility service (`settings delete secure enabled_accessibility_services`, `settings put secure accessibility_enabled 0`), destroy the credential vault file when present (`files/vault/credentials.json`; the vault does not exist yet, recorded `credential_vault_present: false`), delete the enrollment record (`enrollment_removed: true`). It writes `release_code_entered` (success, two `approval_refs`), `campaign_ended` (reason `release`) and then `session_ended` rows for open sessions, clears the challenge, and sets phase `released`. After release every family except enrollment is denied (`error_code: campaign_released`); at `ends_at` the phase moves `released -> campaign_ended`.
- Ledger rows: `hold_campaign`, `resume_campaign`, `release_requested`, `release_code_entered` (success / failed + attempts), `campaign_ended`; audit schema draft 11 records these rules (no new event types or required fields; `approval.schema.json` already lists `release_requested`).

#### CI acceptance (D68 in `emulator-relay.sh`, non-gating emulator job)

1. Controller driver (seat A) clicks **Request release** -> `202` pending approval `release_requested`; Pending approvals lists it (`releaseApprovalId`, `releaseOk` in `controller-driver.json`).
2. Hold/resume: connect the tunnel and start a session via `POST /v1/devices/{id}/sessions`; seat A `POST .../campaign/hold` -> `200` `campaign_state: hold`; relay log `RELAY_SESSION_ENDED ... reason=campaign_held`; a tunnel connect while held is denied (`RELAY_TUNNEL_DENIED ... error_code=campaign_held`); seat A `POST .../campaign/resume` -> `200` `campaign_state: active`; reconnect and start a session -> `200` (sessions come back), end it, disconnect.
3. Release: seat B grant -> `200` pending (no code); seat C grant -> `200` granted with a 6-digit `release_code`; operator approvals view has no code, approver view has it; harness log `LDAH_RELEASE_CHALLENGE`; wrong code typed on the Settings screen -> `RESULT=wrong code ...`, `LDAH_RELEASE_CODE_REJECTED reason=wrong_code`, enrollment record still present; correct code -> `RESULT=released`, `LDAH_RELEASE_COMPLETED`, enrollment record gone, accessibility service disabled (`release-state.txt`), post-release `state.get` denied with `campaign_released`; ledger verified with `--expect-campaign-lifecycle` and `--expect-release`.

D68 CI result (run 51932378682, commit c8bf5f5; both jobs success, 0 `RESULT: FAIL` and 0 `RESULT: WARN` lines; earlier runs 51929684103 and 51931047100 exposed three CI-script/relay bugs fixed in f99dece and c8bf5f5):
- **D67 flag on the CI relay.** `relay-stdout.txt`: `RELAY_READY host=127.0.0.1 port=8443 key_id=relay-ci-1 device_port=5555 test_hooks=on` (the emulator job passes `--test-hooks`); the negative `_test/unapproved-uninstall` check still returns `denied approval_required` (`RESULT: harness rejected a signed app.uninstall without two approval_refs (approval_required, audited) (D66)`). The local smoke checked a relay without the flag returns `404` for `_test/` routes and logs `test_hooks=off`.
- **Controller driver, Release card.** `releaseHttpStatus: 202`, `releaseStatus: pending`, `releaseApprovalId: bf3c661b-af0b-4ccb-b23e-b97bf1f9cc83`, `releaseResultText: "release requested: pending approval bf3c661b-... (2 approvals required)"`, `releaseOk: true`, `passed: true` (controller-driver.json).
- **Hold/resume.** `POST .../campaign/hold` -> `200 {"campaign_state":"hold","command_id":"c1aca48d-...","status":"ok"}` (`campaign-hold.json`); the pre-hold session `bc910207-...` ended on the relay with `RELAY_SESSION_ENDED ... reason=campaign_held` and on the harness with `LDAH_SESSION_ENDED session=bc910207-... reason=campaign_held source=harness` + `LDAH_CAMPAIGN_HELD operator=op-a`; `RELAY_TUNNEL_DENIED device_id=emulator-5554 ... status=denied error_code=campaign_held`; `POST .../campaign/resume` -> `200 {"campaign_state":"active",...}` (`campaign-resume.json`); a new session `90a8c232-...` started (sessions came back) and ended. Ledger: `campaign lifecycle ledger: OK - seq 57 hold_campaign (op-a) -> seq 58 session_ended reason=campaign_held -> seq 62 resume_campaign (op-a) -> seq 64 session_started`.
- **Release approvals and code visibility.** `approval b.json` -> `200 {"approvals":1,"required_approvals":2,"status":"pending","approval_refs":[]}` (no code, package/device unchanged); `approval c.json` -> `200 status granted`, `release_code` 6 digits present, `challenge_id: e367c277-28f6-4ba7-ad6a-5bce59a315e0`, `release_code_expires_at: 2026-12-26T10:24:48.032Z` (10 min TTL); `approvals-after-release.json` (operator seat A view) has `release_code: null`; `approvals-approver-view.json` (approver seat C) carried the code; redaction then replaced the code with `REDACTED` in both `release-approval-c.json` and `approvals-approver-view.json` (`release code redacted from artifacts`, 0 artifact JSON files contain a numeric `release_code`). The relay log lines `RELAY_RELEASE_REQUESTED`, `RELAY_RELEASE_CODE_ISSUED`, `RELAY_RELEASE_CHALLENGE_SENT` contain no code. Harness log `LDAH_RELEASE_CHALLENGE challenge_id=e367c277-... expires_at=2026-12-26T10:24:48.032Z approval_refs=2`.
- **Wrong code on the Settings screen.** A wrong 6-digit code typed into `release_code_input` and submitted -> `RESULT=wrong code (attempt 1); still enrolled` in `release-settings-wrong.xml`; harness log `LDAH_RELEASE_CODE_REJECTED reason=wrong_code attempts=1`; `files/enrollment/record.json` still present (`wrong=1 enrolled=1`). Ledger row `seq 70 release_code_entered wrong_code attempts=1`.
- **Correct code on the Settings screen -> release.** The 6-digit code typed into the Settings screen and submitted -> `RESULT=released`, status `enrollment: UNENROLLED · campaign: released`; harness log `LDAH_RELEASE_EFFECT revoke_write_secure_settings=ok`, `remove_device_admin=exit_255` (no active admin to remove on the emulator image; recorded as exit code), `disable_accessibility=ok`, `accessibility_off=ok`, `LDAH_RELEASE_EFFECTS pkg=dev.ldah.harness enrollment_removed=true`, `LDAH_RELEASE_COMPLETED challenge_id=e367c277-... attempts=1 effects=...`. `release-state.txt`: `enrollment_record_present=no`, `enabled_accessibility_services=null`, `device_admin_entries=0`; enrollment record gone (`UNENROLLED`); post-release `state.get` -> `{"status":"denied","error_code":"campaign_released"}` (`post-release-denied.json`). Ledger: `release ledger: OK - seq 69 release_requested (approval_refs=['124f04a2-...', 'd6daeca6-...']) -> seq 70 release_code_entered wrong_code attempts=1 -> seq 71 release_code_entered success -> seq 72 campaign_ended reason=release enrollment_removed=true -> seq 73 command_rejected campaign_released`.
- **Ledger and earlier stages.** `chain: OK - 73 rows verified`; `approval flow ledger: OK - seq 31 approval_requested (...) -> seq 46/47 approval_granted by ['op-b', 'op-c'] -> seq 48 command_received app.uninstall -> seq 49 command_finished success implementation=shell package=com.android.camera2 approval_refs=[...]`; `unapproved rejection ledger: OK - seq 50 command_rejected app.uninstall family=app_management error_code=approval_required approval_refs=[] destructive_action=null`; revoked seat B token -> `401` after the release approvals (`RESULT: revoked seat token rejected immediately (HTTP 401) (D66)`). All D66 result lines passed (`two-admin approval for app.uninstall`, `harness rejected a signed app.uninstall without two approval_refs`, `revoked seat token rejected`). 
- **CI fixes found by the first two runs.** (1) Seat B was revoked in the D66 stage before the D68 release approvals, so its release decision got `401`; the revoke moved after the release stage (`f99dece`). (2) On hold the relay logged `session_ended reason=device_disconnected` because the tunnel close arrived first; the relay now closes its session before sending `campaign.hold` so it logs `reason=campaign_held` (`f99dece`). (3) The redaction loop treated the integer `approvals` count in the decision response as a list and skipped the top-level `release_code`; it now handles both shapes and prints `release code redacted from artifacts` (`c8bf5f5`). The earlier relay-tunnel artifacts from runs 51929684103 and 51931047100 still contain a one-time release code until they expire (GitHub returned 403 for the artifact delete call; they are not revoked by deletion since the code was already consumed/expired after 10 minutes and the challenge is cleared).

#### Local verification before CI (D68)

- Relay: `npm test` 31/31 (including release code format, hash fixture `<challenge_id>:<code>`), Kotlin `:app:testDebugUnitTest` 124 tests (campaign phases, release evaluator, `CampaignController` Robolectric flow with ledger rows, scope gate matrix).
- Fake-harness relay smoke (`ci-run/d68-smoke.sh`, local, not committed): production relay without `--test-hooks` returns `404` for `_test/unapproved-uninstall`; release request `202`; first approval pending with no code; self-approval on release `403 self_approval_forbidden`; second approval granted with a 6-digit code and 10 min expiry; `release.challenge` carries two distinct `approval_refs` and `code_hash = SHA-256(challenge_id:code)` with no plaintext code; operator view hides the code, approver view shows it; hold/resume `200` with `campaign.hold`/`campaign.resume` envelopes and no approval refs; `campaign.ended` sent at `campaign_ends_at`.

#### Open points (D68)

- D68: `campaign.ends_at` is covered by unit tests and the local fake-harness smoke (`campaign.ended` at the deadline); the emulator CI run exercises `campaign_ended` through the release path only (no `--campaign-ends-at` in CI).
- D68: release effects through the shell are best effort and recorded per step in `campaign_ended` `after_state` / `artifacts/release-state.txt`: `pm revoke` and `dpm remove-active-admin` may be refused by the platform when the permission/admin is not held; the release still completes (enrollment deleted, families blocked). Credential vault destruction is a file delete placeholder because the vault slice does not exist yet. The relay keeps its registry entry for the device after release until the harness reconnects (it re-registers as UNENROLLED after a restart); relay-side commands are denied by the harness `campaign_released` gate in the meantime.
- D68: the release code is shown to approvers in the decision response and the approver approvals view; there is no separate secure message channel to approvers. The challenge hash is stored on the device (`files/campaign/challenge.json`) for 10 minutes; the code itself never reaches the device, the relay log or the artifacts. A release request pending in relay memory is lost on relay restart (same as D66).
- D67: the CI test hook route is off without `--test-hooks`; the emulator job is the only caller. No production relay configuration enables it.

### D69: review notes on slice 14

1. **`campaign.ends_at` runs for real in CI.** The emulator script starts a second relay process on the same port after the first stops, with `--campaign-ends-at 2020-01-01T00:00:00.000Z`, the restored enrollment record and a cleared campaign state (`files/campaign/state.json`, `files/campaign/challenge.json` removed). The device registers, the relay ends the campaign for that device (`RELAY_CAMPAIGN_ENDED ... reason=campaign_ends_at`; the relay also ends the campaign immediately in `registerDevice` when the deadline is already past, so a device that registers after the deadline is not missed), the harness logs `LDAH_CAMPAIGN_ENDED reason=campaign_ends_at`, writes the `campaign_ended` row, keeps the enrollment record, denies `state.get` with `campaign_ended` and denies tunnel opens (`RELAY_TUNNEL_DENIED ... error_code=campaign_ended`). The relay log has `campaign_ended` with `reason: campaign_ends_at`, and the ledger is verified with `--expect-campaign-end`.
2. **Device-admin `exit_255` stays.** On the emulator image `dpm remove-active-admin` exits 255 (no active admin to remove); it is recorded as an exit code in the release effects and is not a failure.
3. **Old artifacts keep their expired codes.** Artifacts from runs 51929684103 and 51931047100 still contain the one-time release code from earlier runs (already consumed and expired; GitHub artifact delete returned 403). New runs add the acceptance check "0 numeric codes across artifacts": `grep -rlE '"release_code":"[0-9]' artifacts/` must find no file (D68/D69 acceptance).

## D70: Slice 15 APK install/update and offline queue

### A. APK install/update (D24 self-update route)

- **Upload.** `POST /v1/devices/{device_id}/apk` with the raw APK bytes (`content-type: application/vnd.android.package-archive`, optional). Operator role only (`403 operator_role_required` for approver seats); the device must be registered (`409 device_not_registered`). The body is bounded by `--apk-max-bytes` (default 64 MiB, `413 apk_too_large`). The relay stores the bytes in memory and at `<apk-dir>/<apk_id>.apk` (flag `--apk-dir`, default `apks`), records `sha256` and `size`, and returns `201 {apk_id, device_id, sha256, size, uploaded_at}`. Relay log line `RELAY_APK_UPLOADED`; relay-log row `apk_uploaded` (no APK bytes).
- **Download.** `GET /v1/apk/{apk_id}?token=<download_token>` serves the APK bytes over the relay's HTTPS server (before seat auth; the token is a per-upload random capability checked with a timing-safe compare, `404` on an unknown id or a bad token, logged as `RELAY_APK_DOWNLOAD_REJECTED reason=not_found_or_bad_token`; the token is never logged; a successful download logs `RELAY_APK_DOWNLOADED`).
- **Command.** `POST /v1/devices/{id}/commands` with `{"family":"app","action":"install","args":{"apk_id":"...","package":"..."}}` (operator role; `404 apk_not_found` for an unknown id or an APK uploaded for another device; package must match the upload's package). `app.install` is not on the D8 destructive list, so no approval is required (no `approval_refs`). The relay signs `app.install` (`command_family: app_management`) with params `{apk_id, package, sha256, size, url}` (no APK bytes on the command channel; `url` is `${--public-url}/v1/apk/{apk_id}?token=...`), and the D28 `options_hash` is taken over those params. Result timeout is `--install-timeout-ms` (default 90000) because a self-update restarts the harness process.
- **Harness (`AppInstaller.kt`).** Downloads the APK over HTTPS to an app-private temp file (size bound from the signed `size`; the download URL host/port must match the configured relay endpoint), computes the streaming SHA-256 and compares it to the signed `sha256`; on mismatch: reject, temp deleted, `command_finished` failed `error_code: install_sha_mismatch` (audited, after_state carries expected/actual hashes, apk_id, package). Then reads the package name/version with `PackageManager.getPackageArchiveInfo` (`install_invalid_apk`, `install_package_mismatch`), pushes the verified file to `/data/local/tmp/ldah-install-<commandId>.apk` with `KadbShell.push` (the app-private temp is not readable by the shell UID), runs `pm install -r <path>` through the UID-2000 shell, and deletes both files. Success: `command_finished` `after_state {package, sha256, version, apk_id, implementation: "shell"}`; the result `data` carries `package`, `version`, `sha256`, `apk_id`. Error codes: `install_sha_mismatch`, `install_package_mismatch`, `install_invalid_apk`, `install_download_failed`, `install_failed`, `install_stage_failed`, `install_shell_unavailable` (failed `command_finished` or `command_rejected`).
- **Self-update (D24).** `pm install -r` of a base APK always kills the app process (Android clears `INSTALL_DONT_KILL_APP` for base APKs; `--dont-kill` applies only to splits). Before running `pm install -r`, the harness writes a pending marker `files/install/pending.json`; on the next process start `AppInstaller.recoverPending()` checks `dumpsys package <pkg>` for the installed `versionName`, writes the `command_finished` row with `after_state.recovered: true`, and sends the recovered `command_result` after registration (`RelayClient.recoveredResults`). `HarnessApplication.onCreate` starts `RelayRunner` when the pending marker exists so the channel comes back without the activity. The relay keeps waiting until `--install-timeout-ms` and receives the post-restart result (`200 ok`).
- **Controller.** `relay/web/` adds an APK file picker `#apkFile`, package field `#apkPackage` (default `dev.ldah.harness`) and an **Install APK** button `#installBtn`: uploads the raw file to `/v1/devices/{id}/apk`, then posts `app/install`. A queued response shows `queued (position N, expires ...)` in the result line; the page polls `GET /v1/commands/{id}` and shows the final result.
- **CI-only negative hook (`--test-hooks`).** `POST /v1/devices/{id}/_test/install-sha-mismatch {apk_id, package}` signs `app.install` with the real download URL/size but a wrong `sha256` (the relay signs the hash of the stored bytes, so the normal path always matches by construction); the harness rejects it with `install_sha_mismatch`. Without `--test-hooks` the route does not exist (`404`).
- **Ledger.** No new harness audit event types: `command_received` / `command_finished` (or `command_rejected`) rows for `app.install` with `command_family: app_management`, `options_hash` over the signed params, `after_state` carrying package, sha256, version and apk_id (plus `recovered: true` for the self-update row).

### B. Offline command queue and replay

- `relay/src/queue.ts`: `CommandQueue`, one FIFO per device with a TTL (`--queue-ttl-ms`, default 300000 ms; `--queue-ttl-ms` 0 disables expiry).
- When a command POST targets a **registered** device whose channel is offline (or whose queue is non-empty or a flush is in progress), the relay does not send anything: it queues the command and returns `202 {status: "queued", queued: true, command_id, device_id, command, queue_position, queued_at, expires_at}`. `202 queued` never means the command ran. An unknown device is still `409 device_not_registered`; destructive actions (`app.uninstall`) are not queued and still need an online channel (`409` as before).
- `GET /v1/commands/{command_id}` (any active seat) returns the status record: `status: queued | delivered | ok | failed | denied | expired`, `queued`, `queued_at`, `delivered_at`, `completed_at`, `expires_at`, `duration_ms`, `error_code`, `implementation`, `command`, `device_id`, `operator_id`, `seat_id`.
- On reconnect (registration) the relay flushes the device queue in FIFO order (`RELAY_QUEUE_REPLAY device_id=... pending=N`), marking each command delivered before pushing it (`queued -> delivered -> result`), so a command is only ever reported as run after its signed result arrives. The result is also shown by `GET /v1/commands/{id}` and in the controller result line (relay log line `RELAY_OPERATOR_RESULT ... queued=true`).
- Queue expiry: a timer (every 1000 ms) marks entries older than the TTL `expired` (`error_code: queue_ttl_expired`, relay log row `command_expired`, line `RELAY_COMMAND_EXPIRED ... reason=ttl_expired`) and audits the expiry in the relay log; an expired entry is never delivered on a later reconnect.
- Relay-log rows: `command_queued`, `command_delivered`, `command_expired` (and `apk_uploaded`). Relay lines: `RELAY_COMMAND_QUEUED`, `RELAY_COMMAND_DELIVERED`, `RELAY_COMMAND_EXPIRED`, `RELAY_QUEUE_REPLAY`, `RELAY_APK_UPLOADED`, `RELAY_APK_DOWNLOADED`, `RELAY_APK_DOWNLOAD_REJECTED`, `RELAY_OPERATOR_RESULT ... queued=true`.

### CI acceptance (D70 + D69 in `emulator-relay.sh`, non-gating emulator job)

1. **D70 A install.** Upload `app/build/outputs/apk/debug/app-debug.apk` (14.68 MB) via `POST /v1/devices/{id}/apk` -> `201`, `sha256` equal to the local `sha256sum`; capture `dumpsys package dev.ldah.harness` `lastUpdateTime`; POST `app/install` for `dev.ldah.harness`; the base APK update kills the process, the script restarts the harness (debug activity) so it reconciles the pending marker; response `200 ok` with `package`, `version`, `sha256` and `recovered: true`; `dumpsys package` shows the installed `versionName` and a changed `lastUpdateTime`.
2. **D70 A sha mismatch.** `_test/install-sha-mismatch` -> `failed`, `error_code: install_sha_mismatch`, `data.actual_sha256` differs from `data.sha256`; ledger `--expect-install-sha-mismatch <command_id>` checks `command_received` -> `command_finished` failed `install_sha_mismatch` with expected/actual hashes and package.
3. **D70 B offline queue.** `am force-stop dev.ldah.harness`; relay logs `RELAY_DEVICE_DISCONNECTED`; POST `state.get` -> `202 queued` (`command_id`, `queue_position: 1`, `queued_at`, `expires_at`), `GET /v1/commands/{id}` shows `queued`; restart the harness -> relay logs `RELAY_QUEUE_REPLAY pending=1`, `RELAY_COMMAND_DELIVERED ... queued=true`, `RELAY_OPERATOR_RESULT ... status=ok ... queued=true`; `GET /v1/commands/{id}` shows `status: ok` with `queued: true`, `delivered_at`, `completed_at`; relay log rows `command_queued` and `command_delivered`; ledger `--expect-queue-replay <command_id>` checks the `command_received`/`command_finished` rows for that command id.
4. **D69 past ends_at.** After the first relay stops: restore `artifacts/enrollment-record.json`, clear campaign state, start the second relay on the same port with `--campaign-ends-at 2020-01-01T00:00:00.000Z` and a new cert/key; device registers -> `RELAY_CAMPAIGN_ENDED ... reason=campaign_ends_at`; logcat `LDAH_CAMPAIGN_ENDED reason=campaign_ends_at`; enrollment record still present; `state.get` -> denied `campaign_ended`; tunnel connect -> `RELAY_TUNNEL_DENIED ... error_code=campaign_ended`; `ends-log.jsonl` has `campaign_ended` with `reason: campaign_ends_at`; ledger `--expect-campaign-end`; stop relay.
5. **Redaction acceptance.** `grep -rlE '"release_code":"[0-9]' artifacts/` finds 0 files -> `RESULT: 0 numeric release codes across artifacts (D68/D69 acceptance)`.

D70/D69 CI result (run 51937295820, commit 831a8c3; both jobs success, 0 `RESULT: FAIL` and 0 `RESULT: WARN` lines, first run green):
- **D70 A upload/install.** `apk-upload.json`: `apk_id 4873160d-c4c1-4b7c-b168-30fe3771a735`, `sha256 97991d85...cff15` (equal to local `sha256sum`), `size 14683014`; `apk-install.json` -> `200` `{"status":"ok","implementation":"shell","duration_ms":1822,"data":{"package":"dev.ldah.harness","version":"0.1.0-skeleton","sha256":"97991d85...cff15","apk_id":"4873160d-...","recovered":true},"command_id":"0cf7b878-5c15-41a3-9240-665cbb11db28"}`; `apk-install-state.txt`: `lastUpdateTime` `2026-12-26 10:57:14` -> `2026-12-26 11:01:20`, `installed_version=0.1.0-skeleton`; `RESULT: app.install via relay API reinstalled dev.ldah.harness from the uploaded debug APK (sha256=..., version=0.1.0-skeleton, command_id=..., dumpsys lastUpdateTime changed) (D70)`. The result carries `recovered: true`: the base APK update killed the harness and the restarted process reconciled the pending marker and replayed the result to the waiting relay.
- **D70 A sha mismatch.** `apk-install-sha-mismatch.json`: `{"command_id":"1a7a5d99-dfed-4e18-80c8-ff59ee02f410","status":"failed","error_code":"install_sha_mismatch","data":{"actual_sha256":"97991d85...","sha256":"204cfad8..."}}`; ledger `install sha mismatch ledger: OK - seq 70 command_received -> seq 71 command_finished error_code=install_sha_mismatch package=dev.ldah.harness expected=204cfad8... actual=97991d85...`; `RESULT: app.install with a wrong sha256 was rejected and audited (install_sha_mismatch, command_id=...) (D70)`.
- **D70 B offline queue.** `queue-command.json`: `202 {"status":"queued","queued":true,"command_id":"a90f85dc-6733-456f-8428-3712a7082b64","command":"state.get","queue_position":1,"queued_at":"2026-12-26T11:01:33.591Z","expires_at":"2026-12-26T11:06:33.591Z"}`; `queue-status-queued.json` shows `status: queued`, `delivered_at: null`, `completed_at: null`; after the harness restarted the relay logged `RELAY_QUEUE_REPLAY pending=1`, `RELAY_COMMAND_DELIVERED ... queued=true`, `RELAY_OPERATOR_RESULT ... status=ok ... queued=true`; `queue-status-result.json` shows `status: ok`, `queued: true`, `delivered_at: 2026-12-26T11:01:38.532Z`, `completed_at: 2026-12-26T11:01:40.053Z`, `implementation: shell`, `duration_ms: 806`; `relay-log.jsonl` rows `command_queued` + `command_delivered` for that id (and `apk_uploaded`); `RESULT: offline queue: state.get while the harness channel was down -> 202 queued (...); replayed on reconnect, executed, status queued -> delivered -> ok; relay log rows command_queued/command_delivered (D70)`.
- **D69 past ends_at.** `ends-stdout.txt`: `RELAY_CAMPAIGN_DEADLINE ends_at=2020-01-01T00:00:00.000Z`, `RELAY_DEVICE_REGISTERED device_id=emulator-5554 ...`, `RELAY_CAMPAIGN_ENDED device_id=emulator-5554 ends_at=2020-01-01T00:00:00.000Z reason=campaign_ends_at`, `RELAY_TUNNEL_DENIED ... status=denied error_code=campaign_ended` (repeated per reconnecting tunnel); `ends-denied.json`: `{"status":"denied","error_code":"campaign_ended"}` for `state.get`; `ends-log.jsonl`: 1 row `campaign_ended` with `reason: campaign_ends_at`; harness logcat `LDAH_CAMPAIGN_ENDED reason=campaign_ends_at`; enrollment record still present; `D69 checks: enrolled=1 denied=1 tunnel=1 row=1 ledger=1`; `RESULT: campaign.ends_at in the past: automatic end ran for real (campaign_ended row, tunnel and state.get denied campaign_ended, enrollment kept, ledger verified) (D69)`.
- **Ledger and earlier stages.** Pulled ledger 120 rows, chain and all checks OK, including `--expect-install`, `--expect-install-sha-mismatch`, `--expect-queue-replay`; the D68 release, D66 approval/uninstall, D63 tools, D62 background (disconnect_count 0 -> 4), D61 controller driver and D59-D60 stages all stayed green; `RESULT: 0 numeric release codes across artifacts (D68/D69 acceptance)`.
- **Artifacts.** New files uploaded in `relay-tunnel`: `apk-upload.json`, `apk-install.json`, `apk-install-code.txt`, `apk-install-state.txt`, `apk-install-sha-mismatch.json`, `queue-command.json`, `queue-status-queued.json`, `queue-status-result.json`, `ends-stdout.txt`, `ends-log.jsonl`, `ends-denied.json`, `ends-cert.pem`.

#### Local verification before CI (D69/D70)

- Relay: `npm test` 36/36 (new `queue.test.ts` FIFO/TTL tests, install validation tests); Kotlin `:app:testDebugUnitTest` (new `AppInstallerTest`: success, sha mismatch, wrong package, download failure/invalid args, failed `pm install`, self-update recovery, old-version recovery failed, dispatcher rows, downloader host checks).
- Local relay smoke (`ci-run/d70-smoke.sh` + `d70-smoke.mjs`, fake WebSocket harness, not committed): APK upload `201` with matching sha, approver upload `403`, bad download token `404`, `app.install` params carry `url`/`sha256`/`size` only (no bytes; params < 4 KB), the fake harness downloads the APK through the URL and matches sha; approver install `403`; unknown `apk_id` `404 apk_not_found`; offline `state.get` -> `202 queued`, status `queued` -> after reconnect `ok` with `queued: true` and relay rows `command_queued`/`command_delivered`; queued command with `--queue-ttl-ms 2000` -> `expired`/`queue_ttl_expired` with relay row `command_expired` and not delivered after reconnect; a relay started with `--campaign-ends-at 2020-01-01T00:00:00.000Z` sends `campaign.ended` to a device that registers after the deadline.

#### Open points (D69/D70)

- D70: the APK store and the command queue live in relay memory (APK bytes are also written under `--apk-dir`, but neither the index nor the queue is reloaded after a relay restart); a relay restart drops pending queue entries and status records. The download capability is a one-time token in the URL; the relay signs the hash of the bytes it stored, so a wrong hash cannot occur through the normal API (the mismatch case is exercised through the gated `_test/install-sha-mismatch` hook, and the harness also rejects a package or archive that does not match the signed package).
- D70: self-update recovery relies on the harness process starting again (system restart via the accessibility binding or the debug activity launch). If the device stays off until after `--install-timeout-ms`, the relay reports a timeout; the recovered result is still sent after the next registration (`command_result` for an already-timed-out command id) and the ledger row has `recovered: true`. Recovered results are sent once per process start after registration.
- D70: offline queue is per-device FIFO only; destructive actions are never queued (online channel required). Expired entries stay in the relay status map as `expired` until the relay process ends; there is no separate harness audit row for queueing/expiry (queueing is relay-side only).
- D69: the `ends_at` run is a second relay process on the same port with a new relay key id (`relay-ends-1`); the device keeps its `device_id` and the restored enrollment record. The old relay-tunnel artifacts of runs 51929684103 and 51931047100 still contain consumed, expired release codes; every run from 51932378682 on passes the 0-numeric-codes artifact check.

## D71: Slice 16 persistence and guards (the §10 layer)

Order: privileges -> keep-alive -> self-heal -> guards -> display mode -> disarm. Each block writes its own ledger rows; each block has its own CI assertion.

### A. Privileges via the shell we already own (no user dialogs)

- Relay command `{"family":"persistence","action":"privileges","args":{}}` -> signed `persistence.privileges` (`command_family: persistence`, operator role, no approval). The harness runs through the UID-2000 shell: `dpm set-active-admin dev.ldah.harness/.persistence.HarnessDeviceAdminReceiver` and `pm grant dev.ldah.harness android.permission.WRITE_SECURE_SETTINGS`. Result and `command_finished` `after_state`: `{device_admin: ok, write_secure_settings: ok}` (error `privileges_failed` otherwise).
- `{"family":"persistence","action":"admin_off","args":{}}` -> `persistence.admin_off` (no approval): the harness deactivates its own admin with `DevicePolicyManager.removeActiveAdmin` (`data {device_admin: removed, was_active}`). Used by the CI final step (see below).
- CI: device admin active (`dumpsys device_policy` shows `dev.ldah.harness/.persistence.HarnessDeviceAdminReceiver`, `testOnlyAdmin=false`), `dumpsys package dev.ldah.harness` shows `WRITE_SECURE_SETTINGS: granted=true`; `pm uninstall dev.ldah.harness` fails with `DELETE_FAILED_DEVICE_POLICY_MANAGER`.
- Final CI step (after the D69 ledger pull, relay stopped): `dpm remove-active-admin` is run and **refused on API 35** (`SecurityException: Attempt to remove non-test admin`; the shell command only accepts admins whose application declares `android:testOnly`, the harness debug app does not). The refusal is kept as artifact `d71-admin-removal.txt`. The admin is then deactivated through the Settings user flow: `am start -n com.android.settings/.DeviceAdminSettings`, tap the `LDAH` row (list dump `d71-admin-list.xml`), tap `Deactivate this device admin app` on `DeviceAdminAdd` (`d71-admin-screen.xml`, `action_button`); `dumpsys device_policy` then no longer lists the admin and `pm uninstall dev.ldah.harness` succeeds; the debug APK is reinstalled (end of run). The harness re-enables its own accessibility service in block C (that is the WRITE_SECURE_SETTINGS check).

### B. Keep-alive

- The relay channel runs from `dev.ldah.harness.session.KeepAliveService` (`foregroundServiceType="specialUse"`, notification channel `ldah_keepalive`, notification id 4101), not from an Activity. `RelayDebugActivity` and `HarnessApplication` call `RelayRunner.start`, which starts that foreground service (`startForegroundService`; when persistence is disarmed it starts the channel directly without the service); the service starts the channel worker thread (`RelayRunner.startChannel`). `ManifestAssertionsTest` asserts the specialUse service list (`HarnessSessionService`, `KeepAliveService`).
- `persistence.keepalive` (operator role, no approval) re-runs the activation: `cmd deviceidle whitelist +dev.ldah.harness` and `am set-standby-bucket dev.ldah.harness active` through the UID-2000 shell, plus one `keepalive_activated` audit row (`after_state {reason, fgs, whitelist, standby_bucket}`; also written on every foreground-service activation, `reason: fgs_start`).
- Watchdog (`WatchdogPolicy` + `RetryCap` 3 per hour, 15 s disconnect threshold, 3 s tick): when the channel stays disconnected it restarts the channel worker (log `LDAH_KEEPALIVE_WATCHDOG_RESTART attempts=N`); after 3 restarts in an hour it stops restarting and reports offline (`LDAH_KEEPALIVE_OFFLINE attempts=3 retry_cap_reached=true`). Unit-tested in `PersistenceTest`; CI checks the foreground service, the whitelist, the standby bucket and the `keepalive_activated` row.
- CI: `dumpsys activity services dev.ldah.harness` shows `KeepAliveService` with `isForeground=true`; `dumpsys deviceidle whitelist` contains `dev.ldah.harness`; `am get-standby-bucket dev.ldah.harness` returns `5` (active).

### C. Self-heal

- `KeepAliveController` runs a self-heal loop (1.5 s tick) while keep-alive is active and persistence is not disarmed: when `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` no longer contains `HarnessAccessibilityService`, it adds `dev.ldah.harness/.persistence.HarnessAccessibilityService` back and sets `accessibility_enabled=1` through WRITE_SECURE_SETTINGS. Each re-enable writes `self_heal_activated` (`after_state {service, reason: accessibility_disabled}`). Retry cap 3 per hour (`LDAH_SELF_HEAL_RETRY_CAP`); a missing permission is logged once (`LDAH_SELF_HEAL_NO_PERMISSION`) and does not consume the cap. It stands down on disarm, release and campaign end (the `PersistenceRuntime.disarm` listener).
- CI: `settings delete secure enabled_accessibility_services` and `accessibility_enabled 0` (the empty-argument form `settings put ... ''` can fail with `Bad arguments` because the empty argument is lost on the device shell); within ~20 s the settings string contains `dev.ldah.harness/.persistence.HarnessAccessibilityService` again, a new `LDAH_SELF_HEAL_ACTIVATED` line is logged and the ledger has the `self_heal_activated` row.

### D. Guards (D22 blocking boundary, verbatim rules)

- `GuardPolicy` (`dev.ldah.harness.persistence.GuardPolicy`, pure) is the one decision for the accessibility guard. It acts ONLY on:
  - the OS uninstall dialog for our package: installer package (`com.android.packageinstaller` / `com.google.android.packageinstaller`) and the dialog text shows `LDAH` or `dev.ldah.harness` -> `BLOCK_UNINSTALL`;
  - OUR device-admin screen: `com.android.settings` `DeviceAdminAdd` showing our package, `HarnessDeviceAdminReceiver` or `LDAH` -> `INTERCEPT_ADMIN_BACK`.
- The "never" list returns `NONE` in every case: Settings navigation (`com.android.settings` other screens), the dialer and emergency dialer (`com.android.dialer`, `com.google.android.dialer`, `com.android.server.telecom`, `com.android.phone`, `com.android.emergency`), reboot and safe mode (power menu in `android` / `com.android.systemui`), the harness Settings screen and release-code entry (`dev.ldah.harness/.settings.SettingsActivity`), another app's uninstall dialog, another app's admin screen. Unit tests: `PersistenceTest` (never list, only-our-package rules, disarmed guard).
- Uninstall-dialog block budget (`BlockBudget`, D22 §0(b)): a removal attempt arms one window of `budget_ms` (default 300000 = 5 min) and `max_blocks` (default 3) blocks; the guard presses Back/Cancel once per block. One block per dialog episode: `HarnessAccessibilityService` ignores repeated window events for 2 s after a block (the OS dialog fires several before it closes). Rows: `block_budget_armed` (top-level `block_expires_at`, `device_id`), `uninstall_prompt_blocked`, `block_budget_expired` (window deadline reached, guard stands down) and `block_budget_exhausted` (attempts used up). Expired and exhausted are different outcomes. A guard config change resets the current window; if the old window had already passed its deadline before the reset, `block_budget_expired` is written first. After stand-down a later removal attempt starts a new bounded window, unless persistence is disarmed.
- The block budget is configurable: `{"family":"persistence","action":"guard","args":{"budget_ms":N,"max_blocks":M}}` -> `persistence.guard` (`budget_ms` 500..600000, optional `max_blocks` 1..20) persists `files/persistence/state.json` and resets the current guard window.
- Back interception: `HarnessAccessibilityService.onKeyEvent` consumes `KEYCODE_BACK` only while the last window is OUR `DeviceAdminAdd` screen and persistence is not disarmed (accessibility XML adds `canRequestFilterKeyEvents` + `flagRequestFilterKeyEvents`); row `device_admin_back_intercepted`. Every other key event returns false.
- CI: budget configured to 20 s; `am start -a android.intent.action.DELETE -d package:dev.ldah.harness` -> `LDAH_BLOCK_BUDGET_ARMED`, `LDAH_UNINSTALL_PROMPT_BLOCKED`, the dialog is dismissed and the harness is still installed; while armed, the harness Settings screen opens and closes on Back without interception (`GUARD_NEVER_OK`); the armed window expires -> `LDAH_BLOCK_BUDGET_EXPIRED` / `block_budget_expired`; budget `max_blocks: 1` plus one prompt -> `LDAH_BLOCK_BUDGET_EXHAUSTED` / `block_budget_exhausted`. The device-admin back interception is unit-tested only (CI does not open the admin screen).

### E. Display mode

- Relay command `{"family":"app","action":"display_mode","args":{"mode":"visible"|"hidden"}}` -> signed `app.display_mode` (`command_family: app_management`, operator role, no approval). The harness sets `dev.ldah.harness.settings.LauncherAlias` enabled/disabled (`PackageManager.setComponentEnabledSetting`) and writes `launcher_visibility_changed` (`after_state {mode, enabled, alias}`). Result `data {mode, enabled, alias}`.
- CI: `hidden` -> result `enabled: false`, log `LDAH_LAUNCHER_VISIBILITY mode=hidden enabled=false`, `dumpsys package` dump `d71-display-dumpsys-hidden.txt`; `visible` -> result `enabled: true`, log `LDAH_LAUNCHER_VISIBILITY mode=visible enabled=true`; `dumpsys package dev.ldah.harness` (`d71-display-dumpsys.txt`) has no `LauncherAlias` under `disabledComponents:` after the `visible` command; the ledger has `launcher_visibility_changed` rows for hidden and visible.

### F. disarm_persistence (D8 destructive, two-admin approval)

- Relay command `{"family":"persistence","action":"disarm","args":{}}` opens an approval request (`action: disarm_persistence`, `command_family: persistence`, params `{}`); two distinct approver seats grant -> the relay signs `persistence.disarm` with two `approval_refs`. The harness dispatcher checks the refs (destructive action `disarm_persistence`); the handler writes `disarm_persistence` (`destructive_action: disarm_persistence`, two `approval_refs`) and calls `PersistenceRuntime.disarm`: persists `disarmed: true`, suspends the guards, stops the self-heal loop and the watchdog, and stops `KeepAliveService` 800 ms after the result left. Enrollment, pairing and the ADB session stay. `after_state` / result `data`: `{reason, guard: suspended, self_heal: stopped, keepalive: stopped, watchdog: stopped, enrollment_kept: true}`.
- Release and campaign end also disarm (`CampaignController` calls the same `PersistenceRuntime.disarm`; they have their own `campaign_ended` rows, no separate `disarm_persistence` row).
- Relay `approvals.ts` now stores `command_family` and `params` on the approval request so the approved command is built from them (`persistence.disarm` has no package).
- CI: request -> pending; seat B grant -> still pending; seat C grant -> `200`, `status: granted`, `command_status: ok`, `data.enrollment_kept: true`; `KeepAliveService` no longer in `dumpsys activity services`; accessibility is cleared with `settings delete secure enabled_accessibility_services` + `accessibility_enabled 0` and the harness does not bring it back: `settings get` returns `null` right after the delete, at 4 s and at 8 s (a second delete runs if the value is still present), and over 8 s there is no new `LDAH_SELF_HEAL_ACTIVATED` log line and no new `self_heal_activated` ledger row; accessibility set back on by shell, a fresh DELETE prompt does not arm the guard (`LDAH_BLOCK_BUDGET_ARMED` count unchanged) and the dialog stays (`packageinstaller` resumed); the enrollment record is still present. Ledger `--expect-d71` verifies the `disarm_persistence` row and the `command_finished` row with two distinct `approval_refs`.

### CI acceptance (D71 in `emulator-relay.sh`, non-gating emulator job)

- The D71 stage runs after D70 and before the D68 release stage: privileges -> keep-alive -> self-heal -> guards -> display mode -> disarm.
- Ledger: `verify_ledger.py --expect-d71` checks the command rows (`persistence.privileges`, `persistence.keepalive`, `persistence.guard`, `app.display_mode` hidden + visible, `persistence.disarm`) and the event rows (`keepalive_activated`, `self_heal_activated`, `block_budget_armed` with `block_expires_at` + `device_id`, `uninstall_prompt_blocked`, `block_budget_expired`, `block_budget_exhausted`, `launcher_visibility_changed` hidden + visible, `disarm_persistence` with `destructive_action` + two distinct `approval_refs`).
- New artifacts uploaded in `relay-tunnel`: `d71-state.txt`, `d71-privileges.json`, `d71-device-policy.txt`, `d71-keepalive.json`, `d71-fgs.txt`, `d71-deviceidle.txt`, `d71-guard-config.json`, `d71-display-hidden.json`, `d71-display-visible.json`, `d71-display-dumpsys.txt`, `d71-display-dumpsys-hidden.txt`, `d71-disarm-request.json`, `d71-disarm-approval-b.json`, `d71-disarm-approval-c.json`, `d71-fgs-after-disarm.txt`, `d71-admin-removal.txt`, `d71-admin-start.txt`, `d71-admin-list.xml`, `d71-admin-screen.xml`, `d71-ledger-check.txt`.
- Result lines: `RESULT: D71 A ...` through `RESULT: D71 F ...`, `RESULT: D71 ledger rows verified ...`.

### Local verification before CI (D71)

- Relay: `npm run build && npm test` 37/37 (D71 command validation: `persistence.privileges` / `keepalive` / `guard` / `admin_off` / `disarm`, `app.display_mode`; approvals mapping for `persistence.disarm`).
- Kotlin: `:app:testDebugUnitTest` (new `PersistenceTest`: never list, only-our-package uninstall/admin rules, disarmed guard, block budget arm/expire/exhaust, retry cap, watchdog 3 restarts then offline, config store round trip; `DeviceCommandsTest.stateGetRetriesOnceWhenTheShellConnectionCloses` for the one retry in `state.get`; the manifest asserts the specialUse service list `HarnessSessionService` + `KeepAliveService`; the scope gate matrix allows `persistence` on LAB_INFRA and TEST_TARGET).
- `bash -n .github/scripts/emulator-relay.sh` and `python3 -m py_compile .github/scripts/verify_ledger.py` pass; `check_d71` was checked on a synthetic row set (positive and a missing-row negative).

#### Open points (D71)

- Watchdog restarts and the device-admin back interception are unit-tested only: the CI emulator does not force a channel disconnect and does not open the device-admin screen. "Report offline" is the harness log line `LDAH_KEEPALIVE_OFFLINE`; after the retry cap the harness cannot tell the relay it is offline (the channel is down).
- The guard matches the OS uninstall dialog by installer package plus dialog label/package text (`LDAH`, `dev.ldah.harness`); a renamed label needs the constant updated. The admin screen must be `com.android.settings` `DeviceAdminAdd`.
- `disarm_persistence` stops the keep-alive foreground service; the relay channel worker keeps running while the process is alive, and an explicit app launch restarts it without the foreground service. After a process restart in the disarmed state the channel starts without keep-alive, self-heal, guards or watchdog.
- A block budget window is per removal attempt: after `block_budget_expired` / `block_budget_exhausted` the guard stands down; a later removal attempt opens a new bounded window unless persistence is disarmed. The 2 s per-dialog debounce means a removal attempt repeated within 2 s of a block is ignored (CI attempts are seconds apart).
- `state.get` retries once (250 ms) when the paired-key ADB shell closes right after an app restart; CI hit an `EOFException` on the first command of the D70 queued `state.get` replay.
- `dpm remove-active-admin` only works for admins whose application declares `android:testOnly` (API 35 refuses it for the harness: `testOnlyAdmin=false`, `SecurityException: Attempt to remove non-test admin`). The CI final step records that refusal, then deactivates the admin through Settings (`DeviceAdminSettings` list -> `DeviceAdminAdd` -> `Deactivate this device admin app`) and asserts `pm uninstall` succeeds; the harness also has `persistence.admin_off` (`DevicePolicyManager.removeActiveAdmin`) for the in-process path. The uninstall-succeeds check runs as a standalone CI shell step at the end of the run (relay stopped), not as a harness command. The CI final step removes the harness and reinstalls the debug APK.

### D71 CI result (run 51953546681, commit 89eb74b; both jobs success, 0 FAIL/WARN lines, emulator API 35)

- A: `persistence.privileges` -> `{device_admin: ok, write_secure_settings: ok}`; `dumpsys device_policy` listed `dev.ldah.harness/.persistence.HarnessDeviceAdminReceiver` (`testOnlyAdmin=false`); `dumpsys package` line `android.permission.WRITE_SECURE_SETTINGS: granted=true`; `pm uninstall dev.ldah.harness` -> `Failure [DELETE_FAILED_DEVICE_POLICY_MANAGER]`. Final step: `dpm remove-active-admin` refused (`java.lang.SecurityException: Attempt to remove non-test admin`, artifact `d71-admin-removal.txt`); `am start -n com.android.settings/.DeviceAdminSettings` opened the Device admin apps list, the `LDAH` row was tapped (278 924), `DeviceAdminAdd` opened (`d71-admin-screen.xml`) and `Deactivate this device admin app` was tapped (540 1010); `dumpsys device_policy` no longer listed the admin; `pm uninstall dev.ldah.harness` -> `Success`.
- B: `dumpsys activity services dev.ldah.harness` showed `KeepAliveService` with `isForeground=true`; `persistence.keepalive` -> `{fgs: true, reason: command, whitelist: ok, standby_bucket: ok}`; `dumpsys deviceidle whitelist` contains `dev.ldah.harness`; `am get-standby-bucket dev.ldah.harness` -> `5`; `keepalive_activated` rows audited (self-heal/keep-alive log shows `LDAH_KEEPALIVE_ACTIVATED reason=command whitelist=ok standby_bucket=ok fgs=true`). Checks: `fgs=1 command=1 whitelist=1 bucket=1`.
- C: after `settings delete secure enabled_accessibility_services` + `accessibility_enabled 0`, `settings get` read `null`; the harness re-enabled `dev.ldah.harness/.persistence.HarnessAccessibilityService` (`back=1`), a new `LDAH_SELF_HEAL_ACTIVATED` line was logged (lines 0 -> 1) and the `self_heal_activated` row was written.
- D: budget 20000 ms / 3 blocks: DELETE prompt -> `LDAH_BLOCK_BUDGET_ARMED block_expires_at=... budget_ms=20000 max_blocks=3` + one `LDAH_UNINSTALL_PROMPT_BLOCKED action=back ok=true dialog_package=com.google.android.packageinstaller`, dialog dismissed, harness still installed; the harness Settings screen opened and closed on Back with `block_lines=1->1` and no `LDAH_DEVICE_ADMIN_BACK_INTERCEPTED`; the window deadline wrote `LDAH_BLOCK_BUDGET_EXPIRED`; budget 20000 ms / 1 block + DELETE -> `LDAH_BLOCK_BUDGET_ARMED` + `LDAH_UNINSTALL_PROMPT_BLOCKED` + `LDAH_BLOCK_BUDGET_EXHAUSTED blocks=1`. Checks: `block=1 never=1 expired=1 exhausted=1`.
- E: `app.display_mode hidden` -> `{alias: dev.ldah.harness.settings.LauncherAlias, enabled: false, mode: hidden}`; `app.display_mode visible` -> `{..., enabled: true, mode: visible}`; `dumpsys package` after `visible` has no `LauncherAlias` under `disabledComponents:`; both `LDAH_LAUNCHER_VISIBILITY` lines; both `launcher_visibility_changed` rows.
- F: request -> `status: pending`; seat B grant -> `approvals: 1, status: pending`; seat C grant -> `200`, `status: granted`, `command_status: ok`, `approval_refs` two distinct ids, `data {enrollment_kept: true, guard: suspended, keepalive: stopped, reason: disarm_persistence, self_heal: stopped, watchdog: stopped}`; `KeepAliveService` absent from `dumpsys activity services`; after disarm `settings delete` -> out `Deleted 1 rows`, `settings get` `null` right after, at 4 s and at 8 s, `self_heal_logs=1->1`, `rows=1->1`; a fresh DELETE prompt with accessibility set back on by shell did not arm the guard (`armed_lines=2->2`) and the dialog stayed (`com.google.android.packageinstaller/.UninstallerActivity`); enrollment record present. Checks: `disarm=1 fgs_stopped=1 selfheal_stopped=1 guard_inactive=1 enrolled=1`.
- Ledger: `RESULT: D71 ledger rows verified: keepalive_activated, self_heal_activated, block_budget_armed/expired/exhausted, uninstall_prompt_blocked, launcher_visibility_changed (hidden+visible), disarm_persistence with two approval_refs (D71)`.
- Earlier stages (D55 .. D70) stayed green; the D70 queued `state.get` replay passed with the one-retry `state.get` fix.
- CI iterations before green (same slice, all fixed): run 51944285321 (empty `WRITE_SECURE_SETTINGS` grep picked the requested-permission line; 3 blocks spent on one dialog hid the expired window; `settings put ... ''` and `dpm remove-active-admin` limits), run 51947356363 (D70 queued `state.get` EOF retry; logcat clear removed), run 51949863686 and 51951778585 (admin removal flow; `settings put ... ''` empty-argument `Bad arguments` replaced by `settings delete`).

## D72, D74-D82: Slice 17 P2P transport seam + authenticated WebRTC data channel (control plane only)

attachment20 (slice 17) adds a second transport behind one interface. Relay behaviour is
unchanged and stays the default. `audit.schema.json` and `command-envelope.schema.json`
draft 14 add the `transport` field and four event types, and are tagged `v0.14-contracts`.

### D74: one transport interface, two transports

- `Transport` (`app/src/main/kotlin/dev/ldah/harness/transport/Transport.kt`): `start()`,
  `stop()`, `status()`. `RelayTransport` wraps the existing `RelayRunner` (unchanged relay
  behaviour). `P2pTransport` is the WebRTC data-channel transport.
- Command handling (`relay/EnvelopeCommands.kt`), seat/approval checks, block budget,
  indicator and the ledger run through the same code on both transports. Only the socket
  differs. The P2P handler builds its dispatcher with the same executors but
  `campaignHooks = null` (see KNOWN_LIMITS.md).
- Every audit row carries `transport: "relay" | "p2p"` (required in the audit schema
  draft 14). Every command envelope carries `transport` in its signed body: the relay signs
  `relay`, the P2P peer signs `p2p`. The harness rejects an envelope whose `transport` is
  missing or does not match the transport it arrived on (`transport_mismatch`).
- New audit event types: `p2p_arm_opened`, `p2p_arm_closed`, `p2p_handshake_rejected`,
  `p2p_session_established`.

### D75: harness is the offerer, controller knocks

- Room id = lowercase base32 (no padding) of HKDF-SHA256(seat_secret, salt = 32 zero bytes,
  info = `"ldah/p2p/room/v1"`, 16 bytes) = 26 characters. Test vectors:
  `gcs6j4zmpkv4kbwpkggd4bufmy` and `djavu4bjlioshhvvngdhnxea3q` (`TransportCoreTest`).
- Knock frame: `{"type":"knock","room":<room>,"seat_id":<id>,"nonce":<b64>,"sig":<b64>}`.
  Signature = Ed25519 over UTF-8 `"ldah/p2p/1|knock|" + room + "|" + nonce` with the
  enrolled seat key.
- The harness verifies seat enrolment and the knock signature before any SDP. Unknown or
  unenrolled knocker: audit `p2p_handshake_rejected` (`error_code: unknown_knocker`),
  signalling `bye {"reason":"unknown_knocker"}`, no offer, harness stays in the room.
  A second knock while a session is active: `p2p_handshake_rejected`
  (`error_code: session_active`), `bye {"reason":"session_active"}`.
- The offer is sent only after the knock verifies and carries the harness DTLS
  fingerprint.

### D76: signalling client

- `SignallingClient` (`p2p/SignallingClient.kt`): one WebSocket, frames
  `knock | offer | answer | candidate | bye` only. Off by default: `P2pConfigRepository`
  returns null unless the build is debuggable and `files/p2p/config.json` exists.
- URL, optional token and seat keys come from runtime config only. No provider URL, key,
  SDK or token is in the source, the APK or the repo. The stub and peer are test tools in
  `tools/`.
- Join = `<signalling_url>/room/<room_id>`; token sent as `Authorization: Bearer <token>`
  when set. `ws://` is supported; `wss://` uses the platform TLS trust store (no pinning;
  see KNOWN_LIMITS.md).

### D77: session binding

- 32 random bytes single-use nonce per side, 30 s TTL per side. Each side signs
  `Ed25519(protocol_id || own_dtls_fp || peer_dtls_fp || nonce)`: the raw byte
  concatenation of the UTF-8 `protocol_id` (`ldah/p2p/1`, 15 bytes), the signer's own
  64-character lowercase hex SHA-256 DTLS fingerprint (ASCII, colons removed), the peer's
  fingerprint (same form), and the 32 raw nonce bytes. No separator bytes.
- Controller (peer) signature travels in the signalling `answer`; the harness verifies it
  against the enrolled seat key and the expected transcript before any envelope is
  accepted. Harness signature is the first framed control on the data channel:
  `{"type":"binding","nonce":<b64>,"sig":<b64>,"transport":"p2p"}`.
- Mismatch, replay (nonce already used), expiry or a malformed signature closes the data
  channel and writes `p2p_handshake_rejected` (`error_code`: `signature_invalid`,
  `nonce_replayed`, `nonce_expired`, `malformed_frame`, `unknown_knocker`,
  `session_active`). The negative matrix is unit-tested (`P2pSessionTest`,
  `TransportCoreTest`).

### D78: framing

- Frame = 1 byte kind (`0x01` JSON, `0x02` chunk, `0x03` ack) | 4-byte big-endian length
  (payload bytes) | 2-byte msg id | payload. Max 16 KiB payload per frame. A JSON message
  larger than 16 KiB is split into `0x02` chunks with the same msg id followed by a
  zero-length terminator chunk. The reassembler enforces a 1 MiB cap and a per-message
  timeout.
- Rejected: over-cap message, out-of-order or duplicate msg id, chunk for an unknown id,
  malformed header, timeout.
- Data channel label `ldah/ctrl`, ordered + reliable, no compression extension. Data
  channels only: no media, camera or microphone.

### D79: signalling is untrusted infrastructure

- The signalling service sees SDP, ICE candidates and the hashed room id only. It never
  sees command envelopes. It can drop or deny service; it cannot decrypt or impersonate
  (D77 binding + enrolled seat key).
- The harness leaves the room and closes its socket at session end; the stub notifies the
  other side with `bye {"reason":"harness_left"}`. Audit row `session_ended` (`reason`:
  `controller_closed` | `window_closed` | `device_disconnected`, `transport: "p2p"`).

### D80: armed window

- P2P is reachable only while an armed window is open. Opening is explicit (operator
  action; debug build: `P2pDebugActivity --el arm_ms N`), bound to the initiator
  (controller) and clamped to the block-budget cap of 5 minutes
  (`armed = min(requested, 300000)`).
- Rows: `p2p_arm_opened` (`after_state.initiator`, `indicator_location: "controller"`,
  `after_state.budget_ms`), `p2p_arm_closed` (`after_state.reason`: `window_expired` |
  `closed`).
- On-device indicator while open: `LDAH_P2P_INDICATOR state=ARMED bound_to=controller`
  (log markers `LDAH_INDICATOR_UP bound_to=controller` / `LDAH_INDICATOR_DOWN
  bound_to=controller`).
- The window auto-closes at expiry: data channel and signalling socket close and the
  indicator goes down. An active session ends with `session_ended` + `window_closed`. No
  renewal without a fresh explicit arm.

### D81: WebRTC dependency

- `io.getstream:stream-webrtc-android:1.3.10` (Apache-2.0); ABIs limited to `arm64-v8a`
  and `x86_64` via `ndk.abiFilters`. SHA-256 pins in `gradle/verification-metadata.xml`
  cover the AAR/module/POM and the two `androidx.annotation` artifacts it brings in.
  APK size delta and licence notes: KNOWN_LIMITS.md.

### D82: CI acceptance (`p2p-control` job)

- Job `p2p-control` in `.github/workflows/app-build.yml`; the relay jobs are untouched.
  Runner: `tools/signal-stub/server.mjs` on 127.0.0.1:8787 (loopback only, no
  persistence, logs message kinds only) and `tools/p2p-peer/peer.mjs`
  (`@roamhq/wrtc` 0.10.0, BSD-2-Clause, CI-only tool, not in the APK) holding the
  enrolled seat key. Emulator reaches the stub at `ws://10.0.2.2:8787`, `iceServers: []`.
- Flow: unknown knocker refused (no SDP) -> enrolled knock -> offer/answer -> data channel
  -> binding -> `state.get` (ok) -> `app.uninstall` without approvals (denied,
  `approval_required`) -> bye -> harness leaves the room, its signalling socket closes and
  the peer gets `bye harness_left`.
- `verify_ledger.py --expect-p2p`: chain OK; `transport` present on every row and in
  {relay, p2p}; `p2p_arm_opened` (initiator controller, indicator controller);
  `p2p_handshake_rejected` with `unknown_knocker`; `p2p_session_established` with
  `after_state.candidate_pair_type` in host/srflx/relay/unknown; `state.get`
  command_received + command_finished (success) with transport p2p; denied
  `app.uninstall` row (command_rejected, `approval_required`) with transport p2p;
  `session_ended` `controller_closed`; `p2p_arm_closed` `window_expired`.

### D82 CI result (run 52011376002, commit 55e7ce4)

- `build` and `p2p-control` success; `emulator-smoke` (relay path, untouched) success.
- `p2p-control`: real WebRTC ICE between the API 35 x86_64 emulator and the Node peer on
  the runner over `ws://10.0.2.2:8787` with `iceServers: []`. Selected candidate-pair type
  `srflx` (harness `p2p_session_established` row and peer `getStats`).
- Peer log: unknown knocker refused `unknown_knocker` with `offer_generated: false` (no
  SDP); enrolled knock -> offer (707 B) -> answer -> data channel `ldah/ctrl` open ->
  harness binding verified; `handshake_ms: 1226`; `state.get` result `ok`,
  `first_envelope_ms: 2207`; `app.uninstall` result `denied` / `approval_required`; peer
  `bye controller_closed`; stub logged `ws_closed conn=a` then `notified bye harness_left
  to=b` 2 ms later (D79: harness socket closed at session end). Stub log has message kinds
  only (no SDP, signature, envelope or token).
- Harness logcat: `LDAH_P2P_ARM_OPENED budget_ms=20000 initiator=controller`,
  `LDAH_INDICATOR_UP bound_to=controller`, `LDAH_P2P_HANDSHAKE_REJECTED
  reason=unknown_knocker`, `LDAH_P2P_OFFER_SENT`, `LDAH_P2P_SESSION_ESTABLISHED
  candidate_pair=srflx`, `LDAH_P2P_BINDING_SENT`, `LDAH_P2P_SESSION_ENDED
  reason=controller_closed`, `LDAH_P2P_SIGNAL_CLOSED reason=controller_closed`,
  `LDAH_P2P_ARM_CLOSED reason=window_expired` at the 20 s deadline, `LDAH_INDICATOR_DOWN
  bound_to=controller`, `LDAH_P2P_DONE`.
- Ledger (8 rows, chain OK, `verify_ledger.py --expect-p2p` OK): `transport: p2p` on every
  row; seq 1 `p2p_arm_opened`, seq 2 `p2p_handshake_rejected` (`unknown_knocker`), seq 3
  `p2p_session_established` (`candidate_pair_type: srflx`), seq 4-5 `command_received` /
  `command_finished` `state.get` (`success`), seq 6 `command_rejected` `app.uninstall`
  (`approval_required`), seq 7 `session_ended` (`controller_closed`), seq 8
  `p2p_arm_closed` (`window_expired`).
- Job checks: no ICE provider URL pattern in repo sources, no run token in the APK, no ICE
  URL in the APK. CI debug APK 35,835,733 bytes (local build 35,863,640; v0.13 baseline
  14,715,886; delta +20.17 MiB, see KNOWN_LIMITS.md).
- Earlier failing iterations of `p2p-control` were tool-side only (`crypto.hkdfSync`
  returns an ArrayBuffer on Node 24; the peer read a `Uint8Array` as a Buffer and matched
  the refusal `bye` as the session-end `bye`); no harness logic changed after the first
  on-device run.

## Slice 18 contracts (D83-D90), tag `v0.15-contracts`

### D83 armed window ends with the session

- A session end leaves the room, closes the signalling socket, takes the indicator down and
  closes the armed window: `p2p_arm_closed` with `after_state.reason = "session_ended"`
  (previously the window outlived the session until `window_expired`). A new session needs
  a new window and a new arm code: there is no re-arm, no rejoin and no renewal.
- Indicator states: `ARMED` (no controller bound; shows the arm code) and `ACTIVE` (bound
  to the controller seat; shows the seat fingerprint `fp`). Up for the whole window, bound
  to the initiator (`indicator_location = controller`), non-touchable and non-focusable so
  the release-code field stays reachable while armed.

### D84 per-arm code

- 60 bits from `SecureRandom`, base32 lowercase, 12 characters shown `XXXX-XXXX-XXXX`.
  Raw bytes: 8 bytes, top 60 bits, low nibble of byte 7 zero. Every 12-character base32
  string is a canonical code (12 x 5 = 60 bits).
- Life of the window, single use (D85 consumes it on a successful bind). Never logged,
  never in an audit row, never written to disk and never in an artifact; the CI redaction
  check scans artifacts, ledger, logcat, signal log, repo sources and the APK.
- Room id v2: `base32(HKDF-SHA256(arm_code_bytes || seat_pubkey, "ldah/p2p/room/v2", 16))`.
  Room id v1 (`ldah/p2p/room/v1`, seat secret) is removed.
- Offer frame adds `harness_pub` and `harness_proof = HMAC-SHA256(arm_code_bytes,
  "ldah/p2p/harness/v1" || harness_pub || room_id)`; the controller verifies the proof
  before it trusts the harness identity key that signs the session binding.
- Fixed vector: arm bytes `123456789abcdef0` + seat pubkey `00..1f` -> arm code
  `ci2fm6e2xtpp` (`CI2F-M6E2-XTPP`), room `v6zibekypqsb3qq4lo24fgyj7a`, harness proof
  (harness pub 32 x `0xaa`) `d57536d2504c4f90cbe5e6b799234ee091969b3409cac2e9dada76a9f3f976c6`.

### D85 failed knocks, arm consumption, knock flood

- A knock that fails identity verification is refused and audited
  `p2p_handshake_rejected` (`unknown_knocker`), generates no SDP, and does not consume the
  arm.
- Max 5 failed knocks per window: the 5th closes the window early, audits `p2p_arm_closed`
  with `reason = "knock_flood"` (`session_was_open = false`), sends `bye knock_flood`, takes
  the indicator down and closes the signalling socket.
- A successful bind consumes the arm (`ArmedWindow.consume()`); any further knockdown is
  refused and audited `p2p_handshake_rejected` (`arm_consumed`) without disturbing the
  active session.

### D86 normal path, developer-options gate, signalling URL

- P2P leaves debug-only. The normal path is Settings -> `P2pRuntime.arm`: real
  `HarnessSessionService` specialUse foreground service, real system-overlay indicator
  (`P2pIndicatorOverlay`, `TYPE_APPLICATION_OVERLAY`, not touchable, not focusable).
- `P2pDebugActivity` and the debug config store are demoted to a developer-options gate
  (`files/devoptions/options.json` `{"enabled":true}`, debuggable builds only), the same
  pattern as `--test-hooks`. The p2p-control job uses the normal path only.
- Signalling URL: operator-editable in Settings (`files/settings/settings.json`,
  `signalling_url`), validated (`wss://host[:port][/path]`, or `ws://127.0.0.1[:port][/path]`
  only; no userinfo, query or fragment), no default. Empty or invalid URL refuses arming
  with an on-device message (fail closed). Signalling token is not part of the normal path.

### D87 browser seat key, local seat enrollment

- The static console page generates an Ed25519 keypair, stores the seed in IndexedDB, shows
  the public key as 52 base32 characters + `-` + 4-character checksum (first 20 bits of
  SHA-256(`"ldah/seat-key/v1" || keyBase32`), base32). Seat id = `"seat-"` + first 16 hex of
  SHA-256(`"ldah/seat-id/v1" || public_key`); fingerprint = first 8 hex of
  SHA-256(public_key). Fixed vector (pubkey `00..1f`): key
  `AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQTCQKRMFYYDENBWHA5DYPQ`, checksum `P3A3`, seat id
  `seat-07c44cfc9b9cfdcf`, fingerprint `630dcd29`.
- Operator pastes the public key on the harness; the checksum is validated, a wrong
  checksum is rejected (`checksum_mismatch`) with no row and no pending request.
- Add and remove go through the existing approval mechanism: `approval_requested`
  (actor operator `device-operator`, `command_family = approval`, `transport = p2p`), then
  two `approval_granted` rows from two distinct approver ids (`actor_type = approver`); the
  requester cannot approve (`self_approval`), a duplicate approver is rejected
  (`approval_duplicate`), a denial writes `approval_denied` and cancels the request.
- The change is audited after the second distinct grant: new event types
  `p2p_seat_enrolled` / `p2p_seat_revoked` (`command_family = enrollment`, `transport =
  p2p`, `actor_type = operator`, `operator_id = device-operator`, `approval_refs` = the
  approval id, `after_state`: `seat_id`, `approval_id`, `approvers` [both ids],
  `key_checksum`, `key_fingerprint`). Seat registry: `files/seats/seats.json` (public key
  only: `seat_id`, `public_key`, `key_base32`, `key_checksum`, `status`,
  `enrolled_at`, `approval_refs`); pending request: `files/seats/pending.json`.
- The page exports and imports the 32-byte seed as 52 base32 characters, shown once and cleared;
  the seed is never logged.

### D88 static console page (`web/`)

- Static files only: `index.html`, `console.css`, `console-core.js`, `console.js`,
  `vendor/tweetnacl.min.js` (TweetNaCl.js 1.0.3, public domain / Unlicense, pinned SHA-256
  in `web/THIRD_PARTY.md`), `vendor/tweetnacl.LICENSE`. No server code, no secrets, no
  runtime CDN, no inline script/style/handlers; CSP `default-src 'self'` as header and meta.
- Three panels only: seat (generate, public key + checksum, export once, import), connect
  (signalling URL, arm code `XXXX-XXXX-XXXX`), session (state, one read-only command
  `state.get`, one denied command `app.uninstall`, audit tail) plus the placeholder text
  "mirror not wired yet (Slice 19)".
- Browser support target: Chrome for Android and desktop Chromium. The page uses same-origin
  WebSocket + WebRTC from the page; the room id and arm proof are computed with the same
  vectors as Kotlin (`tools/p2p-console/core-check.mjs`).

### D89 `p2p-control` CI (Node peer negative driver + headless Chromium)

- `tools/signal-stub/server.mjs --static web`: loopback static server on the same origin as
  the signalling WebSocket, CSP header `default-src 'self'`.
- `tools/p2p-console/`: Playwright 1.66.1 pinned (`package.json` + `package-lock.json`),
  `console-run.mjs` phases `seat`, `connect`, `reconnect` on one persistent browser profile
  (IndexedDB); `core-check.mjs` cross-checks the JS core against the Kotlin vectors.
- `tools/p2p-peer/peer.mjs` stays the negative-case driver for the Node peer: unenrolled
  knock, wrong-key answer, replay of the used nonce, no answer for 30 s (`expired_nonce`),
  four more unenrolled knocks -> knock flood closes the window.
- CI flow (`.github/scripts/emulator-p2p.sh`): normal path via Settings UI (URL, seat
  enrollment with two approvers, arm) for two windows; `adb reverse tcp:8787 tcp:8787` so
  the harness reaches `ws://127.0.0.1:8787` (the only non-wss value the validator accepts).
  Window 1 negative peer; window 2 console: arm code read into a host temp file mode 600,
  typed into the page, channel established, `state.get` ok, `app.uninstall` denied, session
  end closes the window, reconnect with the consumed code refused. Relay jobs unchanged.
- `verify_ledger.py --expect-p2p`: chain OK; every row `transport = p2p`; at least 2
  `p2p_arm_opened` (controller, indicator controller); `p2p_handshake_rejected` with
  `unknown_knocker` (>= 5), `signature_invalid`, `replayed_nonce`, `expired_nonce`;
  at least 2 `p2p_seat_enrolled` each with two distinct approvers; `approval_requested` +
  4 `approval_granted`; `p2p_session_established` with `candidate_pair_type` in
  host/prflx/srflx/relay/unknown; `state.get` success; `app.uninstall` denied
  `approval_required`; `session_ended` `controller_closed`; `p2p_arm_closed` reasons
  include `knock_flood` and `session_ended`.
- Result: CI run 52060311652 on commit `c5a6f86` (tag `v0.15-contracts`) is green
  (build, emulator-smoke and p2p-control) and printed `RESULT: P2P OK`: arm code entry ->
  channel 451 ms, entry -> first `state.get` 994 ms (page-side 520 ms), session end ->
  window closed 3 ms (harness logcat; UI observed 4125 ms), 25 ledger rows with chain
  OK, `RESULT: 0 arm codes across artifacts`, Chromium 161.0.8219.4, CSP header
  `content-security-policy: default-src 'self'`, page transfer 69,578 bytes (5 files),
  candidate pair `prflx` (local_type=prflx, remote_type=host).

### D90 campaign hooks over P2P, srflx answer, per-ABI split APK

- `campaign.hold`, `campaign.resume`, `campaign.ended`, `release.challenge` over P2P are
  wired to the same `CampaignController` and `CampaignHooks` as the relay path.
  Unit test `P2pSessionTest.campaignCommandsWorkOverP2p`: hold -> `hold_campaign` row with
  `transport = p2p`, phase HOLD; resume -> `resume_campaign` row, phase ACTIVE;
  `release.challenge` without two approval refs -> denied `approval_required`;
  with two distinct refs -> accepted, challenge stored, `release_requested` row with
  `transport = p2p`.
- `srflx` question answered: the Slice 17 CI "srflx" was a peer-reflexive candidate
  (`prflx`) mislabelled by `WebRtcLink.pairType` (it mapped `prflx` to `srflx`). No STUN or
  TURN server is configured anywhere (`iceServers: []`; no default baked in). `pairType` now
  reports `prflx` separately; a successful pair with `iceServers: []` is `host` or `prflx`,
  and `srflx` only appears with a configured, reachable STUN server. The harness logs
  `LDAH_P2P_CANDIDATE_PAIR type=... local_type=... remote_type=...`.
- Per-ABI split APK measured (arm64-v8a only, debug) without changing release packaging:
  see KNOWN_LIMITS.md section 2 and the Slice 18 report.

### Slice 19 (D91-D98): screen mirroring and input over P2P, contract tag `v0.16-contracts`

- D91 `VideoSource` (`app/src/main/kotlin/dev/ldah/harness/capture/VideoSource.kt`):
  `VideoConfig` then `VideoPacket` data classes and the `VideoSource` interface
  (`start(onEvent)`, `stop()`). `ScrcpyVideoSource` is primary; `MediaProjectionVideoSource`
  (VirtualDisplay + MediaCodec H.264, `os_indicator = true`) is the fallback and is not
  selected by the harness in this slice. The browser sees only our format:
- Framing v2 stream substreams: kind `0x02`, 16-bit tag `1..255` = substream id (`1` = video).
  Control messages stay text/control kinds and their ids now start at `0x0100` (wrapping in
  `0x0100..0xFFFF`). A stream chunk payload is a 17-byte header: `flags(1)` (bit0 =
  keyframe), `pts_us(8, BE)`, `frame_len(4, BE)`, `offset(4, BE)`, then bytes; chunk size <=
  16367 bytes so a full frame fits in the 16 KiB frame limit with header.
- Video control message `video.config` (JSON, control channel): `type`, `codec` (`h264`),
  `codec_string` (`avc1.PPCCLL`), `csd` (base64 avcC record), `width`, `height`,
  `device_width`, `device_height`, `capture_source`, `os_indicator`. A mid-session change
  re-sends `video.config`; the page reconfigures the decoder without a reconnect.
- D92 scrcpy server is vendored at `tools/scrcpy/scrcpy-server-v5.2.jar` (SHA-256
  `24c077cb675b72adfa759e9d46a561585201a999fba172e196de85c71aae7e56`, 734,678 bytes,
  Apache-2.0, `tools/scrcpy/LICENSE`, `SHA256SUMS`, `README.md`) and packaged as
  `assets/scrcpy-server-v5.2.jar`. The version string lives in one constant
  (`ScrcpyVideoSource.SERVER_VERSION = "5.2"`). Launch uses the existing Kadb ADB entry only:
  push jar to `/data/local/tmp/ldah-scrcpy-server.jar`, start
  `app_process / com.genymobile.scrcpy.Server 5.2 tunnel_forward=true control=false audio=false video=true video_codec=h264 max_size=720 video_bit_rate=1500000 max_fps=15 scid=4c444148 log_level=info`,
  connect `localabstract:scrcpy_4c444148`. No adb server, no adb forward, no network listener.
  The parser is one file (`ScrcpyV52Parser.kt`), matched to the pinned v5.2 sources: 64-byte
  device name, 4-byte codec id `0x68323634`, then 12-byte headers (session meta when
  `header[0] & 0x80`: width/height; else `pts_flags(8, BE)` with bits 63/62/61 = session /
  config / keyframe and low 61 bits pts in us, `size(4, BE)`, Annex-B payload). Stop kills the
  server (`pkill -f com.genymobile.scrcpy.Server`) on stop, session end, window close and
  failure; CI checks `ps -A` for a leftover `app_process` (`leftover_app_process=0`).
- D93 video starts only after `binding.verified` inside an open window and stops on window
  close, session end or channel loss. Audit rows `video_stream_started` / `video_stream_stopped`
  (`command_family = screen`, `transport = p2p`): `after_state` has `capture_source`, `codec`,
  `width`, `height`, plus `frames_sent`, `bytes_sent`, `duration_ms`, `stop_reason` on stop.
  Window expiry mid-stream stops the stream, closes the session (`window_closed`) and the page
  shows window expired and to re-arm.
- D94 budget: `max_size = 720`, `video_bit_rate = 1,500,000` bps, `max_fps = 15`; frames over
  the fps ceiling are dropped (not queued); when the channel `bufferedAmount` is high,
  non-keyframes are dropped; a stall watchdog (8 s without a frame) restarts the stream once,
  then stops with `stop_reason = stalled`. Observed average bitrate, MB per hour and hours in
  20 GB are reported in KNOWN_LIMITS.md.
- D95 page: WebCodecs `VideoDecoder` (`avc1.PPCCLL`, `description` = avcC bytes,
  `optimizeForLatency: true`) decodes to the letterboxed canvas; pointer events map to device
  coordinates (`deviceToCanvas` / `canvasToDevice`) and go through the existing `input.tap` /
  `input.swipe` / `input.key` / `input.text` commands; stats line shows fps, bitrate, dropped
  and decoder queue depth; a missing `VideoDecoder` shows a clear message; CSP unchanged
  (`default-src 'self'`).
- D96 CI `p2p-control`: headless Chromium against the emulator binds and decodes a first
  frame, checks canvas pixels are not uniform, samples 10 s (frames decoded, bytes, avg
  bitrate), proves an input round trip by a device-side accessibility tree change, ends the
  session from the page (`session_ended`, no frames after close, audit row, no leftover
  `app_process`), and runs a short expiry window (`window_expired`, page notice, no frames
  after close). Relay jobs stay green.
- D97: seat enrollment shows a short 8-hex key fingerprint on both the harness Settings
  screen (`RESULT=approval_requested ... checksum=... fp=<8hex>`) and the console page; CI
  compares the two. `window.closing` is pushed to the page about one second before the
  window closes. `campaign.hold` / `campaign.resume` over P2P are exercised in the CI
  emulator (not JVM-only). The manual Chrome-for-Android checklist is in KNOWN_LIMITS.md.
- D98 limits: no keyframe request path (a decode error restarts the stream); no audio,
  clipboard, pinch or long press; no per-ABI split.
- Result: CI run 52072474709 on commit `20b3059` (tag `v0.16-contracts`) has workflow
  conclusion success (`build` and `p2p-control` green; `emulator-smoke` is the
  informational `continue-on-error` job and its relay script passed, while the onboarding
  sub-script hit a system ANR dialog). `p2p-control` printed `RESULT: P2P OK`: bind ->
  first decoded frame 1,144 ms, 324x720 `avc1.42C029` from scrcpy, 10 s sample 99 frames /
  81,917 bytes / 65,507 bit/s / 0 dropped, canvas non-uniform (range 232, variance 4362.3),
  canvas tap -> device text change, campaign hold/resume ok over P2P, end session frames
  after end 0, expiry window `window.closing` push 383 ms, 0 frames after close, 0 leftover
  `app_process`, 37 ledger rows chain OK (`video_stream_stopped` reasons `session_ended`,
  `window_expired`), 0 arm codes leaked, budget 29.5 MB/hour and 678.0 hours in 20 GB at
  the observed rate.

## Slice 20 (D99-D103): hardening, closeout, v1.0.0 — contract tag `v1.0-contracts`, repo tag `v1.0.0`

### D99 connection diagnostics and real-network rehearsal

- The static console page has a fourth panel, **Connection diagnostics**, live from the
  browser's own `pc.getStats()`: connection state (`connecting` / `bound` / `open, not
  bound` / `ended` / `window expired` / `window closed` / `not connected`), selected
  candidate pair type (`host` / `srflx` / `prflx` / `relay`, with local and remote
  candidate types), a clear path word **DIRECT** or **RELAYED** (`RELAYED` only when a
  candidate type is `relay`, otherwise `DIRECT` for host/srflx/prflx), bytes sent and
  received on the selected pair, round-trip figure from the pair's
  `currentRoundTripTime`, and seconds left in the armed window.
- The binding frame carries `window_remaining_ms` (remaining armed-window time at bind,
  relative so the page needs no clock sync; `P2pSessionTest` asserts it is positive and
  within the 5-minute cap). The page computes the countdown locally; `window.closing` and
  session end show `0 s`.
- `RUNBOOK.md` section 10 is the numbered real-network rehearsal: lab phone on mobile
  data, operator phone on Wi-Fi, console page served over HTTPS, a real `wss://`
  signalling URL, what to record for each outcome, and what to report back if it fails.
  It requires no terminal. CI (`p2p-control`) asserts the diagnostics panel in the headless
  Chromium run (pair type, DIRECT/RELAYED, bytes, RTT, arm window left > 0, DOM matches
  state, `0 s` after window expiry) and records the numbers.

### D100 dormant capture source

- `capture/CaptureSelection.kt`: selection is one compile-time constant,
  `CaptureSelection.SELECTED = "scrcpy"`; `P2pTransport` builds the source only through
  `CaptureSelection.create`. There is no UI, no setting and no config key that can choose
  `MediaProjectionVideoSource` in a release build (it stays in the tree and compiles).
- Unit test `CaptureSelectionTest`: default selection is `scrcpy`; MediaProjection is not
  the default; a developer-options debug config naming `capture_source` /
  `video_source = media_projection` still leaves the selection at `scrcpy`; no
  `P2pConfig` / `P2pConfigStore` field names a capture source.
- `KNOWN_LIMITS.md` states: dormant, compiles, never exercised on a device, consent flow
  not wired.

### D101 documents

- `THREAT_MODEL.md` (adversary set: hostile signalling service, hostile TURN operator,
  passive network observer, stolen seat key in browser storage, stolen lab phone, ledger
  tampering, arms the harness does not have), `RUNBOOK.md` (enroll a seat, arm a window,
  connect, end a session, window expiry, revoke a seat, rotate a seat key, recover from a
  stuck capture process, verify the ledger by hand, real-network rehearsal),
  `KNOWN_LIMITS.md` (final read: numbers from Slices 17-19, TURN budget math observed vs
  ceiling, dormant source, untested paths), `ROADMAP.md` (v1.1 queue in order, and
  "cloud sync" = the console pulls state and ledger during a session, no background sync).

### D102 one gate job and relay ANR retry

- `v1-gate` job in `.github/workflows/app-build.yml`: blocking (no `continue-on-error`),
  needs `p2p-control`, downloads its artifacts and runs `.github/scripts/v1_gate.py`,
  which reads the single lifecycle run and prints ONE line:
  `RESULT: V1.0 GATE enroll=ok ... arm=ok ... bind_ms=... first_frame_ms=...
  frames_10s=... tap_round_trip_ms=... end=ok ledger_chain_ok=1 leftover_processes=0 ...`.
  Exit 0 only when every element holds.
- Relay ANR retry: `.github/scripts/anr_dismiss.py` dismisses a system "isn't responding"
  dialog (tap Wait). `emulator-all.sh` gives the ANR-prone scripts one retry after a
  dismissal; `emulator-onboarding.sh` dismisses during its logcat poll; `emulator-relay.sh`
  dismisses before its UI steps. The informational job (`emulator-smoke`) keeps
  `continue-on-error: true` and its display name says a red run does not block a release;
  it is the only job marked `continue-on-error`. `p2p-control` stays blocking.

### D103 release

- Compliance table below lists D1..D103 with status and evidence, plus the explicit
  done-but-not-exercised list. Tags: `v1.0-contracts` (contracts) and `v1.0.0` (repo),
  both on the CI-green commit.

### v1.0.0 release note

**In:** harness with onboarding, enrollment, P2P transport over WebRTC data channels
(one transport interface shared with the relay path), bounded armed windows (max 5
minutes, end with the session), single-use 60-bit arm codes, local seat enrollment and
removal with two distinct approver ids, scrcpy-server v5.2 video over the data channel
(framing v0.16 substream 1, WebCodecs mirror canvas, input tap/swipe/key/text), campaign
hold/resume over P2P, on-device audit ledger with SHA-256 hash chain, static console page
with seat key, connect, live mirror, input, audit tail and the new connection diagnostics
panel (CSP `default-src 'self'`), relay path and ws-scrcpy-web reduced profile unchanged,
blocking v1.0 gate and informational relay regression in CI.

**Deliberately not in:** audio, clipboard streaming, pinch / multi-pointer gestures, long
press, multi-device / device list, doorbell / remote arming, media browser, background
cloud sync (there is no server; "cloud sync" means the console pulls state and ledger
during a session), per-ABI split APK, WASM decoder fallback, production signalling
service, TURN/STUN configuration, MediaProjection fallback (dormant).

**Verified in CI** (API 35 emulator + desktop Chromium headless + Node peer): seat key
generation in IndexedDB, enrollment with two approvers and fingerprint match, arm, bind,
first decoded frame, 10 s video sample, canvas pixels non-uniform, input tap round trip
through the device accessibility tree, campaign hold/resume over P2P, end session with no
frames after, window expiry mid-stream (`window.closing` push, page says expired and
re-arm), diagnostics panel values, ledger hash chain and P2P checks, no leftover scrcpy
`app_process`, arm code redaction, relay regression stages (informational job).

**Verified by a human:** none recorded yet. The Chrome-for-Android checklist
(`KNOWN_LIMITS.md` section 6) and the real-network rehearsal (`RUNBOOK.md` section 10) are
written for a human; a real mobile-data/Wi-Fi session, real `wss://` signalling, and
Chrome for Android have not been tried.

**Not verified at all:** real network / NAT / mobile data / TURN-relayed path, Chrome for
Android, MediaProjection fallback (dormant, consent flow not wired), production
signalling service, audio / clipboard / pinch / long press (not built), per-ABI split APK
(measured only), and behaviour after phone reboot beyond app-private file persistence.

### Final CI run (v1.0.0 gate)

Final CI run **52097501439** (commit `a739d61`, run conclusion success): `build` success,
`p2p-control` success, `v1-gate` success; the informational relay regression job also
succeeded. `v1-gate` printed:

```
RESULT: V1.0 GATE enroll=ok seat_fp=4e83ad5c arm=ok bind_ms=454 first_frame_ms=947 frames_10s=99 tap_round_trip_ms=110 end=ok ledger_chain_ok=1 leftover_processes=0 canvas_non_uniform=1 window_closing_push_ms=697 diag_path=DIRECT diag_pair=prflx diag_rtt_ms=1 arm_window_left_s=132 budget_mb_per_hour=31.5 hours_in_20gb=634.9
```

Same run: bind -> first frame 947 ms, 10 s sample 99 frames / 69,961 bit/s / 0 dropped, tap
round trip 110 ms, `window.closing` push 697 ms, expiry page state `window_expired`, 171
frames at close, 0 frames after close, ledger 37 rows with chain OK, 0 arm codes across
artifacts, no leftover `app_process`, diagnostics `DIRECT` / `prflx` / 1 ms / arm window
left 132 s, 31.5 MB/hour and 634.9 hours in 20 GB.

### Final compliance read: D1..D103

Status values: **Done** (implemented and exercised where CI or unit tests can), **Done
(not exercised)** (implemented, compiles or schema-only; see list below), **Contract**
(contract or schema rule kept; not all of it built), **Recorded** (decision recorded in
its attachment; no standalone repo change), **Superseded** (replaced by a later decision).

| Decision | Subject | Status | Evidence |
| --- | --- | --- | --- |
| D1 | Early brief decision (attachment01; no standalone repo line) | Recorded | `contracts/README.md` Scope; attachment01 |
| D2 | Session indicator at the initiator; `os_indicator` for fallback | Done | Scope; overlay indicator; `KNOWN_LIMITS.md` §6 |
| D3 | Early brief decision (attachment01; no standalone repo line) | Recorded | attachment01 |
| D4 | Every observing operation is a session | Done | Scope; P2P window/session rows |
| D5 | Early brief decision (attachment01; no standalone repo line) | Recorded | attachment01 |
| D6 | `fixture_fidelity` default watermarked; fixture session types | Contract | `schemas/session.schema.json` |
| D7 | Launch-fired fixtures are sessions | Contract | `schemas/session.schema.json` |
| D8 | Destructive actions need two approvals | Done | D66 approval flow; `emulator-relay.sh` |
| D9 | Early brief decision (no standalone repo line) | Recorded | attachment01 |
| D10 | Media write/delete retired in v1 (see D17) | Superseded | Open points (D17) |
| D11 | `operator_seats` separate registry; seat is not a target | Done | Seat store; D87 |
| D12 | MediaProjection fallback only per `fallback_mode`, `os_indicator: true` | Done (not exercised) | Scope; `MediaProjectionVideoSource` dormant (D100) |
| D13 | Release: two approvals -> 6-digit one-time code on harness | Done | D68; `emulator-relay.sh` |
| D14 | Early brief decision (no standalone repo line) | Recorded | attachment01 |
| D15 | Input via Accessibility node action or UID-2000 `input tap` | Done | `InputExecutor`; relay CI; P2P input CI |
| D16 | `indicator_location` single-valued; status labels are not indicators | Done | Scope; P2P indicator |
| D17 | Retire media write/delete in v1 | Done | Open points (D17) |
| D18 | Every session and audit row carries `campaign_id` | Done | `audit.schema.json`; ledger CI checks |
| D19 | `fixture_fidelity` valid only for fixture types | Contract | `schemas/session.schema.json` |
| D20 | Contract baseline (see D20b-D20d) | Done | `contracts/README.md` |
| D20b | Relay signs envelopes; harness verifies pinned relay key | Done | Signing section; `EnvelopeCommands` |
| D20c | Append-only audit ledger with SHA-256 hash chain | Done | Hash chain section; `verify_ledger.py` CI |
| D20d | Ingest validation; `validation_rejected` | Done | Ingest validation section; relay |
| D21 | One ADB entry (harness); ws-scrcpy-web reduced profile | Done | Platform decisions; Slice 9 patch |
| D22 | Block rules (§0 addition verbatim) | Done | §0 addition; D71 guards |
| D23 | Credential hygiene; Keystore-sealed container; backup rules | Done | Platform decisions; manifest tests |
| D24 | No persistent open ADB port (session/window only) | Done | §12 addition; D32 pin/unpin |
| D25 | UID-2000 helper: binder-only, audited, idle exit | Contract | Helper auditing section |
| D26 | Terms: "console" retired; controller = operator app | Done | Terms; `web/` |
| D27 | ws-scrcpy-web deployment HTTPS/CSP/login | Done | Slice 9; `emulator-relay.sh` |
| D28 | `options_hash` rule | Done | `options_hash` section; D55 hash vector |
| D29 | Block audit rows | Done | §0 addition; D71 ledger checks |
| D30 | `options_hash` events + helper auditing details | Done | `options_hash`; Helper auditing |
| D31 | Credential rows carry `credential_id` only | Contract | Credential audit fields |
| D32 | Lab network allow-list; 5555 pinned only on allow-listed SSID | Done | Lab network allow-list; D71 |
| D33 | Phase 0 checks (PHASE0-01..04) | Done | Phase 0 checks; `tools/ws-scrcpy-web/` |
| D34 | Foreground service types (`specialUse`, `mediaProjection`) | Done | Platform decisions; manifest tests |
| D35 | Toolchain pin (AGP 9.5.0, Gradle 9.6.0, JDK 17, SDK 37) | Done | Platform decisions; CI `build` job |
| D36 | `minSdk` 24; Conscrypt Android artifact | Done | Platform decisions; `app/build.gradle.kts` |
| D37 | Manifest hygiene (no `QUERY_ALL_PACKAGES`, backup excludes) | Done | Platform decisions; `ManifestAssertionsTest` |
| D38 | Early decision (attachment06; no standalone repo line) | Recorded | attachment06 |
| D39 | Root Gradle build (`settings.gradle.kts` at root) | Done | Root Gradle build; CI |
| D40 | Early decision (attachment06; no standalone repo line) | Recorded | attachment06 |
| D41 | Dependency verification on (pins in D41b) | Done | Dependency verification |
| D41b | SHA-256 pins in `gradle/verification-metadata.xml` | Done | Dependency verification; Slice 19 pins |
| D42 | Test ladder rungs 1a/1b/1c/2 | Done | Test ladder; CI jobs |
| D43 | Third-party actions pinned to full commit SHA | Done | Supply chain; workflow |
| D44 | CI traps (emulator-runner line-per-shell; Conscrypt test exclude) | Done | CI traps; `.github/scripts/` |
| D45 | Early decision (no standalone repo line) | Recorded | attachment document set |
| D46 | Pairing spike code and CI findings | Done (superseded by D49) | Pairing spike |
| D47 | Self-pairing hard rule (no Activity while pairing dialog open) | Done | Self-pairing findings; onboarding |
| D47b | Node-lookup rules from `pairing-ui-03-wireless.xml` | Done | Self-pairing findings |
| D47c | Paired name `ldah-admin@<asset>` from enrollment | Done | Pairing spike; onboarding CI |
| D48 | Gradle shell retry for transient Maven errors | Done | Hardening; CI `build` job |
| D49 | In-app onboarding; Accessibility service; CI onboarding script | Done | Onboarding; `emulator-onboarding.sh` |
| D50 | `onboarding_step` rows; ledger read; tag `v0.5-contracts` | Done | D50 cleanups; `verify_ledger.py --expect-onboarding` |
| D51 | Required Accessibility capability bits (hard list) | Done | D51; `accessibility_service.xml` |
| D52 | Guardrail core: enrollment, ledger, scope gate, off-device verify | Done | Slice 7; `ScopeGate`; ledger CI |
| D53 | Facts from D50/D52 CI runs | Done | D53 facts |
| D54 | Contract schemas draft 6 (envelope, seat, approval) | Done | Files; `contracts/schemas/` |
| D55 | Relay + signed channel + ADB tunnel (Slice 8) | Done | Slice 8; `emulator-relay.sh` |
| D56 | Ed25519Pure tightening, WS tests, second tunnel refused | Done | D56 section; relay tests |
| D57 | ws-scrcpy-web behind relay tunnel (Slice 9) | Done | Slice 9; `emulator-relay.sh` |
| D58 | scrcpy rows emitted from relay polling | Done | D58; relay CI |
| D59 | Operator command channel and input family (Slice 10) | Done | Slice 10; relay CI |
| D60 | Channel drop diagnostics; Kadb shell fallback | Done | D60; relay CI |
| D61 | Controller page v0, sessions, overlay touch (Slice 11) | Done | Slice 11; `controller.mjs` |
| D62 | Tunnel/device disconnect ends session | Done | D62; relay CI |
| D63 | Device state and app management (Slice 12) | Done | Slice 12; relay CI |
| D64 | Two small additions | Done | D64 section |
| D65 | Review notes | Done | D65 section |
| D66 | Seat registry, two-admin approval, `app.uninstall` (Slice 13) | Done | D66; relay CI |
| D67 | `--test-hooks` off by default | Done | D67; relay CLI |
| D68 | Release code + campaign lifecycle (Slice 14) | Done | D68; `emulator-relay.sh` |
| D69 | `campaign.ends_at` automatic end; 0 numeric release codes | Done | D69; relay CI |
| D70 | APK install/update + offline queue replay (Slice 15) | Done | D70; relay CI |
| D71 | Persistence and guards layer (Slice 16), tag `v0.13-contracts` | Done | D71; relay CI |
| D72 | Slice 17 P2P seam with D74-D82, tag `v0.14-contracts` | Done | Slice 17 section |
| D73 | Review note between Slice 17 and 18 (no standalone repo line) | Recorded | attachment20/21 |
| D74 | One `Transport` interface, relay + P2P | Done | D74; `Transport.kt` |
| D75 | Harness offerer; controller knocks; verified knock before SDP | Done | D75; `P2pSessionTest`; CI negatives |
| D76 | Signalling client (one WebSocket; config only; no provider) | Done | D76; `SignallingClient` |
| D77 | Session binding (fingerprints + nonce, Ed25519 both sides) | Done | D77; `P2pSessionTest`; CI |
| D78 | Framing v1 (now v0.16 ids; see D91) | Done | D78; `Framing.kt`; `TransportCoreTest` |
| D79 | Signalling is untrusted infrastructure | Done | D79; signal-stub leak check |
| D80 | Armed window (explicit arm, 5-minute clamp, indicator) | Done | D80; `ArmedWindowTest` |
| D81 | WebRTC dependency pinned, ABIs limited | Done | D81; `gradle/verification-metadata.xml` |
| D82 | CI acceptance `p2p-control` | Done | D82; CI run 52011376002 |
| D83 | Armed window ends with the session | Done | D83; CI window closed `session_ended` |
| D84 | Per-arm code (60 bits, single use, room v2, arm proof) | Done | D84; `ArmCodeTest`; CI |
| D85 | Failed knocks, arm consumption, knock flood cap 5 | Done | D85; peer negatives in CI |
| D86 | Normal path, developer-options gate, signalling URL validation | Done | D86; Settings; `p2p_ui.py` |
| D87 | Browser seat key, local seat enrollment, fingerprint | Done | D87; `console-run.mjs`; CI |
| D88 | Static console page, CSP `default-src 'self'` | Done | D88; `web/`; CI |
| D89 | `p2p-control` CI (Node peer negatives + headless Chromium) | Done | D89; CI run 52060311652 |
| D90 | Campaign hooks over P2P; srflx answer; per-ABI measured | Done | D90; CI campaign rows; `KNOWN_LIMITS.md` §2 |
| D91 | `VideoSource`, our format, framing v0.16 substream 1 | Done | D91; `VideoStreamTest`; CI video |
| D92 | Pinned scrcpy v5.2, Kadb launch, no adb forward, kill | Done | D92; `tools/scrcpy/`; leftover check 0 |
| D93 | Video lifecycle, audit rows, window expiry stops stream | Done | D93; CI expiry window; ledger |
| D94 | Budget caps, backpressure, stall, MB/hour report | Done | D94; CI 10 s sample; budget line |
| D95 | WebCodecs canvas, input mapping, stats, no-decoder message | Done | D95; CI canvas + input round trip |
| D96 | CI video evidence (bind -> frame, pixels, tap, stop, relay) | Done | D96; CI run 52072474709 |
| D97 | Seat fingerprint on both, `window.closing` push, campaign over P2P | Done | D97; CI push 383 ms; Chrome-for-Android checklist |
| D98 | Limits: no keyframe request, no audio/clipboard/pinch/long-press, no split | Done | D98; `KNOWN_LIMITS.md` §6 |
| D99 | Page diagnostics panel; RUNBOOK real-network rehearsal | Done | `web/` diagnostics panel; `RUNBOOK.md` §10; CI diagnostics line |
| D100 | Single compile-time capture selection, default scrcpy; unit test | Done | `CaptureSelection.kt`; `CaptureSelectionTest`; `KNOWN_LIMITS.md` §8 |
| D101 | `THREAT_MODEL.md`, `RUNBOOK.md`, `ROADMAP.md`, `KNOWN_LIMITS.md` final read | Done | Repository root documents |
| D102 | One blocking gate job; relay ANR retry; unambiguous informational job | Done | `v1-gate` job; `v1_gate.py`; `anr_dismiss.py`; workflow |
| D103 | Compliance read, tags `v1.0-contracts` / `v1.0.0`, release note | Done | This section; tags |

### Done but not exercised (explicit list)

- `MediaProjectionVideoSource` (D12/D100): compiles, never exercised on a device, consent
  flow not wired, selection fixed at `scrcpy` (unit-tested only).
- Real-network / NAT / mobile-data / `wss://` signalling / relayed (RELAYED) path: code
  present (diagnostics classifies `relay` as `RELAYED`), no TURN/STUN configured, not run
  in CI or by a human; rehearsal in `RUNBOOK.md` section 10.
- Chrome for Android: page targeted at it, CI runs desktop Chromium headless only;
  manual checklist in `KNOWN_LIMITS.md` section 6.
- Relay path family features (relay operator API, ws-scrcpy-web, persistence/guards, APK
  install, offline queue, campaign lifecycle) are exercised only by the informational
  `emulator-smoke` job, not by a blocking gate; the blocking gate covers the P2P operator
  story.
- `D25` UID-2000 binder helper and `D31` credential capture: contract/audit schema rules
  exist; the full helper and credential capture are not exercised in v1.0.0.
- `srflx` candidate pair: code path exists; with `iceServers: []` no STUN is configured,
  so only `host`/`prflx` occur in CI.

## Slice 22 (D104-D109): unattended operation — contract tag `v1.1-contracts`

This slice makes the harness a device an operator can leave alone: a provisioned unit
announces itself in a presence room at boot, the console lists the devices it sees and the
operator connects with a tap. There is no arm code on the device screen and nobody at the
device. The wire protocol inside a session (binding, framing, video, input, ledger rows) and
the attended mode are unchanged.

### D104 provisioning file (`assets/ldah_provisioning.json`)

- Fields: `signalling_url` (existing URL validation: `wss://host[:port][/path]`, or
  `ws://127.0.0.1` only), `inventory_id` (128-bit base32, 26 lowercase characters), `mode`
  (`"attended"` | `"unattended"`), optional `indicator` (`"on"` | `"off"`, default off, D108).
- Absent: today's behaviour exactly (manual settings, arm code, attended).
- Present: the settings screen shows those values read-only (`RESULT=provisioned mode=...
  inventory=... indicator=... (read-only)`); manual arming in mode unattended is refused
  (`LDAH_P2P_ARM_REFUSED reason=unattended_mode`) with a clear on-device message.
- Missing, malformed or invalid (including a URL that fails validation): fail closed. Manual
  arm is refused with `provisioning_invalid`; unattended mode is refused with the clear
  on-device message `RESULT=refused:<code> ...`; no presence socket is started.
- The file carries no secret that could run a console; `inventory_id` only names a room.
- CI generates the file at build time from Gradle properties
  (`-Pldah.provisioning.url=... -Pldah.provisioning.mode=unattended
  -Pldah.provisioning.indicator=off`; task `generateProvisioning` writes the asset into the
  debug APK with a random `inventory_id`). Without the property there is no asset. Production
  provisioning is produced by the operator's build step (see RUNBOOK.md §11).

### D105 presence (the doorbell)

- Presence room = `base32(HKDF-SHA256(inventory_id, "ldah/presence/v1", 16))` (lowercase
  base32, 26 characters, same room-id shape the signalling service uses).
  Test vector: inventory `000102030405060708090a0b0c0d0e0f` (id
  `aaaqeayeaudaocajbifqydiob4`) -> `5r7rph3q2juroempapg4htxl5i`.
- `device_id` = first 8 hex of `SHA-256(device public key)` where the device public key is
  the harness identity Ed25519 public key (`files/p2p/identity.json`). Nothing else about the
  device is sent: no name, no model, no numbers. Vector: RFC 8032 public key
  `d75a9801...f707511a` -> `21fe31df`.
- Frame `presence` (schema `contracts/schemas/presence.schema.json`):
  `{ device_id, state: "idle"|"busy", protocol: "ldah/presence/1", room, type: "presence" }`,
  canonical JSON. Sent on connect, every 30 s, and at once when the state changes (busy on an
  accepted knock, idle when the session/window ends).
- While a provisioned unit is in mode unattended it keeps ONE outbound WebSocket to the
  signalling service in its presence room and nothing else. Reconnect backoff is exponential
  1, 2, 4, ... 60 s, and it reconnects at once on a network change
  (`ConnectivityManager.registerDefaultNetworkCallback`). Started by the application process
  start (`HarnessApplication`), by the boot path (`ProvisioningBootReceiver`, BOOT_COMPLETED)
  and kept by the specialUse foreground service `PresenceService` with `START_STICKY`
  (process kill restarts it; force-stop does not). Stopped cleanly when unattended mode is
  off. No inbound port, ever.

### D106 auto-arm (knock in the presence room)

- The console sends `knock` in the presence room naming a `device_id`:
  `{ type: "knock", room: <presence room>, device_id, seat_id, window_min, nonce, sig }`.
  `sig` is Ed25519 by the enrolled seat key over
  `"ldah/p2p/1|knock/presence/v1|<presence_room>|<device_id>" || nonce` (16..64 bytes;
  the same 16-byte nonce the other peers use). `window_min` is clamped to [1, 30] (was a
  fixed 5 minutes in attended mode).
- The targeted harness answers only if: (a) the knock signature verifies against an active
  enrolled seat with that `seat_id`; (b) the DTLS fingerprint binding completes (D77) in the
  session room; (c) no session or armed window is active on it.
- In unattended mode NO arm code is displayed, generated, logged or required; the fingerprint
  binding is the whole proof. Attended mode keeps the arm code exactly as it is.
- Negative cases: an unenrolled or wrong-key knock is refused (`bye` reason
  `unknown_knocker` in the presence room) and audited (`p2p_handshake_rejected`); a knock
  for an unknown `device_id` is ignored with no reply; a knock while a session is active is
  refused (`bye` reason `session_active`) and audited.
- Session room v3 (one per device in the inventory):
  `base32(HKDF-SHA256(inventory_id || device_id, "ldah/p2p/room/v3", 16))`. Vector:
  inventory above + device `21fe31df` -> `2vbryrdsfhxuigthedkxw27tfm`. The attended room v2
  (`ldah/p2p/room/v2`, arm code + seat key) is unchanged.
- After a verified knock the harness opens its armed window with the console-supplied length
  (recorded in `p2p_arm_opened` and `session_armed`), joins the v3 room and sends the offer.
  The v3 offer carries `device_id` and NO `harness_proof`; the console checks
  `offer.device_id == SHA-256(harness_pub)[:8] == knocked device_id` before answering. The
  rest of the handshake (nonce TTL, answer signature, binding frame) is unchanged.
- On session end the harness closes the session room socket and the armed window, and
  returns to presence state `idle` WITHOUT dropping the presence connection; the next knock
  succeeds with no presence reconnect.

### D107 console roster

- The console page has a roster panel (`inventory_id`, window minutes 1..30, table of
  `device_id`, `state`, `last seen`), most recent first. Tap a row = connect (presence knock
  + v3 session, no arm code). The console reads nothing else from the device and shows
  nothing else.
- A device that stops announcing goes grey after 90 s and is removed after 15 min; it comes
  back on its own with no operator action (the next presence frame re-adds the row).
- Roster rules are pure functions in `web/console-core.js` (`rosterEntries`,
  `presenceRoom`, `sessionRoomV3`, `buildPresenceKnock`), cross-checked in
  `tools/p2p-console/core-check.mjs`.

### D108 indicator policy

- Attended mode: the overlay indicator is unchanged.
- Unattended mode: the overlay is NOT drawn (default). Rationale (in the code comment in
  `P2pRuntime`): a device running unattended has nobody at the screen, and an overlay that
  paints over whatever the bench is running disturbs the very fixture under test.
- `indicator=on` in the provisioning file keeps the overlay available in unattended mode;
  default off. The record is `session_armed` and `session_active` ledger rows (with the
  window length and `indicator: false`), the console's active-session banner (bound channel,
  window countdown) and the release-code path (unchanged).

### D109 evidence / contract changes

- Ledger event types added: `session_armed` (unattended, no arm code; `after_state.mode`,
  `window_ms`, `window_min`, `indicator`) and `session_active` (`after_state.mode`,
  `seat_id`, `window_remaining_ms`); `audit.schema.json` draft 17 adds both and requires
  transport `p2p`, `command_family: session`, `initiator`/`indicator_location: controller`,
  `after_state.mode: unattended`. The existing `p2p_arm_opened`, `p2p_arm_closed`,
  `p2p_handshake_rejected`, `p2p_session_established`, `command_received` /
  `command_finished` rows are unchanged.
- New schema `contracts/schemas/presence.schema.json` (presence / knock / bye frames).
- New blocking CI job `unattended-control` + `.github/scripts/emulator-unattended.sh` +
  `tools/p2p-peer/unattended.mjs` + `console-run.mjs --phase roster`: provisioned emulator
  and loopback stub; presence announced within 30 s of the app start; roster tap -> bind ->
  `state.get` with no arm code anywhere; active knock refused; idle within 5 s with the
  presence socket kept; second session with no presence reconnect; unenrolled knock refused
  and audited; unknown `device_id` ignored; process kill (not force-stop) -> presence back
  within 5 min; `ss -lntup` shows no listener owned by the harness; APK size delta against
  the attended build; ledger checked with `verify_ledger.py --expect-unattended`.
- Attended CI (`p2p-control`, `v1-gate`) and the relay workflow are unchanged.
- Tags: `v1.1-contracts` (contracts). The attended path, seats, approvals, release codes,
  block budget caps and the wire protocol inside a session did not change.
- Result: CI run 52139647112 on commit `2da43cca` (tag `v1.1-contracts`) is green:
  `build`, `p2p-control`, `unattended-control`, `v1-gate`. Acceptance numbers and the
  iteration list are in KNOWN_LIMITS.md §11.

| Decision | Status | Evidence |
| --- | --- | --- |
| D104 Provisioned unit | Done | `provisioning/Provisioning.kt`, `ProvisioningTest`; Gradle `generateProvisioning`; CI `unattended-control`; RUNBOOK §11 |
| D105 Presence | Done | `p2p/Presence.kt`, `PresenceClient.kt`, `PresenceRuntime.kt`, `PresenceService.kt`, `ProvisioningBootReceiver.kt`; `PresenceTest`; CI `unattended-control` |
| D106 Auto-arm | Done | `PresenceRuntime` presence-room knock; `P2pSession` pre-verified offer, room v3, no arm proof; `P2pTransport` unattended window 1..30 min; CI roster + negatives |
| D107 Console roster | Done | `web/index.html`, `web/console.js`, `web/console-core.js` (`rosterEntries`); `core-check.mjs`; CI `roster` phase |
| D108 Indicator policy | Done | no overlay by default in unattended (`LDAH_INDICATOR_SKIPPED`); `indicator=on` keeps it; `session_armed`/`session_active` rows; CI checks |
| D109 Evidence | Done | `emulator-unattended.sh`, `tools/p2p-peer/unattended.mjs`, `verify_ledger.py --expect-unattended`; results in KNOWN_LIMITS.md §10-11 |

## Slice 23 (D110–D117): operator-absent provisioning — contract tag `v1.2-contracts`

A provisioned unit in unattended mode finishes its own one-time enrolment when the device is
usable, with nobody at it, and the result survives Wi-Fi changes and a reboot. Attended
mode, the session protocol, seats, approvals and release codes do not change.

### D110 supervisor state

`onboarding/SupervisorState.kt` (`SupervisorState` `done|waiting|curtain|backoff`,
`SupervisorRecord`, `SupervisorStore`) and `onboarding/OnboardingSupervisor.kt`, hosted in
the presence service process (`p2p/PresenceService.kt`, also started from
`HarnessApplication` and `ProvisioningBootReceiver`). State file
`files/onboarding/state.json`: `state`, `failures`, `next_attempt_ms`, `attempts` (epoch ms,
last 32), `transport_decided`, `transport`, `transport_port`, `done_at_ms`,
`last_wait_reason`. Survives reboot. A state left `curtain` after a process kill is
recovered as an interrupted attempt (`LDAH_ONBOARD_RECOVERED`).

### D111 preconditions and triggers

`onboarding/OnboardingPreconditions.kt` (`probe`, `wifiConnected`) and
`SupervisorPolicy.preconditionFailure`: provisioned, unattended, Accessibility granted and
bound (`HarnessAccessibilityService.instance != null` and service listed in
`Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`), not DONE, no session (`P2pRuntime.state
== "off"`), no onboarding running (single-flight `attemptRunning`), Wi-Fi connected
(active network has `TRANSPORT_WIFI`), unlocked (`KeyguardManager.isKeyguardLocked` false),
screen on (`PowerManager.isInteractive`). The probe never wakes the device.

Triggers: process start (`HarnessApplication`), `BOOT_COMPLETED`
(`ProvisioningBootReceiver`), presence service start (`PresenceService.onCreate` /
`onStartCommand`), default network callback (`onAvailable` / `onCapabilitiesChanged` /
`onLost`), `ACTION_USER_PRESENT` receiver registered by the supervisor while the process is
alive, and the persisted 15 min periodic job (`onboarding/OnboardingJobService.kt`, job id
4231, `BIND_JOB_SERVICE`). `onboard_wait` (`reason`, `after_state.reason`, `after_state.
trigger`) is written once per state change (`last_wait_reason`); the same reason is not
written twice. Reasons: `not_provisioned`, `not_unattended`, `already_running`,
`session_active`, `accessibility_not_bound`, `no_wifi`, `device_locked`, `screen_off`.

### D112 setup curtain

`onboarding/SetupCurtain.kt`: full-screen `TYPE_APPLICATION_OVERLAY`, `FLAG_NOT_FOCUSABLE`,
touch-consuming (`setOnTouchListener { _, _ -> true }`), opaque; title
`R.string.sys_update_title` "System update", body `R.string.sys_update_body` "Installing
system update… Do not turn off your device", indeterminate `ProgressBar`
(`R.string.sys_update_progress`), one string resource each. No harness name, package name or
lab vocabulary. Not focusable so the Accessibility service keeps reading Settings. Raised
only when the walk starts, lowered by the supervisor right after the walk (success or
failure) and by a 120 s watchdog (`SupervisorPolicy.CURTAIN_MAX_MS`,
`LDAH_ONBOARD_CURTAIN_WATCHDOG`). Lives only in the process.

### D113 bounded walk

`onboarding/OnboardingController.kt` reused as one unit: optional progress overlay
(`overlay: OnboardingOverlay?`, null for the unattended walk), `WalkGuard` (`timeout` at
90 s, `device_locked`, `left_settings`, `session_active`), abort-aware `waitFor`, abort
checks before/after each step and inside step 6's wait loop. `verifiedPort` exposes the
port that passed the `id` check. Walk rows (`onboarding_step` x6, `pairing_attempted`,
`pairing_succeeded`, `shell_verified`) are written with `transport=p2p` in the unattended
walk (`PairingAudit(transport = Transport.P2P)`); attended keeps relay. Curtain and walk
lifetimes are one `runAttempt` block: `finally` lowers the curtain. Failure/lock/other app
-> curtain down, `onboard_attempt` failed, BACKOFF.

### D114 privilege durability

After the first shell (`OnboardingController.verifiedPort`): `SelfPairer.exec(port, "pm
grant <pkg> android.permission.WRITE_SECURE_SETTINGS")` (two tries), read back with
`checkSelfPermission`, audit `privilege_durability granted=true|false` (`after_state.
permission`). Never fails the enrolment (`grantWriteSecureSettings` returns the boolean
only). `persistence/AccessibilitySelfHeal.kt` (`isEnabled`, `writeEnabled`) is used by the
self-heal loop in the supervisor (`LDAH_SELF_HEAL_ACTIVATED reason=accessibility_disabled
source=unattended`, row `self_heal_activated` with `transport=p2p`) and by the existing
D71 path.

### D115 shell transport

`onboarding/ShellTransportNegotiator.kt` (both experiments, one decision),
`transport/ShellTransport.kt` (`ShellTransportSetting auto|wireless|fixed`,
`ShellTransportRuntime.activePort`, `probe`), `SelfPairer.verify(port)`, `SelfPairer.exec
(port, command)`, `SelfPairer.discoverWirelessPort()`.

- B: switch adbd to 5555 through the wireless-debugging ADB entry (`SWITCH_REQUESTS`,
  each command logged `LDAH_TRANSPORT_SWITCH`; recorded as `after_state.transport_request`;
  `already_listening` when the port already answers, then `setprop persist.adb.tcp.port
  5555`), reconnect `127.0.0.1:5555`, verify `id` = `uid=2000(shell)`, `svc wifi disable`,
  re-verify (`b_wifi_off`).
- A: keeper TLS connection opened before Wi-Fi off; after Wi-Fi off check the existing
  connection (`a_existing`) and a fresh connect to the same port (`a_fresh`).
- Wi-Fi restored through the fixed port (`wifi_restore_ok`). Choice: wireless only when
  both A checks survive (then the fixed port is reverted, `fixed_reverted`), else fixed.
  `wireless` setting skips the experiments; `fixed` falls back to wireless only if the
  switch fails. `auto` default (`HarnessSettings.shellTransport`, `shell_transport` in
  `files/settings/settings.json`, Settings field `shell_transport_input` |
  `shell_transport_save` | `shell_transport_result`).
- `ShellTransportRuntime.activePort` feeds `P2pTransport` (`RelayTunnel.devicePort`,
  `KadbShell`, `CaptureSelection`) for unattended; attended stays 5555. Probe on boot and
  network change: durable first, wireless discovery fallback (`LDAH_SHELL_TRANSPORT`).
  Trade-off in THREAT_MODEL §8.

### D116 retry and backoff

`SupervisorPolicy`: `ATTEMPT_SPACING_MS` 30 min, `MAX_ATTEMPTS_24H` 6,
`backoffMs` 1/2/4/8/16/30 min, `nextAllowedAtMs = max(last + 30 min, last + backoff)`
(the 30 min floor dominates the lower ladder steps; documented in KNOWN_LIMITS §12),
`attemptsInWindow` 24 h. `onboard_backoff` (`failures`, `window_h`, `consecutive_failures`)
when 6 attempts in 24 h are reached. Every attempt writes one `onboard_attempt` with
`after_state.start_reason`, `end_reason`, `curtain_ms`, `walk_ms`, `transport`
(`wireless|fixed|none`), `transport_port`, `privilege_durable`, `transport_setting`,
`transport_request`, `a_existing`, `a_fresh`, `b_fixed`, `b_wifi_off`, `wifi_restore_ok`,
`fixed_reverted`; status `success` only for `end_reason=done`. Preconditions are re-checked
immediately before the curtain (`OnboardingPreconditions.probe`); a failure there rolls the
attempt timestamp back, writes no `onboard_attempt`, and goes back to WAITING/BACKOFF with
`onboard_wait`.

### D117 evidence / contract changes

- Schema draft 18: event types `onboard_wait`, `onboard_attempt`, `onboard_backoff`,
  `privilege_durability`; all four require `transport=p2p` and `command_family=enrollment`;
  rules for wait reason, attempt `after_state` (start_reason, end_reason, curtain_ms,
  walk_ms, transport enum), backoff `failures >= 1`, privilege `granted` boolean.
- `verify_ledger.py --expect-onboard`: wait rows with reason (at least one
  locked/offline), exactly one successful `onboard_attempt` (`end_reason=done`, `walk_ms`
  positive and within the 90 s bound, `curtain_ms` within the 120 s cap, transport
  wireless|fixed, port 5555 for fixed), `privilege_durability` present, `onboard_backoff`
  counts valid, 6 successful `onboarding_step` rows plus `pairing_attempted`,
  `pairing_succeeded`, `shell_verified` with `transport=p2p`. Unattended script runs
  `--expect-unattended --expect-onboard`.
- `.github/scripts/emulator-unattended.sh`: locked + Wi-Fi up -> `onboard_wait`
  `device_locked|screen_off`; Wi-Fi off -> `onboard_wait reason=no_wifi`; `dumpsys window`
  has no "System update" window during the wait and no attempt started; unlock + Wi-Fi ->
  attempt, "System update" found in `dumpsys window` during the walk and gone after, walk
  completes, `LDAH_ONBOARD_DONE`; `dumpsys package` shows `WRITE_SECURE_SETTINGS
  granted=true`; `files/onboarding/state.json` is `done` with the transport; `ss -lntup`
  matches the choice (adbd `:5555` for fixed, no adbd `:5555` for wireless) and the harness
  still owns 0 listeners; a new `LDAH_SHELL_TRANSPORT ... ok=true` probe after `svc wifi
  disable` proves the shell answers; the existing settings/seat/roster/negatives/kill/ss/
  ledger phases follow after DONE; reboot check (`LDAH_ONBOARD_REBOOT_CHECK=1`): Wi-Fi off,
  reboot, wait `sys.boot_completed`, re-add `adb reverse`, wait for an `ok=true` shell probe
  without Wi-Fi, assert 0 new `onboard_attempt` lines, artifacts `unattended-onboard-
  state.json`, `-onboard-timings.txt`, `-curtain-dumps.txt`, `-wait-dumps.txt`, `-curtain-
  after-dumps.txt`, `-ss-fixed.txt`, `-boot-logcat.txt`.
- No change to the wire protocol, attended mode, seats, approvals, release codes, or the
  `v1-gate`/`p2p-control` jobs.
- Tags: `v1.2-contracts` (contracts). Audit schema draft 18.
- Result: CI run 52222936672 on commit `9168fd7` (tag `v1.2-contracts`) is green:
  `build`, `p2p-control`, `unattended-control` (RESULT: UNATTENDED OK), `v1-gate`.
  Acceptance numbers and the iteration list are in KNOWN_LIMITS.md §13.

| Decision | Status | Evidence |
| --- | --- | --- |
| D110 Supervisor state | Done | `onboarding/SupervisorState.kt`, `OnboardingSupervisor.kt`, `SupervisorTest`; `state.json` checked in CI `unattended-control` |
| D111 Preconditions and triggers | Done | `OnboardingPreconditions.kt`, `SupervisorState.kt` (`SupervisorPolicy`), `OnboardingJobService.kt`, `PresenceService.kt`, `HarnessApplication.kt`, `ProvisioningBootReceiver.kt`, `HarnessAccessibilityService.kt`; `SupervisorTest`; CI wait phases, `onboard_wait` rows |
| D112 Setup curtain | Done | `onboarding/SetupCurtain.kt`, `res/values/strings.xml`; CI `dumpsys window` "System update" during and after |
| D113 Bounded walk | Done | `OnboardingController.kt` (`WalkGuard`, nullable overlay, `verifiedPort`), `WalkGuard.kt`; CI walk completes, `onboarding_step` x6, `pairing_succeeded`, `shell_verified` |
| D114 Privilege durability | Done | `OnboardingSupervisor.grantWriteSecureSettings`, `AccessibilitySelfHeal.kt`, `RelayAudit.privilegeDurability`; CI `privilege_durability granted=true`, `dumpsys package` readback, `LDAH_SELF_HEAL_*` |
| D115 Shell transport | Done | `ShellTransportNegotiator.kt`, `transport/ShellTransport.kt`, `SelfPairer.verify/exec/discoverWirelessPort`, `HarnessSettings.kt`, `SettingsActivity.kt`, `P2pTransport.kt`, `ShellTransportTest`; CI `ss -lntup` + shell survival after `svc wifi disable` + reboot probe; THREAT_MODEL §8 |
| D116 Retry and backoff | Done | `SupervisorPolicy` (`nextAllowedAtMs`, `afterFailure`, `attemptsInWindow`), `onboard_attempt`/`onboard_backoff`; `SupervisorTest`; CI ledger `--expect-onboard` |
| D117 Evidence | Done | `emulator-unattended.sh`, `verify_ledger.py --expect-onboard`, `audit.schema.json` draft 18; results in KNOWN_LIMITS §13 |

## Slice 24 (D118–D125): shell truth after reboot + peer hand-off

**Contract additions (draft 19).**
- `contracts/schemas/audit.schema.json` draft 19 adds five event types, all requiring
  `transport = p2p` and `command_family = enrollment`:
  - `adb_enabled` — after_state `adb_enabled` (boolean), `source` (`grant` | `boot`);
  - `shell_unavailable` — reason (for example `reboot_no_wifi`, `reboot_restore_failed`);
  - `handoff_offered` — after_state `file`, `label`, `sha256` (64-hex), `bytes`,
    `type = application/vnd.android.package-archive`;
  - `handoff_shared` — after_state `chooser_result` (`ok` | `cancelled` | `launch_failed`),
    `file`;
  - `handoff_prompted` — after_state `count` (1..3), `window_days = 7`, `max_shows = 3`,
    `trigger`.
- Provisioning file (D124): two optional validated strings, `handoff_label` (1–64 chars
  `[A-Za-z0-9][A-Za-z0-9._-]*`, default `dev.ldah.harness`) and `invite_text` (1–500
  printable chars, default message). Invalid values fail closed with
  `handoff_label_invalid` / `invite_text_invalid`. No other provisioning field changes.
- `onboard_attempt.after_state` (successful fixed attempt) now also carries
  `already_listening_5555`, `service_adb_tcp_port_before`, `service_adb_tcp_port_after`
  (`empty` when the property is unset), `service_adb_tcp_port_spare`,
  `service_adb_tcp_port_final`, `spare_port = 5557`, `spare_verified`, `back_on_fixed`, and
  `transport_request = tcpip:5555`.
- `verify_ledger.py --expect-onboard` additionally checks: `adb_enabled` true with source;
  `shell_unavailable` reason when present; `handoff_offered` + `handoff_shared` (offered
  before shared) + `handoff_prompted` (7-day window, max 3); and for the successful fixed
  attempt the D119 switch proof (`spare_port=5557`, `spare_verified=true`,
  `back_on_fixed=true`, `already_listening_5555` boolean, `service_adb_tcp_port_*` strings).
- `state.json` gains optional `restore_pending: true` (D120) while a post-boot restore waits
  for Wi-Fi. No wire-protocol, session, attended, seat, approval or release-code change.

**Code.**
- `app/.../onboarding/ShellTransportNegotiator.kt`: real `tcpip:5555` switch over the
  wireless-debugging entry, before/after `service.adb.tcp.port` and already-listening
  report, spare-port proof (5557 → uid 2000 → back to 5555), re-armed Wireless debugging
  for experiment A; `TransportReport` carries the new evidence.
- `app/.../pairing/SelfPairer.kt`: `serviceRequest(port, dest)` / `tcpip(port,
  requestPort)` (ADB service request via `Kadb.open`), `prop(port, name)`.
- `app/.../transport/ShellTransport.kt`: `ensureAdbEnabled` (D118), `setAdbWifiEnabled` /
  `forceAdbWifiEnabled`, `onBoot` (D120 probe + restore), `maybeRestoreAfterBoot`,
  `SPARE_PROOF_PORT = 5557`.
- `app/.../onboarding/OnboardingSupervisor.kt`: calls `ensureAdbEnabled` after the grant;
  DONE triggers use `onBoot` on `boot_completed` and `probe` + pending restore otherwise.
- `app/.../onboarding/SupervisorState.kt`: `restorePending` (`restore_pending`).
- `app/.../handoff/`: `HandoffExporter.kt` (self-export to `files/handoff/<label>.apk`
  through FileProvider authority `dev.ldah.harness.handoff`), `HandoffShare.kt`
  (ACTION_SEND, `application/vnd.android.package-archive`, EXTRA_STREAM + read grant,
  EXTRA_TEXT, subject), `HandoffPrompt.kt` + `HandoffDismissReceiver` (notification after
  the first successful session on a provisioned enrolled unit, 7-day window, max 3,
  dismissible; no invitation without valid provisioning).
- `app/.../provisioning/Provisioning.kt`: `handoffLabel`, `inviteText` + validation.
- `app/.../settings/SettingsActivity.kt`: "Hand off to another device" card (paragraph,
  button, `handoff_result`; `handoff_offered` / `handoff_shared` audit rows; placed after
  the transport section, before the armed window, so the existing scroll-to-seats layout
  of the attended P2P screen is unchanged) and the D125
  first-run card (`first_run_card`, `first_run_open_accessibility`, `first_run_waiting`;
  disappears when `HarnessAccessibilityService` binds; provisioned installs only).
- `app/.../relay/RelayAudit.kt`: `adbEnabled`, `shellUnavailable`, `handoffOffered`,
  `handoffShared`, `handoffPrompted`.
- `app/.../transport/P2pTransport.kt`: triggers `HandoffPrompt.maybePrompt` on the first
  session bound.
- `app/src/main/AndroidManifest.xml`, `app/src/main/res/xml/file_paths.xml`: FileProvider
  (non-exported, `grantUriPermissions="true"`) + `HandoffDismissReceiver` (non-exported).
  `androidx.core:core:1.7.0` is declared on the app classpath for FileProvider (already in
  the dependency graph).
- Tests: `ProvisioningTest` (hand-off defaults/valid/invalid), `HandoffTest.kt`
  (`HandoffIntentTest` share intent type/extras via Robolectric, `HandoffPromptPolicyTest`
  7-day window / max 3 / dismissal), `ShellTransportTest` (spare port, report evidence,
  `restore_pending` round trip), `ManifestAssertionsTest` (provider + dismiss receiver).
- CI `.github/scripts/emulator-unattended.sh`: D125 first-run card before the negative
  phases (card shown, button opens Accessibility settings, card gone when bound); D119
  asserts `LDAH_TRANSPORT_BEFORE` / `SWITCH request=tcpip:5555` / `AFTER` / proof
  `spare_port=5557 spare_verified=true back_on_fixed=true` and `LDAH_ADB_ENABLED
  adb_enabled=true`; D121/D122 export + share chooser + return + `apksigner verify` +
  sha256 equals installed `base.apk` + `adb install -r`; D123 `handoff_prompted` once after
  the first session; D120 reboot with the persisted durable endpoint set to a closed spare
  port (5557): no Wi-Fi → `shell_unavailable reason=reboot_no_wifi`; Wi-Fi up → boot restore
  via TLS + `tcpip:5555`, time recorded, 0 new attempts, final ledger re-verified. New
  artifacts: `unattended-first-run-logcat.txt`, `unattended-handoff.txt` (+ `.install`),
  `unattended-boot-shell.txt`, `unattended-boot-ss.txt`.
- Tags: `v1.3-contracts` (contracts). Audit schema draft 19.
- Result: CI run 52237039830 on `8ca0a71` is green (build, p2p-control, unattended-control,
  v1-gate; relay regression run 52237039858 green). Unattended evidence: D125 card shown →
  button → Accessibility bound → card gone (`first_run_card_gone_after_bind=1`); D119
  `already_listening_5555=true service_adb_tcp_port=empty -> 5555`, `request=tcpip:5555
  reply=restarting in TCP mode port: 5555`, proof `spare_port=5557 spare_verified=true
  back_on_fixed=true`; D121/D122 exported `dev.ldah.harness.apk` 36 764 453 B sha256
  `980ddffd...d1b37e3` equals installed `base.apk` and built APK, `apksigner verify` OK,
  `adb install -r` OK; D123 `handoff_prompted` x1; D120 reboot with durable 5557: Wi-Fi
  off → `shell_unavailable reason=reboot_no_wifi`, Wi-Fi on → `LDAH_BOOT_SHELL mode=wifi
  ok=true port=5555 restore_ms=40316`, boot-complete to restore 22 658 ms, 0 new attempts,
  state back to 5555; ledger 45 → 47 rows, chain OK, `verify_ledger
  --expect-unattended --expect-onboard` passes before and after reboot; `RESULT: 0 arm
  codes across artifacts`; APK delta +246 B. Full numbers in KNOWN_LIMITS §14.

| Decision | Status | Evidence |
| --- | --- | --- |
| D118 ADB_ENABLED durability | Done | `ShellTransportRuntime.ensureAdbEnabled`, `OnboardingSupervisor`, `ShellTransportRuntime.onBoot`, `RelayAudit.adbEnabled`; CI `LDAH_ADB_ENABLED` + ledger `adb_enabled` |
| D119 Real TCP switch + spare-port proof | Done | `SelfPairer.serviceRequest/tcpip`, `ShellTransportNegotiator`; CI proof line `spare_port=5557 spare_verified=true back_on_fixed=true`, `service.adb.tcp.port` before/after |
| D120 Post-boot restore path | Done | `ShellTransportRuntime.onBoot/maybeRestoreAfterBoot/restoreViaWifi`, `SupervisorState.restorePending`; CI reboot phases + `shell_unavailable` row |
| D121 Self-export | Done | `handoff/HandoffExporter.kt`, FileProvider `dev.ldah.harness.handoff`, `res/xml/file_paths.xml`; CI sha256 + `apksigner verify` + `adb install -r` |
| D122 Hand-off action | Done | `SettingsActivity` hand-off card, `HandoffShare`, `RelayAudit.handoffOffered/handoffShared`; `HandoffIntentTest`; CI chooser return |
| D123 Hand-off invitation | Done | `HandoffPrompt`, `HandoffPromptPolicy`, `HandoffDismissReceiver`; `HandoffPromptPolicyTest`; CI `handoff_prompted` once |
| D124 Provisioning additions | Done | `Provisioning.kt` `handoff_label` / `invite_text` + validation; `ProvisioningTest` |
| D125 Receiver first-run card | Done | `SettingsActivity` first-run card; CI card shown → button → bound → card gone |
| D126 Evidence | Done | schema draft 19, `verify_ledger.py --expect-onboard`, CI script; `KNOWN_LIMITS.md` §14 |

## Slice 25 (D126–D132): live transport (hosted relay, ICE from provisioning, hosted console)

**Contract additions (draft 20).**
- `contracts/schemas/audit.schema.json` draft 20 adds one event type: `ice_config_applied`
  (transport `p2p`, command_family `session`, after_state `entries` integer 1..8 and `turn`
  boolean, no other keys — credentials are never stored or logged; written once per armed
  window when the peer connection is configured). Event type added to the schema enum.
- Provisioning file (D127): optional `ice_servers`, array 1..8 of
  `{urls, username?, credential?}`; `urls` is a string or array (up to 8) using the
  `stun`, `stuns`, `turn`, `turns` schemes; `username`/`credential` are strings up to 512
  printable characters; unknown keys fail closed. Absent means one public STUN entry
  (`stun:stun.cloudflare.com:3478`). Invalid values fail closed with `ice_servers_invalid`.
  No other provisioning field changes (D124 fields stay as in draft 19).
- `verify_ledger.py --expect-onboard` additionally requires at least one
  `ice_config_applied` row (transport p2p, family session, entries 1..8, boolean turn, no
  extra keys such as credentials). CI unattended script asserts the log line
  `LDAH_ICE_CONFIG entries=1 turn=false` (provisioning without `ice_servers`) and the
  matching ledger row with `turn=false` and no username/credential.
- No wire-protocol change: the hosted relay forwards the same six frame kinds as the CI
  stub. No change to binding, framing, video, input, roster, ledger semantics, attended
  mode, seats, approvals or release codes. The blocking relay workflow and `v1-gate` are
  unchanged.

**Code.**
- `tools/signal-relay/worker.js`: Worker + Durable Object `SignalRoom` per room. Wire
  protocol identical to `tools/signal-stub/server.mjs`; WebSocket Hibernation API only
  (`ctx.acceptWebSocket` / `getWebSockets`, no timers, no `setInterval`); no message
  persistence (only the presence-room boolean); no auth beyond the room id. Caps: 256
  peers/room (257th upgrade HTTP 503 `room_full`), 64 KiB/message (oversize not forwarded,
  sender closed 1009), 60 messages/10 s per connection (over cap closed 1008). Unknown
  kind, bad JSON, binary frame or room mismatch: dropped, not forwarded. Presence rooms
  broadcast; session rooms pair two peers and send `bye harness_left`/`peer_left` on close
  (presence rooms send no auto bye). Optional `ASSETS` binding serves `web/` on the same
  origin. Logs: message kinds, connection labels, 8-char room prefixes only.
- `tools/signal-relay/wrangler.toml`: Worker name, `[assets]` (`../../web`), Durable Object
  binding `SIGNAL_ROOM` -> `SignalRoom`, SQLite-backed migration (`new_sqlite_classes`).
- `tools/signal-relay/README.md`: dashboard-only deploy steps (no terminal), neutral
  workers.dev subdomain choice, edge-case table, free-plan arithmetic (D130), local test
  command.
- `tools/signal-relay/test/worker.test.mjs`: 10 unit tests with a fake Durable Object
  context and fake sockets: broadcast, pairing, 256/257 cap, size cap (1009), rate cap
  (1008), unknown/bad/binary/room-mismatch drops, close `bye` behaviour, Worker routing.
- `tools/live-check/live-check.mjs` + `package.json`/`package-lock.json` (pinned
  `@roamhq/wrtc` 0.10.0, already used by `tools/p2p-peer`): two real WebRTC peers through
  the relay (presence, signed presence knock, offer, signed answer with candidates,
  binding, data-channel ping/pong), prints `connect_ms`, `round_trip_ms`, `pair_types`,
  optional `selected_pair_type`, one `RESULT: LIVE PASS|FAIL` line. Default ICE = one
  public STUN; `--ice-json` / `LDAH_ICE_SERVERS` sets a custom list. No secrets logged.
- `app/.../provisioning/Provisioning.kt`: `ProvisioningIceServer`, `iceServers`,
  `DEFAULT_ICE_URL = stun:stun.cloudflare.com:3478`, `defaultIceServers()`,
  `parseIceServers` validation (`ice_servers_invalid`).
- `app/.../p2p/P2pRuntime.kt`: attended `arm()` applies provisioning ICE or the default
  STUN. `app/.../p2p/PresenceRuntime.kt`: unattended knock carries the provisioned ICE
  list. `app/.../transport/P2pTransport.kt`: `audit.iceConfigApplied(entries, turn)` and
  `LDAH_ICE_CONFIG entries=N turn=bool` once per armed window; credentials never logged.
- `app/.../relay/RelayAudit.kt`: `iceConfigApplied(entries, turn)` -> `ice_config_applied`
  (family `session`, transport `p2p`, after_state entries/turn).
- `app/build.gradle.kts`: optional `-Pldah.provisioning.ice_servers=<raw JSON array>` is
  embedded as `ice_servers` in the generated provisioning asset (absent = field omitted).
- `web/console-core.js`: `DEFAULT_ICE_SERVERS`, `parseIceServers` (default public STUN;
  array 1..8; schemes; secrets kept in memory for the peer connection; invalid fails
  closed). `web/console.js`: **ICE servers** input in the Connect panel (saved in this
  browser only), applied to `new RTCPeerConnection({ iceServers })`, state hook `ice`
  exposes `entries`/`turn`/`default`/`source` only, audit line
  `answer.sent ice_servers=N turn=bool`. `web/index.html`: input `data-testid=ice-servers`.
- `tools/p2p-console/core-check.mjs`: ICE parse vectors (default, custom STUN+TURN with
  credentials, invalid inputs).
- `.github/workflows/live-transport.yml`: workflow `live-transport`; job `not-configured`
  prints one skip line when repository variable `LDAH_RELAY_URL` is unset; job
  `live-transport` runs `tools/live-check/live-check.mjs --relay-url $LDAH_RELAY_URL`
  when it is set (optional variable `LDAH_ICE_SERVERS`). No emulator, no APK build.
- `.github/scripts/emulator-p2p.sh`: D127 ICE policy check replaces the old empty-ICE
  scan: the only allowed ICE URL in sources or APK is `stun:stun.cloudflare.com:3478`;
  any turn/turns URL or other STUN host fails; default STUN must be present in the APK.
- `.github/scripts/emulator-unattended.sh`: D127 evidence: logcat
  `LDAH_ICE_CONFIG entries=1 turn=false`, ledger `ice_config_applied` with `turn=false`
  and no credential/username key; new result line `slice25`.
- Tests added: `ProvisioningTest` (default STUN, valid STUN+TURN parse, 11 invalid cases),
  `core-check.mjs` ICE vectors.
- RUNBOOK §11 (ice_servers field) and §14 (relay deploy + console hosting + live check),
  THREAT_MODEL §2 note and §10 (operator-owned relay, public provisioning), KNOWN_LIMITS
  §15–§16, tools/signal-relay/README.md.
- Tags: `v1.4-contracts` (contracts). Audit schema draft 20.
- D132 CI result: app build run 52279188722 on code commit 5729cc6 (tag `v1.4-contracts`) green (`build`, `p2p-control`, `unattended-control`, `v1-gate`); relay regression run 52279188861 green; `live-transport` run 52257570426 green with clean skip (`LDAH_RELAY_URL` unset: `RESULT: LIVE SKIPPED reason=repository variable LDAH_RELAY_URL is not set`); worker unit tests local 10/10 pass; default ICE in CI `LDAH_ICE_CONFIG entries=1 turn=false` x2, 2 `ice_config_applied` rows `entries=1 turn=false`, 3 rows in `p2p-control` ledger; `default_stun_in_apk=1`, `ice_url_in_apk=0`, `provider_in_repo=0`; APK attended 36,764,207 bytes, unattended 36,764,455 bytes (+248). Numbers and iteration history in KNOWN_LIMITS §16.

| Decision | Status | Evidence |
| --- | --- | --- |
| D126 Hosted relay | Done | `tools/signal-relay/` (worker, wrangler.toml, README, 10 unit tests); caps 256/64 KiB/60 per 10 s |
| D127 ICE from provisioning | Done | `Provisioning.kt` `ice_servers`; `P2pRuntime`/`PresenceRuntime`; `web/console-core.js` + console field; `ice_config_applied`; `ProvisioningTest`, `core-check` |
| D128 Console hosting documented | Done | RUNBOOK §14; same-origin CSP rule; no secrets in `web/` |
| D129 Live check job | Done | `.github/workflows/live-transport.yml`, `tools/live-check/live-check.mjs`; local loopback run in KNOWN_LIMITS §16 |
| D130 Free-plan arithmetic | Done | `tools/signal-relay/README.md` (144 billed/device/day at 30 s -> ~690 devices; 60 s doubles) |
| D131 Public provisioning | Done | THREAT_MODEL §10; neutral string rule; follow-up noted only |
| D132 Evidence | Done | schema draft 20, `verify_ledger.py`, `emulator-p2p.sh`/`emulator-unattended.sh`; KNOWN_LIMITS §15–§16 |

## CI traps (D44)

Three runner facts learned on the way to the green CI gate:

- `android-actions/setup-android@v3` fails on cmdline-tools 16: it runs `sdkmanager tools`, and the `tools` package no longer exists. The workflow does not use it. It calls the runner image's preinstalled `sdkmanager` directly (`$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager`, with a `find` fallback) and installs `platforms;android-37.0`, `build-tools;36.0.0`, and `platform-tools`.
- `reactivecircus/android-emulator-runner@v2` runs each line of an inline `script` in its own shell (`/usr/bin/sh -c`). Variables and `cd` from one line do not reach the next. All emulator steps live in committed script files under `.github/scripts/` and are invoked in one line.
- Robolectric 4.18.1 uses its own JVM Conscrypt (`conscrypt-openjdk-uber`). `org.conscrypt:conscrypt-android` (kept for pairing, D36) has no desktop native library and fails JVM tests with `UnsatisfiedLinkError: no conscrypt_jni`. It is excluded from `*UnitTestRuntimeClasspath` and `*UnitTestCompileClasspath` in `app/build.gradle.kts`, never from the app classpath.

## Supply chain (D43)

- Every third-party GitHub action in the workflow is pinned to a full commit SHA, with the release tag in a comment. The reason: a tag is a moving pointer; a commit SHA is immutable. Artifact checksums are already pinned in `gradle/verification-metadata.xml` (D41b), and the workflow uses the same rule, so a changed action cannot run without a deliberate update in review.
- `android-actions/setup-android@v3` is not used. It fails on cmdline-tools 16 because it runs `sdkmanager tools`, which no longer exists. The workflow installs the needed SDK packages with the preinstalled `sdkmanager` from the runner image's Android SDK.

## Open points

- D71: the persistence layer lives on the harness in `app/src/main/kotlin/dev/ldah/harness/persistence/` (`PersistenceConfig`, `GuardPolicy`, `BlockBudget`, `KeepAlivePolicy`, `PersistenceRuntime`, `KeepAliveController`, `PersistenceController) and `session/KeepAliveService`. `persistence.disarm` goes through the D66 approval store, which now keeps `command_family` and `params` for the approved command; approval requests stay in relay memory as before. Disarm is persisted (`files/persistence/state.json`, `disarmed: true`) and survives restarts until the device data is cleared or the harness is reinstalled.
- Offline rows: the phone writes local audit rows while offline. The server assigns `seq`, `prev_hash`, and `this_hash` at ingest. A provisional local row shape is not yet defined.
- A malformed message may arrive without a valid `campaign_id` or `device_id`. `device_id` may be null in a `validation_rejected` row, but `campaign_id` is required. The server needs a sentinel campaign id for such rows.
- D56 C: the relay currently trusts the device's own enrollment claim. `asset_tag`, `device_class` and `campaign_id` come from the device's local validated enrollment record and are only format-checked at `register`; the relay must become authoritative later (a relay-side enrollment registry that binds the channel identity and these fields to a recorded enrollment, rejecting a device that claims values it does not own). Until then the relay log and tunnel rows are only as trustworthy as the device.
- D57/D58/D61: `scrcpy_server_started` / `scrcpy_server_stopped` (D21) are not emitted by the harness on the API 35 emulator: the app uid sees only its own processes (`hidepid`). The in-app `ScrcpyServerWatcher` code stays, covered by `ScrcpyServerWatcherTest`; the rows are now emitted from the controller side: the relay polls the bundled adb every 750 ms during a session, logs relay rows and sends signed `scrcpy.server.started` / `scrcpy.server.stopped` envelopes. Sample and poll counts are in `LDAH_SCRCPY_POLL` / `LDAH_SCRCPY_POLL_SUMMARY`.
- D61: an input command sent while no session is open still carries a fresh relay-generated `session_id` per command; inside a controller session it carries the session id. Multi-pointer gestures (pinch), text input, long-press / key input and the full controller app are not in slice 11. The relay-side scrcpy observation is a 750 ms `adb` poll on the bundled adb server (`--adb-bin`, `--adb-server-port`); it assumes that adb server has the tunnel serial `127.0.0.1:<tunnel_port>` connected (in CI the script runs `adb connect` before opening the session). Production needs a relay-owned adb server and connection per tunnel.
- D62: closed. A tunnel or device disconnect now sends the harness a signed `session.end` (`device_disconnected`), and a lost relay channel makes the harness write `session_ended` itself. `session_timeout` is still in the reason allowlist but nothing sends it yet.
- D65/D63: `app.list` `label` is the package name unless the build prints an `Application Label:` line, and the controller shows the package name. A real label needs package visibility (`QUERY_ALL_PACKAGES`), which we chose not to request (D37); this is accepted, not an open refinement. `app.action` / `perm.action` cover force-stop, clear-data, enable, disable, grant and revoke only. D66 adds `app.uninstall` behind the two-approval gate; factory reset, disarm, revoke WRITE_SECURE_SETTINGS and forget ADB pairing are on the D8 destructive list and are wired to the same gate when added.
- D66: closed the D61 static-token point. Per-seat tokens (`--seats`, seat file with `token_sha256` only) replace `--operator-token`; any active seat may use device/command/session endpoints and only `role: approver` seats decide approvals. The token is kept in the controller `sessionStorage` as before. Seat enrolment is still relay-side only (CLI); seat_enrolled / seat_revoked audit rows are not written by the CLI yet (the seat file is the registry of record). The approval request store is in relay memory: a relay restart forgets pending requests (nothing is sent for them, so a new request is needed). `GET /v1/approvals` and the decisions endpoint require only an active seat; the requester's own seat is refused by the approval logic. Approval records are written to the relay log rows (`approval_granted`/`approval_denied`) and the relay response, not yet to a separate approval store file. The controller Pending approvals screen shows Approve/Deny to any signed-in seat; a non-approver seat gets `403 approver_role_required` from the relay.
- D57/D61: `frame-ancestors` in CI is the relay origin (`https://127.0.0.1:8443`) passed by `--wssw-origin`; a deployment with a separate controller origin must set the ws-scrcpy config accordingly. The patch also accepts the frame-ancestor origin in the ws-scrcpy origin guard.
- D65/D60/D62: the earlier one-off channel drop is not reproducible in the cached state; the keep-alive / foreground-service slice makes it moot. The D62 45 s background run went cached (`rssProcState=20`) with `disconnect_count 0 -> 0`; see `artifacts/relay-background.txt`.
- D61: overlay mapping constants (`TOOLBAR_PX = 59.44`, video right-aligned, centered vertically) mirror the ws-scrcpy-web v0.5.13 embed layout; a ws-scrcpy-web update requires re-checking them. The overlay does not handle pinch, multi-finger or long-press.
- D54: the command envelope, seat registry and approval schemas are written in draft 6 (`command-envelope.schema.json`, `seat.schema.json`, `approval.schema.json`). `enrollment.schema.json` is a first minimal record: `enrollment_id`, `device_id`, `device_class`, `campaign_id`, `lab_networks`, `enrolled_at` (plus optional `asset_tag`). More enrollment fields follow when the enrollment command family is specified.
- Audit rows have no `session_type` field. The rule "fixture sessions must not carry `credential_id`" is enforced on the session row and checked by the server through `session_id`.
- D13 changes the §0 release path from an admin release token to an operator-app-requested 6-digit one-time code entered in the harness Settings screen. The §0 and §5 wording must be updated to match.
- D17 retires media write/delete in v1. The old D10 sentence that points media writes and deletes to §9.2 must be struck.
- C5 item 4 and C6: the release-code path must stay reachable in every state. C5 item 1 says the device admin is existing. The uninstall block and the Accessibility uninstall block need to be listed under the disarm and release paths too.
