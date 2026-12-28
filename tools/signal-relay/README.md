# signal relay (D126, Slice 25)

A Cloudflare Worker plus one Durable Object per room. It speaks the same wire protocol as
the CI loopback stub (`tools/signal-stub/server.mjs`): one WebSocket per peer at
`/room/<26 lowercase base32 chars>`, frame kinds `presence`, `knock`, `offer`, `answer`,
`candidate`, `bye`. No persistence, no accounts, no auth beyond the unguessable room id.
A room that carries a `presence` frame becomes a broadcast room (the roster, D105);
other rooms pair the two peers. No timers and no `setInterval`: the WebSocket Hibernation
API (`ctx.acceptWebSocket`) lets the Durable Object sleep between frames.

## Edge cases (enforced numbers)

| Case | What happens |
| --- | --- |
| Per-room peers | 256 accepted. The 257th WebSocket upgrade is refused with **HTTP 503** `room_full` (the stub's 32 was an inherited limit). |
| Message size | 65,536 bytes (64 KiB) per incoming text frame. An oversized frame is **not forwarded**; the sender's socket is closed with WebSocket code **1009** (`message_too_big`). |
| Rate per connection | 60 incoming messages per 10 s. The 61st is dropped and the connection is closed with code **1008** (`rate_limited`). |
| Unknown frame kind | A frame whose `type` is not one of the six kinds (or bad JSON, or a binary frame, or a frame naming another room) is **dropped, not forwarded**, and logged as `unknown_frame` / `bad_frame` / `room_mismatch`. The socket stays open. |
| Peer leaves a session room | The remaining peer receives `{"type":"bye","room":"...","reason":"harness_left"}` (first connection closed) or `"peer_left"` (second closed), same as the stub. |
| Peer leaves a presence room | No auto `bye`: roster ages handle leaves, same as the stub. The room broadcast flag is cleared when the last socket closes. |

Logs carry message kinds, connection labels and the first 8 room characters only: never
SDP, signatures, nonces, commands or TURN credentials.

## What the relay sees (D131)

The relay is untrusted infrastructure: it sees room ids, SDP offers and answers (ICE
candidates and DTLS fingerprints), presence frames (random 8-hex device id, idle/busy) and
connection metadata. It cannot read command envelopes, video or the audit ledger (all on
the DTLS data channel), and cannot bind without an enrolled seat key.

## Deploy (must use Wrangler)

The Cloudflare online editor (**Edit code**) cannot create Durable Object classes. If you
paste `worker.js` there and open **Settings** → **Bindings** → **Add** → **Durable
Object**, the class list is empty ("No Durable Object found"). Cloudflare creates the
Durable Object class and its migration only when **Wrangler** uploads the Worker with
`wrangler.toml`. Use one of the two paths below; both use Wrangler.

### Path A: Workers Builds (no terminal)

1. Sign in at `https://dash.cloudflare.com`. Pick a **workers.dev subdomain** under
   **Workers & Pages** → **Settings / Your subdomain** (the first deploy asks for it).
   Use a **neutral** subdomain: it is part of the relay URL and appears in every
   provisioned APK (`ldah-signal` or similar; no personal or site name).
2. Push this repository to GitHub.
3. **Workers & Pages** → **Create** → **Import a repository** (or open an existing
   Worker → **Settings** → **Build** → **Connect to Git**). Pick the repository and
   branch `main`.
4. Worker name `ldah-signal-relay`. **Root directory** `tools/signal-relay`. Leave the
   build command empty (the Worker has no npm runtime dependencies). **Deploy command**
   `npx wrangler deploy`. Save and deploy.
5. Wrangler reads `wrangler.toml`: binding `SIGNAL_ROOM` → class `SignalRoom`, the
   SQLite migration `v1`, and the `ASSETS` binding for `web/`. Each push to the branch
   redeploys the Worker.

If you already created a Worker `ldah-signal-relay` in the online editor, delete it
first (the import needs the name free), then do Path A.

### Path B: terminal

`cd tools/signal-relay && npx wrangler deploy` deploys the Worker, the Durable Object,
the migration and the `web/` assets from `wrangler.toml` in one step (`wrangler login`
opens a browser once).

### Check the deploy

Open `https://ldah-signal-relay.<your-subdomain>.workers.dev/signal/room/<a test room id>`
with a WebSocket client, or put the URL in a provisioned unit as `signalling_url`:
`wss://ldah-signal-relay.<your-subdomain>.workers.dev/signal` (the harness appends
`/room/<room_id>`). Exactly 26 lowercase base32 characters are required for the room id.

## Serving the console page over HTTPS

The console needs HTTPS (WebRTC and the secure APIs) and its CSP is `default-src 'self'`
with no other origins. That means the page can only connect to a relay **on its own
origin**.

- **Recommended: one Worker serves the relay and the page.** `wrangler.toml` already has
  the `ASSETS` binding for `../../web`. The page URL is
  `https://ldah-signal-relay.<subdomain>.workers.dev/` and its default signalling URL is
  `wss://<same host>/signal`; the origin is the same, so the CSP is satisfied and no
  secret or extra origin is added to the page.
- **Cloudflare Pages** (free plan, no card, unlimited bandwidth): **Workers & Pages** →
  **Create** → **Pages** → **Upload assets**, upload the `web/` folder. The page is at
  `https://<project>.pages.dev/`. It still needs a same-origin `/signal` WebSocket:
  attach a Worker route on a custom domain in front of the Pages site (or a Pages
  Function that proxies the upgrade), otherwise the browser blocks the cross-origin
  WebSocket because of the CSP.
- **GitHub Pages**: enable Pages for the repository with the `web/` folder as the site
  (for example a `gh-pages` branch). The page is at
  `https://<user>.github.io/<repo>/`. Same rule: without a same-origin `/signal` route
  the CSP blocks a cross-origin relay, so use it only with a same-origin relay.

The page carries no secrets. See RUNBOOK.md §14 for the short operator walkthrough.

## Free-plan arithmetic (D130)

Cloudflare Workers Free gives **100,000 requests per day** for the whole account and
Durable Objects Free gives **13,000 GB-s per day**; only SQLite-backed Durable Objects
are available on the free plan (`wrangler.toml` uses `new_sqlite_classes`).

WebSocket billing on Durable Objects: **incoming** messages bill at **20:1** (20 incoming
messages count as one request), **outgoing** messages and protocol pings are free. With
hibernation, the Durable Object is not billed for idle wall-clock time; it is billed for
the time it runs while handling messages.

- Presence heartbeat is every 30 s (D105): 2,880 incoming messages per device per day
  = **144 billed requests per device per day** (2,880 / 20).
- 100,000 / 144 ≈ **694 devices**, i.e. roughly **690 devices** inside the free daily
  allowance on presence heartbeats alone (knocks, offers and answers add a few requests).
- A **60 s** heartbeat halves the messages and doubles the ceiling to roughly **1,380
  devices**.
- The GB-s allowance (13,000 GB-s/day) is shared too; each frame handler runs for a few
  milliseconds. At 128 MB per Durable Object, 13,000 GB-s is about 100,000 object-seconds
  per day of active handling. Idle hibernated sockets do not bill duration.

## Local tests (no account)

    node --test tools/signal-relay/test/

The test file uses a fake Durable Object context and fake sockets: room broadcast, session
pairing, 256-peer cap (257th gets 503), 64 KiB size cap (1009), 60/10 s rate cap (1008),
unknown/bad/binary frames, room mismatch, close `bye` behaviour and Worker routing. The
local stub (`tools/signal-stub/server.mjs`) is unchanged and is still what CI uses.
