#!/usr/bin/env node
// D105/D106/D109 (Slice 22): unattended-mode presence driver for the unattended-control CI job.
//
// Modes:
//   negatives      join the presence room, observe the provisioned device's presence frame,
//                  then: (1) knock from an unenrolled key -> bye unknown_knocker (refused and
//                  audited by the harness); (2) knock signed by an enrolled key for an unknown
//                  device_id -> no reply at all.
//   wait-presence  join the presence room and wait for a presence frame (used after the app
//                  process is killed: presence must return with no operator action).
//
// Logs message kinds, device ids and reasons only: never seat seeds, nonces or signatures.
import * as crypto from "node:crypto";
import * as fs from "node:fs";
import * as net from "node:net";
import * as tls from "node:tls";

const args = process.argv.slice(2);
function arg(name, fallback = null) {
  const i = args.indexOf(name);
  return i >= 0 && i + 1 < args.length ? args[i + 1] : fallback;
}
const MODE = arg("--mode", "negatives");
const CONFIG_FILE = arg("--config", "");
const LOG_FILE = arg("--log", "artifacts/unattended-peer-log.jsonl");
const INVENTORY_ID = arg("--inventory-id", "");
const EXPECT_DEVICE = arg("--device-id", "");
const TIMEOUT_MS = Number(arg("--timeout-ms", "300000"));
const cfg = CONFIG_FILE ? JSON.parse(fs.readFileSync(CONFIG_FILE, "utf8")) : {};

const B32_LOWER = "abcdefghijklmnopqrstuvwxyz234567";

function log(event, extra = {}) {
  const entry = { ts: new Date().toISOString(), event, ...extra };
  fs.appendFileSync(LOG_FILE, JSON.stringify(entry) + "\n");
  console.log(JSON.stringify(entry));
}
function fail(message, extra = {}) {
  log("error", { message, ...extra });
  process.exit(1);
}
function assert(cond, message) {
  if (!cond) fail(message);
}

function base32Decode(text) {
  let buffer = 0;
  let bits = 0;
  const out = [];
  for (const ch of text) {
    const v = B32_LOWER.indexOf(ch);
    if (v < 0) return null;
    buffer = (buffer << 5) | v;
    bits += 5;
    if (bits >= 8) {
      bits -= 8;
      out.push((buffer >> bits) & 0xff);
    }
  }
  const trailing = bits > 0 ? buffer & ((1 << bits) - 1) : 0;
  if (trailing !== 0) return null;
  return Buffer.from(out);
}
function base32Lower(buf) {
  let out = "";
  let bits = 0;
  let value = 0;
  for (const b of buf) {
    value = (value << 8) | b;
    bits += 8;
    while (bits >= 5) {
      bits -= 5;
      out += B32_LOWER[(value >>> bits) & 31];
    }
  }
  if (bits > 0) out += B32_LOWER[(value << (5 - bits)) & 31];
  return out;
}

// D105: presence room = base32(HKDF-SHA256(inventory_id, "ldah/presence/v1", 16)).
function presenceRoom(inventoryId) {
  const bytes = base32Decode(inventoryId);
  assert(bytes && bytes.length === 16, "inventory id must be 26 lowercase base32 chars (128 bits)");
  const okm = Buffer.from(crypto.hkdfSync("sha256", bytes, Buffer.alloc(32), Buffer.from("ldah/presence/v1"), 16));
  return base32Lower(okm);
}

// D106: knock transcript signed by the seat key over the presence room and device_id.
function presenceKnockTranscript(room, deviceId, nonce) {
  return Buffer.concat([Buffer.from(`ldah/p2p/1|knock/presence/v1|${room}|${deviceId}`, "utf8"), nonce]);
}

const PKCS8_PREFIX = Buffer.from("302e020100300506032b657004220420", "hex");
function sign(seedB64, data) {
  const key = crypto.createPrivateKey({
    key: Buffer.concat([PKCS8_PREFIX, Buffer.from(seedB64, "base64")]),
    format: "der",
    type: "pkcs8",
  });
  return crypto.sign(null, data, key);
}
function canonical(v) {
  if (v === null || typeof v !== "object") return JSON.stringify(v);
  if (Array.isArray(v)) return "[" + v.map(canonical).join(",") + "]";
  return "{" + Object.keys(v).sort().map((k) => JSON.stringify(k) + ":" + canonical(v[k])).join(",") + "}";
}

// ---------------------------------------------------------------- minimal WS client

