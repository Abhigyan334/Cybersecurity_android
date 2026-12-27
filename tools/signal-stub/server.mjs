#!/usr/bin/env node
// D82 (Slice 17): local signalling stub for the p2p-control CI job.
//
// Loopback only (127.0.0.1), no persistence, no dependencies: a minimal RFC 6455 WebSocket
// server that pairs the two connections of one room and forwards their JSON frames.
// The room is the hashed room id in the path (`/signal/room/<26 base32 chars>`); with
// --token it requires `Authorization: Bearer <token>`.
//
// It logs message kinds and connection events only: never SDP, signatures, envelopes,
// commands, device names or the token. The signalling service is untrusted infrastructure
// in the threat model (D79): it only ever sees SDP, ICE candidates and the hashed room id.
import * as crypto from "node:crypto";
import * as fs from "node:fs";
import * as http from "node:http";
import * as path from "node:path";

const args = process.argv.slice(2);
function arg(name, fallback = null) {
  const i = args.indexOf(name);
  return i >= 0 && i + 1 < args.length ? args[i + 1] : fallback;
}
const PORT = Number(arg("--port", "8787"));
const LOG_FILE = arg("--log", "signal-stub-log.jsonl");
const TOKEN = arg("--token", "");
// D88/D89 (Slice 18): optionally serve the static console page from `web/` on the same
// loopback origin (no inline script, no runtime CDN, CSP default-src 'self'). The page then
// reaches the signalling WebSocket on the same origin under that CSP.
const STATIC_DIR = arg("--static", "");
const STATIC_ROOT = STATIC_DIR ? path.resolve(STATIC_DIR) : "";
const MIME = {
  ".html": "text/html; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".txt": "text/plain; charset=utf-8",
  ".md": "text/plain; charset=utf-8",
  ".json": "application/json; charset=utf-8",
};
const ROOM_RE = /\/room\/([a-z2-7]{26})$/;
const GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

function log(entry) {
  const line = JSON.stringify({ ts: new Date().toISOString(), ...entry });
  fs.appendFileSync(LOG_FILE, line + "\n");
  console.log(line);
}

function acceptKey(clientKey) {
  return crypto.createHash("sha1").update(clientKey + GUID).digest("base64");
}

function encodeFrame(opcode, payload) {
  const len = payload.length;
  let header;
  if (len < 126) {
    header = Buffer.alloc(2);
    header[0] = 0x80 | opcode;
    header[1] = len;
  } else if (len < 65536) {
    header = Buffer.alloc(4);
    header[0] = 0x80 | opcode;
    header[1] = 126;
    header.writeUInt16BE(len, 2);
  } else {
    header = Buffer.alloc(10);
    header[0] = 0x80 | opcode;
    header[1] = 127;
    header.writeBigUInt64BE(BigInt(len), 2);
  }
  return Buffer.concat([header, payload]);
}

const MAX_FRAME = 256 * 1024;

