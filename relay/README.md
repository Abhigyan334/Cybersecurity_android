# relay

LDAH relay (D55 Slice 8, D58, D59 Slice 10, D60/D61 Slice 11, D62/D63 Slice 12, D66 Slice 13, D67/D68 Slice 14, D69/D70 Slice 15, D71 Slice 16). Node + TypeScript, zero runtime dependencies. Not part of the Android build.

- `src/main.ts`: wss server, device registration (optional `display: {w, h}`), signed
  commands (Ed25519), one local TCP tunnel listener per registered device
  (`127.0.0.1:<ephemeral>`), tunnel byte pipe, relay tunnel log (`adb_tunnel_opened` /
  `adb_tunnel_closed`), registry map that keeps offline devices (`online: false`,
  `last_seen`) for the controller device list.
  - Operator API on the same HTTPS server: `POST /v1/devices/{device_id}/commands`
    (`Authorization: Bearer <seat token>`, body `{"family":"input","action":"tap|swipe|key","args":{...}}`; D66: the static `--operator-token` is gone, every request authenticates a seat from `--seats <file>`).
    signs an `input.*` envelope, pushes it down the device channel and waits for the
    harness result. Inside an open session the command carries the session id.
  - Controller API: `GET /v1/devices`; `POST /v1/devices/{id}/sessions` signs
    `session.start` (`command_family: session`, params `{}`), returns
    `{session_id, device_id, asset_tag, display, tunnel_endpoint, ws_scrcpy_url}` or
    `403 session_denied` / `409 device_not_registered` / `tunnel_not_open` /
    `session_already_open`; `DELETE /v1/devices/{id}/sessions/{session_id}` signs
    `session.end` (`{"reason":"controller_closed"}`), `404 session_not_found`, `502` when
    the device result is not ok.
  -     Controller page at `GET /`, `/controller.js`, `/controller.css` (no auth; seat token box,
    token in `sessionStorage`): device list, Tools panel (D63: state block, searchable app
    list with Force stop / Clear data / Enable / Disable / Grant CAMERA / Revoke CAMERA and
    D66 Uninstall; last command result), Pending approvals screen (D66: list from
    `GET /v1/approvals`, Approve / Deny per pending request -> `POST /v1/approvals/{id}/decisions`),
    session chip (device, elapsed, End session, last result),
    ws-scrcpy embed iframe, touch overlay (tap < 8 px move, else swipe).
    CSP `frame-src` allows the `--wssw-origin` origin; `frame-ancestors 'none'`.
  - Relay-side scrcpy observation: while a session is open, polls the bundled adb
    (`--adb-bin`, `ANDROID_ADB_SERVER_PORT=<--adb-server-port>`) with
    `adb -s 127.0.0.1:<tunnel_port> shell ps -A -o USER,PID,NAME,ARGS` every 750 ms;
    on transitions writes relay-log rows and sends signed `scrcpy.server.started` /
    `scrcpy.server.stopped` envelopes (`command_family: screen`, session id = controller
    session, options_hash from the observed argv).
  - Heartbeat timeout loop checks only online channels; offline registry records stay in
    the list without timing out.
- `src/commands.ts`: operator request validation (`validateOperatorCommand`: families `input`, `state`, `app`, `perm` -> `input.*`, `state.get`, `app.list`, `app.action`, `perm.action`, and D66 `app.uninstall` -> plan `{command: app.uninstall, wireFamily: app_management, destructive: uninstall_enrolled_app}`; wire families `input_automation`, `state_inventory`, `app_management`) and the D28 options hash. Package and permission names must be dotted identifiers; unsafe names are rejected with 400 `invalid_request`. `command_result.data` carries the D63 payload (state fields, app list); the HTTP response includes `data`.
  - D62: when the device channel or tunnel is gone during an open session the relay signs `session.end` with reason `device_disconnected` so the harness writes `session_ended` (`RELAY_SESSION_DISCONNECT_END`).
