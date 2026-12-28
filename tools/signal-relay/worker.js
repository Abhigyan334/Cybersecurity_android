// D126 (Slice 25): LDAH signal relay: Cloudflare Worker + one Durable Object per room.
//
// Same wire protocol as tools/signal-stub/server.mjs: one WebSocket per peer, room id =
// 26 lowercase base32 chars in the path (`/room/<id>`), frame kinds presence, knock, offer,
// answer, candidate and bye only. One room is one Durable Object (named by the room id):
//
//   - no persistence: frames are forwarded and forgotten; the only stored value is a
//     boolean that marks a presence room (room broadcast, D105);
//   - no auth beyond the unguessable room id;
//   - WebSocket Hibernation API only (`ctx.acceptWebSocket` / `getWebSockets`): no timers,
//     no setInterval, no long-lived in-memory loop, so the Durable Object can hibernate
//     between frames instead of billing wall-clock duration;
//   - per-room member cap 256 (the stub's 32 was an inherited limit);
//   - message size cap 64 KiB, per-connection rate cap 60 messages per 10 s;
//   - logs message kinds, sizes and room prefixes only: never SDP, signatures, nonces,
//     commands or credentials.
//
// Edge cases (reported in README.md and in the slice report):
//   - oversized message (> 65536 bytes): not forwarded; the sender's socket is closed
//     with code 1009 (message too big);
//   - 257th peer in a room: the WebSocket upgrade is refused with HTTP 503 room_full;
//   - unknown frame kind (or bad JSON, or a binary frame): dropped, not forwarded, logged
//     as unknown_frame / bad_frame;
//   - over the rate cap: the frame is dropped and the connection is closed with 1008.

const ROOM_RE = /\/room\/([a-z2-7]{26})$/;
export const MAX_PEERS = 256;
export const MAX_MESSAGE_BYTES = 64 * 1024;
export const RATE_MAX_MESSAGES = 60;
export const RATE_WINDOW_MS = 10_000;
const ALLOWED_KINDS = new Set(["presence", "knock", "offer", "answer", "candidate", "bye"]);
const ENCODER = new TextEncoder();

function log(entry) {
  console.log(JSON.stringify({ ts: new Date().toISOString(), relay: "signal", ...entry }));
}

function textResponse(body, status) {
  return new Response(body, { status, headers: { "content-type": "text/plain" } });
}

function sendText(ws, text) {
  try {
    if (ws.readyState === 1) ws.send(text);
  } catch {
    // the close handler cleans the socket up
  }
}

function attachmentOf(ws) {
  try {
    return ws.deserializeAttachment() || null;
  } catch {
    return null;
  }
}

function upgradeHeader(request) {
  return (request.headers.get("Upgrade") || "").toLowerCase();
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const match = ROOM_RE.exec(url.pathname);
    if (match) {
      if (upgradeHeader(request) !== "websocket") return textResponse("upgrade required\n", 426);
      const room = match[1];
      const id = env.SIGNAL_ROOM.idFromName(room);
      return env.SIGNAL_ROOM.get(id).fetch(request);
    }
    if (env.ASSETS && (request.method === "GET" || request.method === "HEAD")) {
      return env.ASSETS.fetch(request);
    }
    return textResponse("ldah signal relay: websocket only\n", 404);
  },
};