function sendFrame(sock, op, payload) {
  const mask = crypto.randomBytes(4);
  const len = payload.length;
  let head;
  if (len < 126) {
    head = Buffer.alloc(2);
    head[0] = 0x80 | op;
    head[1] = 0x80 | len;
  } else if (len < 65536) {
    head = Buffer.alloc(4);
    head[0] = 0x80 | op;
    head[1] = 0x80 | 126;
    head.writeUInt16BE(len, 2);
  } else {
    head = Buffer.alloc(10);
    head[0] = 0x80 | op;
    head[1] = 0x80 | 127;
    head.writeBigUInt64BE(BigInt(len), 2);
  }
  const masked = Buffer.from(payload);
  for (let i = 0; i < masked.length; i++) masked[i] ^= mask[i & 3];
  sock.write(Buffer.concat([head, mask, masked]));
}

function connectWs(url, token, onText, onClose) {
  return new Promise((resolve, reject) => {
    const u = new URL(url);
    const secure = u.protocol === "wss:";
    const key = crypto.randomBytes(16).toString("base64");
    const sock = (secure ? tls : net).connect({ host: u.hostname, port: Number(u.port || (secure ? 443 : 80)) });
    let buf = Buffer.alloc(0);
    let upgraded = false;
    const api = {
      send(text) {
        if (!sock.destroyed) sendFrame(sock, 0x1, Buffer.from(text, "utf8"));
      },
      close() {
        if (!sock.destroyed) {
          try {
            sendFrame(sock, 0x8, Buffer.alloc(0));
          } catch {}
          sock.end();
          sock.destroy();
        }
      },
    };
    sock.on("connect", () => {
      const headers = [
        `GET ${u.pathname}${u.search} HTTP/1.1`,
        `Host: ${u.host}`,
        "Upgrade: websocket",
        "Connection: Upgrade",
        `Sec-WebSocket-Key: ${key}`,
        "Sec-WebSocket-Version: 13",
      ];
      if (token) headers.push(`Authorization: Bearer ${token}`);
      sock.write(headers.join("\r\n") + "\r\n\r\n");
    });
    sock.on("data", (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      if (!upgraded) {
        const idx = buf.indexOf("\r\n\r\n");
        if (idx < 0) return;
        const head = buf.subarray(0, idx).toString("ascii");
        buf = buf.subarray(idx + 4);
        if (!/^HTTP\/1\.1 101/.test(head)) {
          reject(new Error("ws upgrade failed: " + head.split("\r\n")[0]));
          sock.destroy();
          return;
        }
        upgraded = true;
        resolve(api);
      }
      for (;;) {
        if (buf.length < 2) return;
        const b0 = buf[0];
        const b1 = buf[1];
        const fin = (b0 & 0x80) !== 0;
        const op = b0 & 0x0f;
        const masked = (b1 & 0x80) !== 0;
        let len = b1 & 0x7f;
        let off = 2;
        if (len === 126) {
          if (buf.length < 4) return;
          len = buf.readUInt16BE(2);
          off = 4;
        } else if (len === 127) {
          if (buf.length < 10) return;
          len = Number(buf.readBigUInt64BE(2));
          off = 10;
        }
        const ml = masked ? 4 : 0;
        if (buf.length < off + ml + len) return;
        const mask = masked ? buf.subarray(off, off + 4) : null;
        off += ml;
        const payload = Buffer.from(buf.subarray(off, off + len));
        if (mask) for (let i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
        buf = buf.subarray(off + len);
        if (op === 0x8) {
          onClose();
          sock.end();
          sock.destroy();
          return;
        }
        if (op === 0x9) {
          sendFrame(sock, 0xa, payload);
          continue;
        }
        if (op === 0xa) continue;
        if (op === 0x1 && fin) onText(payload.toString("utf8"));
      }
    });
    sock.on("close", () => {
      if (upgraded) onClose();
    });
    sock.on("error", (e) => {
      if (!upgraded) reject(e);
      else onClose();
    });
  });
}

function waiter() {
  const items = [];
  const pending = [];
  return {
    push(item) {
      items.push(item);
      for (let i = pending.length - 1; i >= 0; i--) {
        const p = pending[i];
        const idx = items.findIndex((x, j) => j >= p.from && p.pred(x));
        if (idx >= 0) {
          pending.splice(i, 1);
          clearTimeout(p.timer);
          p.resolve({ index: idx, value: items[idx] });
        }
      }
    },
    wait(pred, timeoutMs, label, from = 0) {
      for (let i = from; i < items.length; i++) {
        if (pred(items[i])) return Promise.resolve({ index: i, value: items[i] });
      }
      return new Promise((resolve, reject) => {
        const p = { pred, from, resolve, reject };
        p.timer = setTimeout(() => {
          pending.splice(pending.indexOf(p), 1);
          reject(new Error(`timeout waiting for ${label}; got ${JSON.stringify(items)}`));
        }, timeoutMs);
        pending.push(p);
      });
    },
    all() {
      return items;
    },
  };
}

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

async function main() {
  assert(INVENTORY_ID, "--inventory-id is required");
  const room = presenceRoom(INVENTORY_ID);
  const signal = waiter();
  let signalClosed = false;
  const signalUrl = `${String(cfg.signalling_url || "").replace(/\/$/, "")}/room/${room}`;
  assert(cfg.signalling_url, "--config with signalling_url is required");
  const ws = await connectWs(
    signalUrl,
    null,
    (text) => {
      try {
        signal.push(JSON.parse(text));
      } catch {
        log("signal_bad_frame");
      }
    },
    () => {
      if (!signalClosed) log("presence_ws_closed");
      signalClosed = true;
    },
  );
  log("presence_connected", { room_prefix: room.slice(0, 8), mode: MODE });

  const send = (obj) => ws.send(canonical(obj));

  if (MODE === "wait-presence") {
    const t0 = Date.now();
    const seen = await signal.wait(
      (f) => f.type === "presence" && typeof f.device_id === "string" && (!EXPECT_DEVICE || f.device_id === EXPECT_DEVICE),
      TIMEOUT_MS,
      "presence frame",
    );
    const afterMs = Date.now() - t0;
    const f = seen.value;
    assert(f.protocol === "ldah/presence/1", `presence protocol is ${f.protocol}`);
    assert(f.state === "idle" || f.state === "busy", `presence state is ${f.state}`);
    const summary = {
      mode: "wait-presence",
      presence_after_ms: afterMs,
      device_id: f.device_id,
      state: f.state,
      protocol: f.protocol,
    };
    log("wait_presence_ok", summary);
    fs.writeFileSync(LOG_FILE.replace(/\.jsonl$/, "-summary.json"), JSON.stringify(summary, null, 2));
    ws.close();
    process.exit(0);
  }

  assert(MODE === "negatives", `unknown mode ${MODE}`);
  assert(cfg.seat_seed && cfg.rogue_seed && cfg.signalling_url, "--config needs signalling_url, seat_seed, rogue_seed");

  const t0 = Date.now();
  const first = await signal.wait(
    (f) => f.type === "presence" && typeof f.device_id === "string" && (!EXPECT_DEVICE || f.device_id === EXPECT_DEVICE),
    35000,
    "presence frame",
  );
  const deviceId = first.value.device_id;
  assert(first.value.protocol === "ldah/presence/1", `presence protocol is ${first.value.protocol}`);
  assert(first.value.state === "idle" || first.value.state === "busy", `presence state is ${first.value.state}`);
  log("presence_seen", { device_id: deviceId, state: first.value.state, after_ms: Date.now() - t0 });

  function knocks(seedB64, seatId, targetDevice, windowMin) {
    const n = crypto.randomBytes(16);
    const sig = sign(seedB64, presenceKnockTranscript(room, targetDevice, n));
    return {
      type: "knock",
      room,
      device_id: targetDevice,
      seat_id: seatId,
      window_min: windowMin,
      nonce: n.toString("base64"),
      sig: sig.toString("base64"),
    };
  }

  const summary = { presence_seen_ms: Date.now() - t0, device_id: deviceId, protocol: first.value.protocol };

  // 1. Knock from an unenrolled key: refused + audited (bye unknown_knocker).
  let cursor = signal.all().length;
  send(knocks(cfg.rogue_seed, "seat-unknown", deviceId, 5));
  log("negative_knock_sent", { case: "unenrolled_key", target: deviceId });
  const bye1 = await signal.wait(
    (f) => f.type === "bye" && f.reason === "unknown_knocker",
    8000,
    "bye unknown_knocker",
    cursor,
  );
  cursor = bye1.index + 1;
  summary.unknown_knocker_refused = true;
  summary.unknown_knocker_reason = bye1.value.reason;
  log("negative_unknown_knocker", { refused: true, reason: bye1.value.reason });

  // 2. Knock for an unknown device_id: ignored with no reply.
  cursor = signal.all().length;
  const unknownIndex = signal.all().length;
  send(knocks(cfg.seat_seed, cfg.seat_id || "seat-ci", "00000000", 5));
  log("negative_knock_sent", { case: "unknown_device_id", target: "00000000" });
  await sleep(3000);
  const after = signal.all().slice(unknownIndex + 1);
  const replies = after.filter((f) => f.type === "bye" || f.type === "offer");
  assert(replies.length === 0, `unknown device_id got a reply: ${JSON.stringify(replies)}`);
  summary.unknown_device_ignored = true;
  summary.unknown_device_reply_count = replies.length;
  log("negative_unknown_device", { ignored: true, reply_count: 0, waited_ms: 3000 });

  summary.negative_cases = ["unknown_knocker", "unknown_device_id"];
  summary.ok = true;
  log("summary", summary);
  fs.writeFileSync(LOG_FILE.replace(/\.jsonl$/, "-summary.json"), JSON.stringify(summary, null, 2));
  ws.close();
  process.exit(0);
}

main().catch((e) => fail(String(e && e.message ? e.message : e)));