- `src/seats.ts` (D66 A): seat registry file `{seats: [...]}` with `token_sha256` only (never the token). Token format `<token_id>.<secret>`. CLI: `node dist/seats.js --seats seats.json create --name <name> --operator-id <id> --role operator|approver`, `revoke --seat-id <id>`, `list`. The relay reloads the file when its mtime changes, so revocation is immediate.
- `src/approvals.ts` (D66 B): approval requests for D8 destructive actions (`app.uninstall` -> `uninstall_enrolled_app`), two distinct approver seats required, requester self-approval forbidden, 15 min TTL. Approval endpoints: `GET /v1/approvals`, `POST /v1/approvals/{id}/decisions {decision: granted|denied, note?}`. `POST .../commands` with `app/uninstall` returns `202 {status: pending, approval_id, required_approvals: 2, ...}` and sends nothing to the device; the second grant pushes the signed `app.uninstall` with two `approval_refs`. CI-only `--test-hooks` adds `POST /v1/devices/{id}/_test/unapproved-uninstall {package}` (no `approval_refs`) for the harness negative check. **D67:** `--test-hooks` is a plain boolean flag, off by default; without it no `/v1/devices/{id}/_test/*` route exists (`404 not_found` before auth, log `RELAY_TEST_HOOKS_BLOCKED`), startup logs `RELAY_READY ... test_hooks=off`, and with the flag `RELAY_TEST_HOOKS_ENABLED` / `test_hooks=on`.
- **D68 A campaign lifecycle:** `--campaign-ends-at <ISO-8601>` sets the relay-time campaign deadline (sent as `campaign_ends_at` in `registered`, then signed `campaign.ended` at the deadline with relay-log row `campaign_ended` and `RELAY_CAMPAIGN_ENDED`). `POST /v1/devices/{id}/campaign/hold` and `.../resume` (operator role only, `403 operator_role_required` for approver seats, no approvals) sign `campaign.hold` / `campaign.resume` (`command_family: campaign`), close the relay session on hold, and log `RELAY_CAMPAIGN_HELD` / `RELAY_CAMPAIGN_RESUMED`.
- **D68 B release flow:** `POST /v1/devices/{id}/release` opens an approval request with action `release_requested` (`202` pending, same D66 two-approver flow; also on the controller Release card). On the second approval the relay issues a 6-digit one-time code (`src/release.ts`, valid 10 min) and a challenge id; `code_hash = SHA-256(<challenge_id>:<code>)`. The code goes to the approvers only: in the second approver's response (`release_code`, `release_code_expires_at`, `challenge_id`) and in `GET /v1/approvals` only for approver seats that are not the requester. The relay sends the signed `release.challenge` (`command_family: campaign`, params `{challenge_id, code_hash, expires_at, approval_id}`, envelope `approval_refs` = the two approval record ids); the plaintext code never goes to the device and is never logged. Log lines `RELAY_RELEASE_REQUESTED`, `RELAY_RELEASE_CHALLENGE_SENT`, `RELAY_RELEASE_CODE_ISSUED`; relay-log row `release_requested` with the two approval refs.
- **D70 A APK install/update:** `POST /v1/devices/{id}/apk` (raw APK body, operator role only, `--apk-max-bytes` default 64 MiB, stores the bytes at `<--apk-dir>/<apk_id>.apk`, returns `201 {apk_id, device_id, sha256, size, uploaded_at}`, relay-log row `apk_uploaded`, line `RELAY_APK_UPLOADED`). `GET /v1/apk/{apk_id}?token=<one-time token>` serves the APK over HTTPS (before seat auth, timing-safe token compare, `404` on bad id/token, token never logged, line `RELAY_APK_DOWNLOADED`). `POST .../commands` with `{"family":"app","action":"install","args":{"apk_id","package"}}` (operator role, no approval: not on the D8 destructive list) signs `app.install` (`command_family: app_management`, params `{apk_id, package, sha256, size, url}` with the download URL, D28 options hash over those params; no APK bytes on the command channel) and waits up to `--install-timeout-ms` (default 90000; a self-update restarts the harness). Flags `--public-url` (base of the download URL), `--apk-dir`, `--apk-max-bytes`. CI-only hook (with `--test-hooks`): `POST /v1/devices/{id}/_test/install-sha-mismatch {apk_id, package}` signs `app.install` with a wrong `sha256` (real URL/size) to exercise the harness `install_sha_mismatch` rejection. Controller: `#apkFile`, `#apkPackage`, `#installBtn` upload then install and poll `GET /v1/commands/{id}`.
- **D70 B offline queue:** `src/queue.ts` (`CommandQueue`, one FIFO per device, TTL `--queue-ttl-ms` default 300000). A command for a registered device whose channel is offline (or whose queue is not empty / flushing) is queued and answered `202 {status: "queued", queued: true, command_id, device_id, command, queue_position, queued_at, expires_at}`; unknown devices stay `409 device_not_registered`; destructive actions are not queued. `GET /v1/commands/{command_id}` returns the status record (`queued -> delivered -> ok|failed|denied`, or `expired` with `queue_ttl_expired`). On reconnect the relay replays the queue in FIFO order (`RELAY_QUEUE_REPLAY device_id=... pending=N`, `RELAY_COMMAND_DELIVERED ... queued=true`, `RELAY_OPERATOR_RESULT ... queued=true`); a 1000 ms timer expires entries past the TTL (`RELAY_COMMAND_EXPIRED ... reason=ttl_expired`, relay-log row `command_expired`), and expired entries are never delivered. Relay-log rows: `apk_uploaded`, `command_queued`, `command_delivered`, `command_expired`; lines: `RELAY_APK_UPLOADED`, `RELAY_APK_DOWNLOADED`, `RELAY_APK_DOWNLOAD_REJECTED`, `RELAY_APK_UPLOAD_REJECTED`, `RELAY_COMMAND_QUEUED`, `RELAY_COMMAND_DELIVERED`, `RELAY_COMMAND_EXPIRED`, `RELAY_QUEUE_REPLAY`.
- **D71 persistence layer commands:** `{"family":"persistence","action":"privileges|keepalive|guard|admin_off|disarm","args":{...}}` -> `persistence.privileges` / `persistence.keepalive` / `persistence.admin_off` (harness deactivates its own device admin) / `persistence.guard` (`{budget_ms, max_blocks?}`, budget_ms 500..600000, max_blocks 1..20) / `persistence.disarm` (D8 destructive: approval action `disarm_persistence`, two distinct approver seats, signed with two `approval_refs`, params `{}`), all `command_family: persistence`; `{"family":"app","action":"display_mode","args":{"mode":"visible|hidden"}}` -> `app.display_mode` (`command_family: app_management`, operator role, no approval). Approval requests now store `command_family` and `params` (`src/approvals.ts`) so the approved command is rebuilt from them (`DESTRUCTIVE_APPROVAL_ACTIONS["persistence.disarm"] = "disarm_persistence"`).
- `src/scrcpy.ts`: `ps` parsing for scrcpy-server, scrcpy and session options hashes,
  display validation, scrcpy params.
