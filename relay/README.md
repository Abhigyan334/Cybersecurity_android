# relay

LDAH relay (D55 Slice 8). Node + TypeScript, zero runtime dependencies. Not part of the Android build.

- `src/main.ts`: wss server, device registration, signed commands (Ed25519), one local TCP
  tunnel listener per registered device (`127.0.0.1:<ephemeral>`), tunnel byte pipe, relay
  tunnel log (`adb_tunnel_opened` / `adb_tunnel_closed`).
- `src/ws.ts`: minimal RFC 6455 server connection.
- `src/protocol.ts`: RFC 8785 envelope, signature, `options_hash` for tunnel events.
- `src/jcs.ts`: RFC 8785 canonical JSON.

Run:

    npm ci
    npm run build
    openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
      -keyout key.pem -out cert.pem -days 2 -subj "/CN=ldah-relay-ci" \
      -addext "subjectAltName=IP:10.0.2.2,IP:127.0.0.1,DNS:localhost"
    node dist/main.js --port 8443 --cert cert.pem --key key.pem --log relay-log.jsonl

The relay prints `RELAY_SPKI_PIN`, `RELAY_PUBKEY`, `RELAY_READY`, `RELAY_DEVICE_REGISTERED`,
`RELAY_TUNNEL_PORT`, `RELAY_TUNNEL_OPENED`, `RELAY_TUNNEL_CLOSED`. See
`contracts/README.md` (Slice 8) for the wire protocol.
