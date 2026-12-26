# relay

LDAH relay (D55 Slice 8, D58, D59 Slice 10, D60/D61 Slice 11, D62/D63 Slice 12, D66 Slice 13, D67/D68 Slice 14). Node + TypeScript, zero runtime dependencies. Not part of the Android build.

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
`RELAY_RELEASE_CODE_ISSUED`, `RELAY_RELEASE_CHALLENGE_SENT`.
Auth uses per-seat tokens from the seat file (D66 A). See `contracts/README.md`
(Slice 8 to Slice 14) for the wire protocol, the approval flow and the release flow.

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