- `src/ws.ts`: minimal RFC 6455 server connection.
- `src/protocol.ts`: RFC 8785 envelope, signature, `options_hash` for tunnel events.
- `src/jcs.ts`: RFC 8785 canonical JSON.
- `web/`: controller page v0 (`index.html`, `controller.js`, `controller.css`).

Run:

    npm ci
    npm run build
    openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
      -keyout key.pem -out cert.pem -days 2 -subj "/CN=ldah-relay-ci" \
      -addext "subjectAltName=IP:10.0.2.2,IP:127.0.0.1,DNS:localhost"
    node dist/seats.js --seats seats.json create --name "Requester A" --operator-id op-a --role operator
    node dist/seats.js --seats seats.json create --name "Approver B" --operator-id op-b --role approver
    node dist/main.js --port 8443 --cert cert.pem --key key.pem --log relay-log.jsonl \
      --seats seats.json --wssw-origin https://127.0.0.1:8444 \
      --adb-bin <path-to-adb> --adb-server-port 5038

    # optional CI-only test hook: add --test-hooks (off by default; /_test/ routes do not exist without it)
    # optional relay-time campaign deadline: add --campaign-ends-at 2026-12-26T12:00:00Z
    # optional D70: add --public-url https://10.0.2.2:8443 --apk-dir apks --install-timeout-ms 90000 --queue-ttl-ms 300000