function makeConnection(socket, room, label) {
  const conn = { socket, room, label, buffer: Buffer.alloc(0), fragments: [], fragmentOpcode: 0, open: true };
  socket.on("data", (chunk) => {
    conn.buffer = Buffer.concat([conn.buffer, chunk]);
    for (;;) {
      if (conn.buffer.length < 2) return;
      const b0 = conn.buffer[0];
      const b1 = conn.buffer[1];
      const fin = (b0 & 0x80) !== 0;
      const opcode = b0 & 0x0f;
      const masked = (b1 & 0x80) !== 0;
      let len = b1 & 0x7f;
      let offset = 2;
      if (len === 126) {
        if (conn.buffer.length < 4) return;
        len = conn.buffer.readUInt16BE(2);
        offset = 4;
      } else if (len === 127) {
        if (conn.buffer.length < 10) return;
        len = Number(conn.buffer.readBigUInt64BE(2));
        offset = 10;
      }
      if (len > MAX_FRAME) {
        socket.destroy();
        return;
      }
      const maskLen = masked ? 4 : 0;
      if (conn.buffer.length < offset + maskLen + len) return;
      const mask = masked ? conn.buffer.subarray(offset, offset + 4) : null;
      offset += maskLen;
      const payload = Buffer.from(conn.buffer.subarray(offset, offset + len));
      if (mask) for (let i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
      conn.buffer = conn.buffer.subarray(offset + len);
      handleFrame(conn, fin, opcode, payload);
    }
  });
  socket.on("close", () => onClose(conn));
  socket.on("error", () => onClose(conn));
  return conn;
}

function sendText(conn, text) {
  if (conn.open) conn.socket.write(encodeFrame(0x1, Buffer.from(text, "utf8")));
}

function handleFrame(conn, fin, opcode, payload) {
  if (opcode === 0x8) {
    conn.open = false;
    try {
      conn.socket.write(encodeFrame(0x8, Buffer.alloc(0)));
    } catch {}
    conn.socket.end();
    return;
  }
  if (opcode === 0x9) {
    if (conn.open) conn.socket.write(encodeFrame(0xa, payload));
    return;
  }
  if (opcode === 0xa) return;
  if (opcode === 0x1 || opcode === 0x2) {
    if (fin) {
      if (opcode === 0x1) onText(conn, payload.toString("utf8"));
    } else {
      conn.fragmentOpcode = opcode;
      conn.fragments = [payload];
    }
    return;
  }
  if (opcode === 0x0 && conn.fragmentOpcode === 0x1) {
    conn.fragments.push(payload);
    if (fin) {
      const text = Buffer.concat(conn.fragments).toString("utf8");
      conn.fragments = [];
      conn.fragmentOpcode = 0;
      onText(conn, text);
    }
  }
}

// D105 (Slice 22): presence rooms are multi-party broadcast rooms: every connection in the
// room receives every frame from the other connections (device presence frames, console
// knocks, harness byes). A room becomes a presence room when it carries a `presence`
// frame; session rooms keep the two-party pairing of D82.
const rooms = new Map(); // room -> { conns: [conn], broadcast: bool }

function roomOf(room) {
  let state = rooms.get(room);
  if (!state) {
    state = { conns: [], broadcast: false };
    rooms.set(room, state);
  }
  return state;
}

function onText(conn, text) {
  let frame;
  try {
    frame = JSON.parse(text);
  } catch {
    log({ event: "bad_frame", conn: conn.label, room: conn.room.slice(0, 8) });
    return;
  }
  const kind = typeof frame.type === "string" ? frame.type : "unknown";
  // Message kinds only (D79: the signalling service sees SDP, candidates and the room hash).
  log({ event: "frame", kind, conn: conn.label, room: conn.room.slice(0, 8) });
  if (frame.room && frame.room !== conn.room) {
    log({ event: "room_mismatch", conn: conn.label });
    return;
  }
  const state = roomOf(conn.room);
  if (kind === "presence") state.broadcast = true;
  if (state.broadcast) {
    for (const other of state.conns) {
      if (other !== conn && other.open) sendText(other, text);
    }
    return;
  }
  const other = state.conns.find((c) => c !== conn && c.open) || null;
  if (other) sendText(other, text);
  else log({ event: "no_peer", kind, conn: conn.label });
}

function onClose(conn) {
  if (!conn.open && conn.closedLogged) return;
  conn.open = false;
  if (!conn.closedLogged) {
    conn.closedLogged = true;
    log({ event: "ws_closed", conn: conn.label, room: conn.room.slice(0, 8) });
  }
  const state = rooms.get(conn.room);
  if (!state) return;
  const remaining = state.conns.filter((c) => c !== conn && c.open);
  if (remaining.length === 0) {
    rooms.delete(conn.room);
    return;
  }
  state.conns = remaining;
  // Presence rooms have no auto bye: a device or console leaving is reported by its frames
  // (the roster greys a device after 90 s and removes it after 15 min).
  if (state.broadcast) return;
  const other = remaining[0];
  const reason = conn.label === "a" ? "harness_left" : "peer_left";
  sendText(other, JSON.stringify({ type: "bye", room: conn.room, reason }));
  log({ event: "notified", kind: "bye", reason, to: other.label });
}

const server = http.createServer((req, res) => {
  const urlPath = (req.url || "/").split("?")[0];
  if (STATIC_ROOT && (req.method === "GET" || req.method === "HEAD")) {
    let rel = urlPath === "/" ? "/index.html" : urlPath;
    const safe = path.posix.normalize(rel).replace(/^\/+/, "");
    if (!safe.startsWith("..") && !safe.includes("\0")) {
      const full = path.join(STATIC_ROOT, safe);
      if (full.startsWith(STATIC_ROOT + path.sep) && fs.existsSync(full) && fs.statSync(full).isFile()) {
        const body = fs.readFileSync(full);
        const type = MIME[path.extname(full).toLowerCase()] || "application/octet-stream";
        res.writeHead(200, {
          "content-type": type,
          "content-length": body.length,
          "content-security-policy": "default-src 'self'",
          "x-content-type-options": "nosniff",
          "cache-control": "no-store",
        });
        if (req.method === "HEAD") {
          res.end();
          return;
        }
        res.end(body);
        // Static log line: file path and size only (no query strings, no headers).
        log({ event: "static", path: "/" + safe, bytes: body.length });
        return;
      }
    }
  }
  res.writeHead(404, { "content-type": "text/plain" });
  res.end("ldah signal stub: websocket only\n");
});

server.on("upgrade", (req, socket) => {
  const match = ROOM_RE.exec(req.url || "");
  if (!match) {
    socket.write("HTTP/1.1 404 Not Found\r\n\r\n");
    socket.destroy();
    return;
  }
  if (TOKEN) {
    const auth = req.headers["authorization"];
    if (auth !== `Bearer ${TOKEN}`) {
      log({ event: "unauthorized" });
      socket.write("HTTP/1.1 401 Unauthorized\r\n\r\n");
      socket.destroy();
      return;
    }
  }
  const key = req.headers["sec-websocket-key"];
  if (!key) {
    socket.destroy();
    return;
  }
  const room = match[1];
  const state = roomOf(room);
  // Session rooms hold two connections; a presence room holds many (D105).
  if ((!state.broadcast && state.conns.length >= 2) || state.conns.length >= 32) {
    log({ event: "room_full", room: room.slice(0, 8) });
    socket.write("HTTP/1.1 503 Service Unavailable\r\n\r\n");
    socket.destroy();
    return;
  }
  const label = state.conns.length === 0 ? "a" : "b";
  socket.write(
    "HTTP/1.1 101 Switching Protocols\r\n" +
      "Upgrade: websocket\r\n" +
      "Connection: Upgrade\r\n" +
      `Sec-WebSocket-Accept: ${acceptKey(key)}\r\n\r\n`,
  );
  const conn = makeConnection(socket, room, label);
  state.conns.push(conn);
  log({ event: "ws_open", conn: label, room: room.slice(0, 8) });
});

server.listen(PORT, "127.0.0.1", () => {
  log({ event: "listening", host: "127.0.0.1", port: PORT });
});
