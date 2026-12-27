#!/usr/bin/env node
// D82/D89 (Slice 17/18): negative-case driver for the p2p-control CI job.
//
// Uses @roamhq/wrtc (BSD-2-Clause) and a minimal built-in WebSocket client. In one armed
// window (arm code from --arm-code-file, never from the repository or an artifact) it drives:
//   1. knock with an unenrolled key            -> bye unknown_knocker, no offer, arm NOT consumed;
//   2. enrolled knock + answer signed with the wrong key -> bye signature_invalid;
//   3. replay of the same answer (used nonce)  -> bye replayed_nonce;
//   4. enrolled knock, no answer for 30 s      -> harness rejects expired_nonce (bye expired_nonce);
//   5. four more unenrolled knocks (5 failed knocks total) -> window closes early:
//      bye knock_flood, p2p_arm_closed reason knock_flood, harness leaves the room (stub bye harness_left).
import * as crypto from "node:crypto";
import * as fs from "node:fs";
import * as net from "node:net";
import * as tls from "node:tls";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const { RTCPeerConnection } = require("@roamhq/wrtc");

const args = process.argv.slice(2);
function arg(name, fallback = null) {
  const i = args.indexOf(name);
  return i >= 0 && i + 1 < args.length ? args[i + 1] : fallback;
}
const CONFIG_FILE = arg("--config", "artifacts/p2p-peer-config.json");
const LOG_FILE = arg("--log", "artifacts/p2p-peer-log.jsonl");
const ARM_CODE_FILE = arg("--arm-code-file", "");
const cfg = JSON.parse(fs.readFileSync(CONFIG_FILE, "utf8"));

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

// ---------------------------------------------------------------- crypto / encodings

const PKCS8_PREFIX = Buffer.from("302e020100300506032b657004220420", "hex");
const SPKI_PREFIX = Buffer.from("302a300506032b6570032100", "hex");
const B32_LOWER = "abcdefghijklmnopqrstuvwxyz234567";

function privateKey(seedB64) {
  const der = Buffer.concat([PKCS8_PREFIX, Buffer.from(seedB64, "base64")]);
  return crypto.createPrivateKey({ key: der, format: "der", type: "pkcs8" });
}
function publicKey(rawB64) {
  const der = Buffer.concat([SPKI_PREFIX, Buffer.from(rawB64, "base64")]);
  return crypto.createPublicKey({ key: der, format: "der", type: "spki" });
}
function sign(seedB64, data) {
  return crypto.sign(null, data, privateKey(seedB64));
}
function verify(rawB64, data, sig) {
  try {
    return crypto.verify(null, data, publicKey(rawB64), sig);
  } catch {
    return false;
  }
}
function canonical(v) {
  if (v === null || typeof v !== "object") return JSON.stringify(v);
  if (Array.isArray(v)) return "[" + v.map(canonical).join(",") + "]";
  return (
    "{" +
    Object.keys(v)
      .sort()
      .map((k) => JSON.stringify(k) + ":" + canonical(v[k]))
      .join(",") +
    "}"
  );
}
function fingerprint(sdp) {
  const m = /a=fingerprint:sha-256 ([0-9A-Fa-f:]+)/.exec(sdp || "");
  return m ? m[1].replace(/:/g, "").toLowerCase() : null;
}
function transcript(protocol, ownFp, peerFp, nonce) {
  return Buffer.concat([
    Buffer.from(protocol, "utf8"),
    Buffer.from(ownFp, "ascii"),
    Buffer.from(peerFp, "ascii"),
    nonce,
  ]);
}