The relay prints `RELAY_SPKI_PIN`, `RELAY_PUBKEY`, `RELAY_READY`, `RELAY_DEVICE_REGISTERED`,
`RELAY_TUNNEL_PORT`, `RELAY_TUNNEL_OPENED`, `RELAY_TUNNEL_CLOSED`, `RELAY_OPERATOR_COMMAND`,
`RELAY_OPERATOR_RESULT`, `RELAY_SESSION_STARTED`, `RELAY_SESSION_ENDED`,
`RELAY_SESSION_DISCONNECT_END`,
`RELAY_SCRCPY_POLL_START`, `RELAY_SCRCPY_SERVER_STARTED`, `RELAY_SCRCPY_SERVER_STOPPED`,
`RELAY_SCRCPY_POLL_STOP`, `RELAY_SEATS_LOADED`, `RELAY_SEAT_AUTH_REJECTED`,
`RELAY_APPROVAL_REQUESTED`, `RELAY_APPROVAL_GRANTED`, `RELAY_APPROVAL_DENIED`,
`RELAY_APPROVAL_DECISION_REJECTED`, `RELAY_APPROVED_COMMAND_SENT`,
`RELAY_APPROVED_COMMAND_RESULT`, `RELAY_TEST_UNAPPROVED_UNINSTALL`, `RELAY_TEST_HOOKS_ENABLED`,
`RELAY_TEST_HOOKS_BLOCKED`, `RELAY_CAMPAIGN_HELD`, `RELAY_CAMPAIGN_RESUMED`,
`RELAY_CAMPAIGN_ENDED`, `RELAY_CAMPAIGN_DEADLINE`, `RELAY_RELEASE_REQUESTED`,
`RELAY_RELEASE_CODE_ISSUED`, `RELAY_RELEASE_CHALLENGE_SENT`, `RELAY_APK_UPLOADED`, `RELAY_APK_UPLOAD_REJECTED`,
`RELAY_APK_DOWNLOADED`, `RELAY_APK_DOWNLOAD_REJECTED`, `RELAY_APK_NOT_FOUND`, `RELAY_COMMAND_QUEUED`,
`RELAY_COMMAND_DELIVERED`, `RELAY_COMMAND_EXPIRED`, `RELAY_QUEUE_REPLAY`, `RELAY_TEST_INSTALL_SHA_MISMATCH`.
Auth uses per-seat tokens from the seat file (D66 A). See `contracts/README.md`
(Slice 8 to Slice 15) for the wire protocol, the approval flow, the release flow, APK install and the offline queue.

CI result (run 51913996358): `state.get` / `app.list` / `app.action` / `perm.action`
returned their `data` payloads, the Tools panel showed the state block and 243 apps with
the search filter, and a dropped tunnel produced `RELAY_SESSION_DISCONNECT_END` +
`RELAY_SESSION_ENDED ... reason=device_disconnected`.

D66 CI result (run 51919133543): three seats from `artifacts/seats.json` (hashes only);
the Tools panel Uninstall button posted `app.uninstall` -> `202` pending approval
`8d6daf23-31d6-4c26-a39f-030008a72c41` and the Pending approvals screen listed it; seat A
self-approval `403 self_approval_forbidden`; seat B `200` pending (1 of 2); seat C `200`
granted with `command_status: ok`, two distinct `approval_refs`, and `com.android.camera2`
gone from `pm list packages` (restored afterwards); revoked seat token `401`; the
`--test-hooks` unapproved uninstall returned `denied approval_required`; the ledger verified
`approval_requested` -> two `approval_granted` -> `command_received`/`command_finished`
`app.uninstall` with `destructive_action: uninstall_enrolled_app` and the
`approval_required` `command_rejected` row.

D67/D68 CI result (run 51932378682, commit c8bf5f5; both jobs success, 0 FAIL/WARN lines):
the relay started with `--test-hooks` (`RELAY_READY ... test_hooks=on`) and the relay without
it (local smoke) returns `404` for `_test/` routes and logs `test_hooks=off`. Controller
Release card -> `202` pending release approval `bf3c661b-...`; hold -> `200 campaign_state=hold`
with `RELAY_CAMPAIGN_HELD` and relay/harness session end reason `campaign_held`; tunnel
connect during hold denied `campaign_held`; resume -> `200 active` and a new session started.
Release: seat B `200` pending (no code), seat C `200` granted with a 6-digit code and
`challenge_id e367c277-...` (10 min expiry); operator approvals view has no code, approver
view has it; the release code was redacted from `release-approval-c.json` and
`approvals-approver-view.json` (`release code redacted from artifacts`); the harness log shows
`LDAH_RELEASE_CHALLENGE ... approval_refs=2`; wrong code typed on the harness Settings screen
-> `RESULT=wrong code (attempt 1); still enrolled`, `LDAH_RELEASE_CODE_REJECTED reason=wrong_code`;
correct code -> `RESULT=released`, `LDAH_RELEASE_COMPLETED`, enrollment record deleted
(`UNENROLLED`), accessibility service disabled, post-release `state.get` denied
`campaign_released`; ledger verified `release_requested -> release_code_entered wrong_code ->
release_code_entered success -> campaign_ended reason=release enrollment_removed=true ->
command_rejected campaign_released` and `hold_campaign -> session_ended -> resume_campaign ->
session_started` (73 rows, chain OK).