export class SignalRoom {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
  }

  async fetch(request) {
    const url = new URL(request.url);
    const match = ROOM_RE.exec(url.pathname);
    if (!match) return textResponse("ldah signal relay: websocket only\n", 404);
    if (upgradeHeader(request) !== "websocket") return textResponse("upgrade required\n", 426);
    const room = match[1];
    const live = this.ctx.getWebSockets().filter((ws) => ws.readyState === 1);
    if (live.length >= MAX_PEERS) {
      log({ event: "room_full", room: room.slice(0, 8) });
      return textResponse("room_full\n", 503);
    }
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    await this.accept(server, room);
    return new Response(null, { status: 101, webSocket: client });
  }

  /** Accepts one server-side socket and records its room attachment (Hibernation API). */
  async accept(server, room) {
    this.ctx.acceptWebSocket(server);
    const existing = this.ctx.getWebSockets().filter((ws) => ws !== server && ws.readyState === 1);
    const label = existing.length === 0 ? "a" : "b";
    const broadcast = (await this.ctx.storage.get("presence")) === true;
    server.serializeAttachment({
      room,
      label,
      broadcast,
      windowStart: Date.now(),
      count: 0,
    });
    log({ event: "ws_open", conn: label, room: room.slice(0, 8) });
  }

  async webSocketMessage(ws, message) {
    const att = attachmentOf(ws);
    if (!att) return;
    const room = typeof att.room === "string" ? att.room : "";
    const conn = att.label || "?";
    if (typeof message !== "string") {
      log({ event: "bad_frame", conn, room: room.slice(0, 8), binary: true });
      return;
    }
    if (ENCODER.encode(message).length > MAX_MESSAGE_BYTES) {
      log({ event: "oversized", conn, room: room.slice(0, 8) });
      try {
        ws.close(1009, "message_too_big");
      } catch {}
      return;
    }
    const now = Date.now();
    let windowStart = typeof att.windowStart === "number" ? att.windowStart : now;
    let count = typeof att.count === "number" ? att.count : 0;
    if (now - windowStart >= RATE_WINDOW_MS) {
      windowStart = now;
      count = 0;
    }
    count += 1;
    if (count > RATE_MAX_MESSAGES) {
      ws.serializeAttachment({ ...att, windowStart, count });
      log({ event: "rate_limited", conn, room: room.slice(0, 8) });
      try {
        ws.close(1008, "rate_limited");
      } catch {}
      return;
    }
    ws.serializeAttachment({ ...att, windowStart, count });

    let frame;
    try {
      frame = JSON.parse(message);
    } catch {
      log({ event: "bad_frame", conn, room: room.slice(0, 8) });
      return;
    }
    if (!frame || typeof frame !== "object" || Array.isArray(frame)) {
      log({ event: "bad_frame", conn, room: room.slice(0, 8) });
      return;
    }
    const kind = typeof frame.type === "string" ? frame.type : "unknown";
    if (!ALLOWED_KINDS.has(kind)) {
      log({ event: "unknown_frame", kind, conn, room: room.slice(0, 8) });
      return;
    }
    log({ event: "frame", kind, conn, room: room.slice(0, 8) });
    if (frame.room && frame.room !== room) {
      log({ event: "room_mismatch", conn });
      return;
    }
    let broadcast = att.broadcast === true;
    if (kind === "presence" && !broadcast) {
      // D105: a room that carries a presence frame is a multi-party broadcast room.
      broadcast = true;
      await this.ctx.storage.put("presence", true);
      for (const other of this.ctx.getWebSockets()) {
        const oa = attachmentOf(other);
        if (oa) other.serializeAttachment({ ...oa, broadcast: true });
      }
    }
    const others = this.ctx.getWebSockets().filter((other) => other !== ws && other.readyState === 1);
    if (broadcast) {
      for (const other of others) sendText(other, message);
      return;
    }
    const other = others[0] || null;
    if (other) sendText(other, message);
    else log({ event: "no_peer", kind, conn });
  }

  async webSocketClose(ws) {
    const att = attachmentOf(ws) || {};
    const room = typeof att.room === "string" ? att.room : "";
    log({ event: "ws_closed", conn: att.label || "?", room: room.slice(0, 8) });
    const remaining = this.ctx.getWebSockets().filter((other) => other !== ws && other.readyState === 1);
    if (remaining.length === 0) {
      await this.ctx.storage.deleteAll();
      return;
    }
    const broadcast = att.broadcast === true || (await this.ctx.storage.get("presence")) === true;
    // Presence rooms have no auto bye (D105): presence frames and roster ages report leaves.
    if (broadcast) return;
    const other = remaining[0];
    const byeReason = att.label === "a" ? "harness_left" : "peer_left";
    sendText(other, JSON.stringify({ type: "bye", room, reason: byeReason }));
    log({ event: "notified", kind: "bye", reason: byeReason, to: attachmentOf(other)?.label || "b" });
  }

  async webSocketError(ws) {
    try {
      ws.close(1011, "error");
    } catch {}
  }
}