// D84 arm code: 12 base32 chars = 60 bits = 7 bytes + 4 trailing bits (high nibble of byte 8).
function armCodeParse(input) {
  const normalized = String(input || "").trim().toLowerCase().replace(/-/g, "").replace(/\s/g, "");
  if (!/^[a-z2-7]{12}$/.test(normalized)) return null;
  let buffer = 0;
  let bits = 0;
  const bytes = [];
  for (const ch of normalized) {
    const v = B32_LOWER.indexOf(ch);
    if (v < 0) return null;
    buffer = (buffer << 5) | v;
    bits += 5;
    if (bits >= 8) {
      bits -= 8;
      bytes.push((buffer >> bits) & 0xff);
    }
  }
  if (bytes.length !== 7 || bits !== 4) return null;
  const trailing = buffer & ((1 << bits) - 1);
  const raw = Buffer.alloc(8);
  Buffer.from(bytes).copy(raw, 0);
  raw[7] = (trailing & 0x0f) << 4;
  return raw;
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

// D84 room id v2: base32(HKDF-SHA256(arm_code_bytes || seat_pubkey, "ldah/p2p/room/v2", 16)).
function roomIdV2(armCodeBytes, seatPubKeyB64) {
  const ikm = Buffer.concat([armCodeBytes, Buffer.from(seatPubKeyB64, "base64")]);
  const okm = Buffer.from(crypto.hkdfSync("sha256", ikm, Buffer.alloc(32), Buffer.from("ldah/p2p/room/v2"), 16));
  return base32Lower(okm);
}

// ---------------------------------------------------------------- minimal WS client

function connectWs(url, token, onText, onClose) {
  return new Promise((resolve, reject) => {
    const u = new URL(url);
    const secure = u.protocol === "wss:";
    const key = crypto.randomBytes(16).toString("base64");
    const sock = (secure ? tls : net).connect({ host: u.hostname, port: Number(u.port || (secure ? 443 : 80)) });
    let buf = Buffer.alloc(0);
    let upgraded = false;
    let fragments = null;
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
        const accept = /sec-websocket-accept:\s*(\S+)/i.exec(head)?.[1];
        const expect = crypto
          .createHash("sha1")
          .update(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
          .digest("base64");
        if (accept !== expect) {
          reject(new Error("ws accept mismatch"));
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
        if (op === 0x1) {
          if (fin) onText(payload.toString("utf8"));
          else fragments = [payload];
        } else if (op === 0x0 && fragments) {
          fragments.push(payload);
          if (fin) {
            const text = Buffer.concat(fragments).toString("utf8");
            fragments = null;
            onText(text);
          }
        }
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

// ---------------------------------------------------------------- helpers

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

function waitIce(pc, timeoutMs = 3000) {
  return new Promise((resolve) => {
    if (pc.iceGatheringState === "complete") return resolve();
    let done = false;
    const finish = () => {
      if (!done) {
        done = true;
        resolve();
      }
    };
    const timer = setTimeout(finish, timeoutMs);
    pc.addEventListener("icegatheringstatechange", () => {
      if (pc.iceGatheringState === "complete") {
        clearTimeout(timer);
        finish();
      }
    });
  });
}

function b64(buf) {
  return Buffer.from(buf).toString("base64");
}

// ---------------------------------------------------------------- main

async function main() {
  assert(ARM_CODE_FILE, "--arm-code-file is required");
  const armText = fs.readFileSync(ARM_CODE_FILE, "utf8").trim();
  const armBytes = armCodeParse(armText);
  assert(armBytes, "arm code file does not contain a 12-character base32 code");
  const room = roomIdV2(armBytes, cfg.seat_public_key);
  const signal = waiter();
  let signalClosed = false;
  const signalUrl = `${cfg.signalling_url.replace(/\/$/, "")}/room/${room}`;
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
      if (!signalClosed) log("signalling_ws_closed");
      signalClosed = true;
    },
  );
  log("signalling_connected", { room_prefix: room.slice(0, 8) });

  function sendSignal(obj) {
    ws.send(canonical(obj));
  }
  function signedKnock(seedB64, seatId) {
    const n = crypto.randomBytes(16);
    const data = Buffer.concat([Buffer.from(`ldah/p2p/1|knock|${room}`, "utf8"), n]);
    return {
      type: "knock",
      room,
      seat_id: seatId,
      nonce: b64(n),
      sig: b64(sign(seedB64, data)),
    };
  }
  let cursor = 0;
  async function waitBye(reason, timeoutMs = 6000) {
    const w = await signal.wait((f) => f.type === "bye" && f.reason === reason, timeoutMs, `bye ${reason}`, cursor);
    cursor = w.index + 1;
    return w.value;
  }
  async function waitOffer(timeoutMs = 8000) {
    const w = await signal.wait((f) => f.type === "offer" && f.room === room, timeoutMs, "offer", cursor);
    cursor = w.index + 1;
    return w.value;
  }
  async function answerFor(offer, signerSeed) {
    const pc = new RTCPeerConnection({ iceServers: [] });
    await pc.setRemoteDescription({ type: "offer", sdp: offer.sdp });
    const answer = await pc.createAnswer();
    await pc.setLocalDescription(answer);
    await waitIce(pc);
    const answerSdp = pc.localDescription.sdp;
    const peerFp = fingerprint(answerSdp);
    assert(peerFp, "answer SDP has no fingerprint");
    const harnessFp = fingerprint(offer.sdp);
    const nonce = Buffer.from(offer.nonce, "base64");
    const sig = sign(signerSeed, transcript("ldah/p2p/1", peerFp, harnessFp, nonce));
    const frame = { type: "answer", room, nonce: offer.nonce, sdp: answerSdp, sig: b64(sig) };
    return { pc, frame, peerFp, harnessFp, nonce };
  }

  const summary = {};

  // 1. Unenrolled knocker: refused before any SDP; the arm is NOT consumed.
  cursor = signal.all().length;
  sendSignal(signedKnock(cfg.rogue_seed, "seat-unknown"));
  const bye1 = await waitBye("unknown_knocker");
  assert(!signal.all().some((f) => f.type === "offer"), "an offer was generated for an unknown knocker");
  summary.unknown_knocker_refused = bye1.reason;
  log("negative_unknown_knocker", { refused: true, reason: bye1.reason, offer_generated: false });

  // 2. Enrolled knock + answer signed with the wrong key -> signature_invalid.
  cursor = signal.all().length;
  sendSignal(signedKnock(cfg.seat_seed, cfg.seat_id));
  const offer1 = await waitOffer();
  assert(typeof offer1.harness_pub === "string" && typeof offer1.harness_proof === "string", "offer has no harness arm proof");
  const attempt1 = await answerFor(offer1, cfg.seat_seed);
  const badAnswer = await answerFor(offer1, cfg.rogue_seed);
  sendSignal(badAnswer.frame);
  const bye2 = await waitBye("signature_invalid");
  summary.wrong_key_rejected = bye2.reason;
  log("negative_wrong_key", { rejected: true, reason: bye2.reason });
  badAnswer.pc.close();

  // 3. Replay the same answer (same nonce) -> replayed_nonce.
  cursor = signal.all().length;
  sendSignal(attempt1.frame);
  const bye3 = await waitBye("replayed_nonce");
  summary.replay_rejected = bye3.reason;
  log("negative_replay", { rejected: true, reason: bye3.reason });
  attempt1.pc.close();

  // 4. Enrolled knock, no answer for 30 s -> harness rejects expired_nonce by itself.
  cursor = signal.all().length;
  const tExpire = Date.now();
  sendSignal(signedKnock(cfg.seat_seed, cfg.seat_id));
  const offer3 = await waitOffer();
  assert(offer3.nonce, "offer has no nonce");
  const bye4 = await waitBye("expired_nonce", 40000);
  summary.expired_nonce_rejected = bye4.reason;
  summary.expired_nonce_after_ms = Date.now() - tExpire;
  log("negative_expired_nonce", { rejected: true, reason: bye4.reason, after_ms: summary.expired_nonce_after_ms });

  // 5. Knock flood: four more unenrolled knocks (5 failed knocks total, the first was step 1).
  cursor = signal.all().length;
  const unknownIndexes = [];
  for (let i = 0; i < 4; i++) {
    sendSignal(signedKnock(cfg.rogue_seed, "seat-unknown"));
    const b = await waitBye("unknown_knocker");
    unknownIndexes.push(signal.all().indexOf(b));
    if (i < 3) {
      // still armed: no flood close yet
      assert(!signal.all().some((f) => f.type === "bye" && f.reason === "knock_flood"), "window closed before 5 failed knocks");
    }
  }
  const flood = await waitBye("knock_flood", 6000);
  summary.knock_flood_closed_window = flood.reason;
  const left = await waitBye("harness_left", 8000);
  summary.harness_left_room = left.reason;
  log("negative_knock_flood", {
    failed_knocks: 5,
    window_closed_reason: flood.reason,
    harness_left_room: left.reason === "harness_left",
  });
  ws.close();
  summary.failed_knocks = 5;
  summary.negative_cases = ["unknown_knocker", "wrong_key", "replay", "expired_nonce", "knock_flood"];
  log("summary", summary);
  fs.writeFileSync(LOG_FILE.replace(/\.jsonl$/, "-summary.json"), JSON.stringify(summary, null, 2));
  process.exit(0);
}

main().catch((e) => fail(String(e && e.message ? e.message : e), { stack: e && e.stack ? String(e.stack).split("\n").slice(0, 6) : [] }));
