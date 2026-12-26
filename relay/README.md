# relay

LDAH relay (D55 Slice 8, D58, D59 Slice 10, D60/D61 Slice 11, D62/D63 Slice 12). Node + TypeScript, zero runtime dependencies. Not part of the Android build.

- `src/main.ts`: wss server, device registration (optional `display: {w, h}`), signed
  commands (Ed25519), one local TCP tunnel listener per registered device
  (`127.0.0.1:<ephemeral>`), tunnel byte pipe, relay tunnel log (`adb_tunnel_opened` /
  `adb_tunnel_closed`), registry map that keeps offline devices (`online: false`,
  `last_seen`) for the controller device list.
  - Operator API on the same HTTPS server: `POST /v1/devices/{device_id}/commands`
    (`Authorization: Bearer <operator token>`, body `{"family":"input","action":"tap|swipe|key","args":{...}}`)
    signs an `input.*` envelope, pushes it down the device channel and waits for the
    harness result. Inside an open session the command carries the session id.
  - Controller API: `GET /v1/devices`; `POST /v1/devices/{id}/sessions` signs
    `session.start` (`command_family: session`, params `{}`), returns
    `{session_id, device_id, asset_tag, display, tunnel_endpoint, ws_scrcpy_url}` or
    `403 session_denied` / `409 device_not_registered` / `tunnel_not_open` /
    `session_already_open`; `DELETE /v1/devices/{id}/sessions/{session_id}` signs
    `session.end` (`{"reason":"controller_closed"}`), `404 session_not_found`, `502` when
    the device result is not ok.
  -     Controller page at `GET /`, `/controller.js`, `/controller.css` (no auth; token box,
    token in `sessionStorage`): device list, Tools panel (D63: state block, searchable app
    list with Force stop / Clear data / Enable / Disable / Grant CAMERA / Revoke CAMERA,
    last command result), session chip (device, elapsed, End session, last result),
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
- `src/commands.ts`: operator request validation (`validateOperatorCommand`: families `input`, `state`, `app`, `perm` -> `input.*`, `state.get`, `app.list`, `app.action`, `perm.action`; wire families `input_automation`, `state_inventory`, `app_management`) and the D28 options hash. Package and permission names must be dotted identifiers; unsafe names are rejected with 400 `invalid_request`. `command_result.data` carries the D63 payload (state fields, app list); the HTTP response includes `data`.
  - D62: when the device channel or tunnel is gone during an open session the relay signs `session.end` with reason `device_disconnected` so the harness writes `session_ended` (`RELAY_SESSION_DISCONNECT_END`).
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
    node dist/main.js --port 8443 --cert cert.pem --key key.pem --log relay-log.jsonl \
      --operator-token <token> --wssw-origin https://127.0.0.1:8444 \
      --adb-bin <path-to-adb> --adb-server-port 5038

The relay prints `RELAY_SPKI_PIN`, `RELAY_PUBKEY`, `RELAY_READY`, `RELAY_DEVICE_REGISTERED`,
`RELAY_TUNNEL_PORT`, `RELAY_TUNNEL_OPENED`, `RELAY_TUNNEL_CLOSED`, `RELAY_OPERATOR_COMMAND`,
`RELAY_OPERATOR_RESULT`, `RELAY_SESSION_STARTED`, `RELAY_SESSION_ENDED`,
`RELAY_SESSION_DISCONNECT_END`,
`RELAY_SCRCPY_POLL_START`, `RELAY_SCRCPY_SERVER_STARTED`, `RELAY_SCRCPY_SERVER_STOPPED`,
`RELAY_SCRCPY_POLL_STOP`. The operator token is a static per-run token (temporary; seat
identity later). See `contracts/README.md` (Slice 8 to Slice 12) for the wire protocol.

CI result (run 51913996358): `state.get` / `app.list` / `app.action` / `perm.action`
returned their `data` payloads, the Tools panel showed the state block and 243 apps with
the search filter, and a dropped tunnel produced `RELAY_SESSION_DISCONNECT_END` +
`RELAY_SESSION_ENDED ... reason=device_disconnected`.