D69/D70 CI result (run 51937295820, commit 831a8c3; both jobs success, 0 FAIL/WARN lines):
the debug APK was uploaded (`apk_id 4873160d-c4c1-4b7c-b168-30fe3771a735`, `sha256 97991d85...`,
`size 14683014`, equal to the local sha256); `app.install` for `dev.ldah.harness` returned
`200 ok` with `package`, `version 0.1.0-skeleton`, `sha256`, `apk_id` and `recovered: true`
(the base APK update killed the harness, the restarted process reconciled the pending marker
and replayed the result); `dumpsys package dev.ldah.harness` `lastUpdateTime` went from
`10:57:14` to `11:01:20`. `_test/install-sha-mismatch` returned `failed install_sha_mismatch`
with `actual_sha256` different from the signed `sha256`; the ledger verified the
`install_sha_mismatch` row. Offline queue: after `am force-stop`, `state.get` returned
`202 queued` (`command_id a90f85dc-...`, `queue_position 1`, `expires_at` 5 min later),
`GET /v1/commands/{id}` showed `queued`, and after the harness restarted the relay logged
`RELAY_QUEUE_REPLAY pending=1`, `RELAY_COMMAND_DELIVERED ... queued=true`,
`RELAY_OPERATOR_RESULT ... status=ok ... queued=true`; status became `ok` with
`delivered_at`/`completed_at`, and `relay-log.jsonl` had the `command_queued` and
`command_delivered` rows. D69: the second relay run with
`--campaign-ends-at 2020-01-01T00:00:00.000Z` logged `RELAY_CAMPAIGN_ENDED ... reason=campaign_ends_at`
and `RELAY_TUNNEL_DENIED ... error_code=campaign_ended`, `state.get` was denied
`campaign_ended`, the enrollment record stayed, `ends-log.jsonl` had the
`campaign_ended` row with `reason: campaign_ends_at`, and the ledger passed
`--expect-campaign-end`. `RESULT: 0 numeric release codes across artifacts (D68/D69 acceptance)`.

D71 CI result (run 51953546681, commit 89eb74b; both jobs success, 0 FAIL/WARN lines): the relay validated and signed `persistence.privileges`, `persistence.keepalive`, `persistence.guard` (20000 ms / 3 blocks and 20000 ms / 1 block), `persistence.admin_off` (not used in CI), `app.display_mode` hidden and visible, and the D8 destructive `persistence.disarm` (approval action `disarm_persistence`; seat B grant left the request `pending`, seat C grant returned `200`, `status: granted`, `command_status: ok`, two distinct `approval_refs`, `data.enrollment_kept: true`). D70's queued `state.get` replay passed again. Artifacts: `relay-tunnel` (`d71-privileges.json`, `d71-keepalive.json`, `d71-guard-config.json`, `d71-display-hidden.json`, `d71-display-visible.json`, `d71-disarm-request.json`, `d71-disarm-approval-b.json`, `d71-disarm-approval-c.json`, `d71-admin-*.txt/.xml`, `d71-state.txt`, `d71-ledger-check.txt`).

## Slice 17 (D72, D74, D76, D79): transport field and P2P on the wire

- Every command envelope the relay signs now carries `transport: "relay"` in the signed
  body (`relay/src/protocol.ts` `buildEnvelope`). The relay rejects an inbound envelope
  whose `transport` is not `relay` or is missing. No other relay behaviour changed; the
  relay is not part of the P2P data path.
- P2P signalling is not served by the relay. `tools/signal-stub/server.mjs` is a test-only
  loopback stub (one WebSocket per peer, room = 26-char base32 id, frames knock / offer /
  answer / candidate / bye only, no persistence, logs message kinds only, optional bearer
  token, sends `bye {"reason":"harness_left"}` when the other side leaves). It has zero npm
  dependencies, so it does not reuse the `ws` dependency used by the relay tests.
- `tools/p2p-peer/peer.mjs` (`@roamhq/wrtc` 0.10.0, BSD-2-Clause) is the controller side
  of the `p2p-control` CI job: knock, verify the harness binding, one `state.get`, one
  denied `app.uninstall`, close, wait for `bye harness_left`.
- The signalling endpoint URL and token are runtime configuration of the harness
  (`files/p2p/config.json`, debug builds only). The repo, the relay and the APK contain no
  provider URL, key or token.
