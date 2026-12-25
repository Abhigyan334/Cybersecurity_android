# Contracts

Shared schemas for the harness (`app/`), the operator app (`controller/`), and the server (`relay/`).

Slice 1a revises the two schemas from slice 1. Draft 3 adds the C1-C7 and R1-R3 items from attachment01 and attachment02. Draft 4 adds D21-D29 from attachment 03. Draft 4 (baseline tag `v0.4-contracts`) adds D28-D33 from attachment04. D34-D37 (attachment05) are build fixes for the `app/` skeleton. D39-D41 (attachment06) move the Gradle build to the repo root, add dependency verification, and add the slice 4 audit ledger (pure Kotlin in `app/`). D49/D50 (attachment09, attachment10) add the `onboarding_step` audit event type, `step` and `step_name` fields, `asset_tag` in the enrollment record, and the `audit_chain_broken` event type; draft 5 is tagged `v0.5-contracts`. D52 (attachment10, slice 7) adds the guardrail core in `app/`: enrollment, persistent ledger verify, scope gate and dispatcher stub. No `controller/` or `relay/` code exists yet.

Terms (D26): "console" is retired. Controller = operator app. Relay = server. This rename applies to all text. JSON field names and enum values from draft 3 are unchanged.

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

## Signing and verification (D20b)

- The server (relay) is the only command signer.
- The operator app authenticates to the server with its seat token and client certificate.
- The server signs the command envelope.
- The harness verifies the envelope against the pinned server key.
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
  | `seat_registry`, `campaign`, `session`, `persistence`, `recovery`, `approval`, `validation`, `helper` | deny | deny | deny |

  With a broken ledger chain every family except `enrollment` is denied with `error_code: "ledger_chain_broken"`; a class denial uses `error_code: "scope_denied"`. Unit test `ScopeGateTest` covers every cell (3 classes x 18 families).
- D. Dispatcher stub (`dev.ldah.harness.commands.CommandDispatcher`): the single entry point `dispatch(family, action, args, commandId)`. It consults `ScopeGate`, writes one ledger row (`event_type: "command"`, `command_family` = family wire name, `result.status` = `denied` or `failed`, `result.error_code` = `scope_denied` / `ledger_chain_broken` / `not_implemented`, `options_hash` per D28) and returns a `DispatchResult`. No real commands exist yet: an allowed call is audited and returns `not_implemented`. Arguments are hashed, never stored.
- Acceptance tests: `ScopeGateTest` (gate matrix), `EnrollmentTest` (record validation and safe default), `LocalAuditLogTest` (file persistence across reload, chain verify, tamper detection, `audit_chain_broken` event), `CommandDispatcherTest` (denied row, allowed stub row, broken-chain denial, options hash), plus the existing `AuditChainTest` / `AuditLedgerTest`.

## CI traps (D44)

Three runner facts learned on the way to the green CI gate:

- `android-actions/setup-android@v3` fails on cmdline-tools 16: it runs `sdkmanager tools`, and the `tools` package no longer exists. The workflow does not use it. It calls the runner image's preinstalled `sdkmanager` directly (`$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager`, with a `find` fallback) and installs `platforms;android-37.0`, `build-tools;36.0.0`, and `platform-tools`.
- `reactivecircus/android-emulator-runner@v2` runs each line of an inline `script` in its own shell (`/usr/bin/sh -c`). Variables and `cd` from one line do not reach the next. All emulator steps live in committed script files under `.github/scripts/` and are invoked in one line.
- Robolectric 4.18.1 uses its own JVM Conscrypt (`conscrypt-openjdk-uber`). `org.conscrypt:conscrypt-android` (kept for pairing, D36) has no desktop native library and fails JVM tests with `UnsatisfiedLinkError: no conscrypt_jni`. It is excluded from `*UnitTestRuntimeClasspath` and `*UnitTestCompileClasspath` in `app/build.gradle.kts`, never from the app classpath.

## Supply chain (D43)

- Every third-party GitHub action in the workflow is pinned to a full commit SHA, with the release tag in a comment. The reason: a tag is a moving pointer; a commit SHA is immutable. Artifact checksums are already pinned in `gradle/verification-metadata.xml` (D41b), and the workflow uses the same rule, so a changed action cannot run without a deliberate update in review.
- `android-actions/setup-android@v3` is not used. It fails on cmdline-tools 16 because it runs `sdkmanager tools`, which no longer exists. The workflow installs the needed SDK packages with the preinstalled `sdkmanager` from the runner image's Android SDK.

## Open points

- Offline rows: the phone writes local audit rows while offline. The server assigns `seq`, `prev_hash`, and `this_hash` at ingest. A provisional local row shape is not yet defined.
- A malformed message may arrive without a valid `campaign_id` or `device_id`. `device_id` may be null in a `validation_rejected` row, but `campaign_id` is required. The server needs a sentinel campaign id for such rows.
- The command envelope, seat registry, and approval schemas are not written yet. `enrollment.schema.json` is a first minimal record: `enrollment_id`, `device_id`, `device_class`, `campaign_id`, `lab_networks`, `enrolled_at`. More enrollment fields follow when the enrollment command family is specified.
- Audit rows have no `session_type` field. The rule "fixture sessions must not carry `credential_id`" is enforced on the session row and checked by the server through `session_id`.
- D13 changes the §0 release path from an admin release token to an operator-app-requested 6-digit one-time code entered in the harness Settings screen. The §0 and §5 wording must be updated to match.
- D17 retires media write/delete in v1. The old D10 sentence that points media writes and deletes to §9.2 must be struck.
- C5 item 4 and C6: the release-code path must stay reachable in every state. C5 item 1 says the device admin is existing. The uninstall block and the Accessibility uninstall block need to be listed under the disarm and release paths too.
