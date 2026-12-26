#!/usr/bin/env node
// D82 (Slice 17): enrolled controller peer for the p2p-control CI job.
//
// Uses @roamhq/wrtc (BSD-2-Clause) for a WebRTC data channel and a minimal built-in
// WebSocket client for the signalling socket (the stub's frames are knock/offer/answer/
// candidate/bye only). Flow:
//   1. knock with a rogue key -> expect bye unknown_knocker and NO offer (negative case);
//   2. knock with the enrolled seat key -> offer -> answer signed with the seat key over
//      protocol || own_dtls_fingerprint || harness_dtls_fingerprint || nonce;
//   3. data channel opens; verify the harness binding signature with the harness key;
//   4. send one read-only envelope (state.get) -> command_result ok;
//   5. send one command that must be denied (app.uninstall without approvals) -> denied;
//   6. close the data channel and wait for the signalling stub's `bye harness_left`,
//      which proves the harness closed its signalling socket at session end.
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

// ---------------------------------------------------------------- crypto

const PKCS8_PREFIX = Buffer.from("302e020100300506032b657004220420", "hex");
const SPKI_PREFIX = Buffer.from("302a300506032b6570032100", "hex");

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
function sha256Hex(s) {
  return crypto.createHash("sha256").update(s).digest("hex");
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
      else reject(new Error("ws closed before upgrade"));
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

// ---------------------------------------------------------------- framing (D78)

function frame(kind, id, payload) {
  const out = Buffer.alloc(7 + payload.length);
  out[0] = kind;
  out.writeUInt32BE(payload.length, 1);
  out.writeUInt16BE(id, 5);
  payload.copy(out, 7);
  return out;
}

class Framed {
  constructor(sendBytes) {
    this.sendBytes = sendBytes;
    this.nextId = 1;
    this.reasm = null;
    this.lastId = -1;
    this.onJson = () => {};
    this.onReject = (reason) => log("frame_rejected", { reason });
  }
  sendJson(text) {
    const payload = Buffer.from(text, "utf8");
    const id = this.nextId;
    this.nextId = this.nextId >= 0xffff ? 1 : this.nextId + 1;
    if (payload.length <= 16384) {
      this.sendBytes(frame(0x01, id, payload));
      return;
    }
    for (let o = 0; o < payload.length; o += 16384) {
      this.sendBytes(frame(0x02, id, payload.subarray(o, Math.min(o + 16384, payload.length))));
    }
    this.sendBytes(frame(0x02, id, Buffer.alloc(0)));
  }
  onFrame(data) {
    if (data.length < 7) return this.onReject("malformed_frame");
    const kind = data[0] & 0xff;
    const len = data.readUInt32BE(1);
    const id = data.readUInt16BE(5);
    if (len > 16384) return this.onReject("oversized_chunk");
    if (data.length !== 7 + len) return this.onReject("malformed_frame");
    const payload = Buffer.from(data.subarray(7));
    if (kind === 0x03) return;
    if (kind === 0x01) {
      if (this.reasm) return this.onReject("out_of_order_id");
      if (id === this.lastId) return this.onReject("duplicate_id");
      this.lastId = id;
      this.onJson(payload.toString("utf8"));
      return;
    }
    if (kind === 0x02) {
      if (!this.reasm) {
        if (id === this.lastId) return this.onReject("duplicate_id");
        if (payload.length === 0) return this.onReject("out_of_order_id");
        if (payload.length > 1048576) return this.onReject("over_cap");
        this.reasm = { id, chunks: [payload], size: payload.length };
        return;
      }
      if (id !== this.reasm.id) return this.onReject("out_of_order_id");
      if (payload.length === 0) {
        const text = Buffer.concat(this.reasm.chunks).toString("utf8");
        this.lastId = this.reasm.id;
        this.reasm = null;
        this.onJson(text);
        return;
      }
      this.reasm.chunks.push(payload);
      this.reasm.size += payload.length;
      if (this.reasm.size > 1048576) {
        this.reasm = null;
        return this.onReject("over_cap");
      }
      return;
    }
    this.onReject("malformed_frame");
  }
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
      let found = -1;
      for (let i = from; i < items.length; i++) {
        if (pred(items[i])) {
          found = i;
          break;
        }
      }
      if (found >= 0) return Promise.resolve({ index: found, value: items[found] });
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
    pc.addEventListener("icecandidate", (e) => {
      if (!e.candidate) {
        clearTimeout(timer);
        finish();
      }
    });
  });
}

function makeEnvelope(cfg, command, family, params, sessionId, approvalRefs = []) {
  const now = Date.now();
  const env = {
    envelope_version: 1,
    command_id: crypto.randomUUID(),
    command,
    command_family: family,
    device_id: cfg.device_id,
    campaign_id: cfg.campaign_id,
    session_id: sessionId,
    params,
    options_hash: sha256Hex(canonical(params)),
    issued_at: new Date(now).toISOString(),
    expires_at: new Date(now + 60000).toISOString(),
    operator_id: null,
    seat_id: cfg.seat_id,
    approval_refs: approvalRefs,
    signing_key_id: "seat-ci-1",
    transport: "p2p",
  };
  const sig = sign(cfg.seat_seed, Buffer.from(canonical(env), "utf8"));
  return {
    commandId: env.command_id,
    message: canonical({ type: "command", envelope: env, signature: sig.toString("base64") }),
  };
}

function b64(buf) {
  return Buffer.from(buf).toString("base64");
}

// ---------------------------------------------------------------- main

async function main() {
  const room = cfg.room;
  const signal = waiter();
  let signalClosed = false;
  const signalUrl = `${cfg.signalling_url.replace(/\/$/, "")}/room/${room}`;
  const ws = await connectWs(
    signalUrl,
    cfg.signalling_token,
    (text) => {
      try {
        signal.push(JSON.parse(text));
      } catch {
        log("signal_bad_frame");
      }
    },
    () => {
      signalClosed = true;
      log("signalling_ws_closed");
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

  // 1. Negative case: unknown/unenrolled knocker must be refused before any SDP.
  sendSignal(signedKnock(cfg.rogue_seed, "seat-unknown"));
  const refusal = await signal.wait((f) => f.type === "bye" || f.type === "offer", 6000, "knock refusal");
  const offerAfterRogue = signal.all().some((f) => f.type === "offer");
  assert(
    refusal.value.type === "bye" && refusal.value.reason === "unknown_knocker" && !offerAfterRogue,
    `unknown knocker was not refused before SDP: ${JSON.stringify(refusal.value)}`,
  );
  log("negative_unknown_knocker", { refused: true, reason: refusal.value.reason, offer_generated: offerAfterRogue });

  // 2. Enrolled seat knock.
  const tKnock = Date.now();
  sendSignal(signedKnock(cfg.seat_seed, cfg.seat_id));
  const offerFrame = await signal.wait((f) => f.type === "offer" && f.room === room, 6000, "offer");
  const offer = offerFrame.value;
  const harnessFp = fingerprint(offer.sdp);
  const offerNonce = Buffer.from(offer.nonce, "base64");
  assert(harnessFp && offerNonce.length === 32, "offer has no fingerprint or nonce");
  log("offer_received", { sdp_bytes: offer.sdp.length, nonce_bytes: offerNonce.length });

  // 3. WebRTC answer + D77 binding signature (seat key).
  const pc = new RTCPeerConnection({ iceServers: [] });
  let dc = null;
  let framed = null;
  const peerJson = waiter();
  const dcOpen = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error("data channel did not open within 20s")), 20000);
    pc.ondatachannel = (ev) => {
      dc = ev.channel;
      framed = new Framed((bytes) => dc.send(bytes));
      framed.onJson = (text) => {
        try {
          peerJson.push(JSON.parse(text));
        } catch {
          log("control_bad_json");
        }
      };
      dc.onmessage = (m) => framed.onFrame(Buffer.isBuffer(m.data) ? m.data : Buffer.from(m.data));
      dc.onopen = () => {
        clearTimeout(timer);
        log("data_channel_open", { label: dc.label, protocol: dc.protocol });
        resolve();
      };
      dc.onclose = () => log("data_channel_closed_by_remote");
    };
  });
  await pc.setRemoteDescription({ type: "offer", sdp: offer.sdp });
  const answer = await pc.createAnswer();
  await pc.setLocalDescription(answer);
  await waitIce(pc);
  const answerSdp = pc.localDescription.sdp;
  const peerFp = fingerprint(answerSdp);
  assert(peerFp, "answer SDP has no fingerprint");
  const peerSig = sign(cfg.seat_seed, transcript("ldah/p2p/1", peerFp, harnessFp, offerNonce));
  sendSignal({ type: "answer", room, nonce: b64(offerNonce), sdp: answerSdp, sig: b64(peerSig) });
  log("answer_sent", { ice_servers: 0 });

  await dcOpen;
  // Best effort (D82): the selected candidate pair can take a moment to appear in stats.
  let candidatePair = "unknown";
  for (let attempt = 0; attempt < 6 && candidatePair === "unknown"; attempt++) {
    if (attempt > 0) await new Promise((r) => setTimeout(r, 250));
    try {
      const stats = await pc.getStats();
      stats.forEach((report) => {
        if (report.type === "candidate-pair" && (report.nominated || report.selected) && report.state === "succeeded") {
          const local = stats.get(report.localCandidateId);
          const remote = stats.get(report.remoteCandidateId);
          const types = [local?.candidateType, remote?.candidateType].filter(Boolean);
          candidatePair = types.includes("relay") ? "relay" : types.some((t) => t === "srflx" || t === "prflx") ? "srflx" : types.length && types.every((t) => t === "host") ? "host" : "unknown";
        }
      });
    } catch {}
  }

  // 4. Verify the harness binding signature before sending any envelope.
  const binding = await peerJson.wait((o) => o.type === "binding", 6000, "harness binding");
  const bindingSig = Buffer.from(binding.value.sig, "base64");
  const harnessTranscript = transcript("ldah/p2p/1", harnessFp, peerFp, offerNonce);
  assert(verify(cfg.harness_public_key, harnessTranscript, bindingSig), "harness binding signature does not verify");
  assert(binding.value.nonce === b64(offerNonce), "binding nonce mismatch");
  const tBinding = Date.now();
  const handshakeMs = tBinding - tKnock;
  log("handshake", { handshake_ms: handshakeMs, harness_binding_verified: true, candidate_pair_type: candidatePair });

  // 5. One read-only envelope.
  const sessionId = "p2p-ci-session-1";
  const readOnly = makeEnvelope(cfg, "state.get", "state_inventory", {}, sessionId);
  framed.sendJson(readOnly.message);
  const result1 = await peerJson.wait((o) => o.type === "command_result" && o.command_id === readOnly.commandId, 8000, "state.get result");
  const tResult1 = Date.now();
  log("read_only_result", {
    command: "state.get",
    status: result1.value.status,
    error_code: result1.value.error_code ?? null,
    first_envelope_ms: tResult1 - tBinding,
    data_present: result1.value.data !== null && result1.value.data !== undefined,
  });
  assert(result1.value.status === "ok", `state.get was not ok: ${JSON.stringify(result1.value)}`);

  // 6. One command that must be denied: app.uninstall with no approval_refs.
  const denied = makeEnvelope(cfg, "app.uninstall", "app_management", { package: "com.example.tool" }, sessionId);
  framed.sendJson(denied.message);
  const result2 = await peerJson.wait((o) => o.type === "command_result" && o.command_id === denied.commandId, 8000, "app.uninstall result");
  log("denied_result", {
    command: "app.uninstall",
    command_id: denied.commandId,
    status: result2.value.status,
    error_code: result2.value.error_code ?? null,
    denied: result2.value.status === "denied" && result2.value.error_code === "approval_required",
  });
  assert(
    result2.value.status === "denied" && result2.value.error_code === "approval_required",
    `app.uninstall was not denied: ${JSON.stringify(result2.value)}`,
  );

  // 7. Session end: close the data channel; the harness must leave the room and close its
  // signalling socket. The stub then sends `bye harness_left` on this connection.
  const byeFrom = signal.all().length;
  const byePromise = signal.wait((f) => f.type === "bye", 8000, "bye harness_left", byeFrom);
  // Session end: the controller closes the session (signalling bye), then closes the channel.
  sendSignal({ type: "bye", room, reason: "controller_closed" });
  dc.close();
  pc.close();
  log("data_channel_closed_by_peer");
  let bye;
  try {
    bye = await byePromise;
  } catch (e) {
    fail("no bye after data channel close: harness signalling socket did not close", { detail: String(e) });
  }
  log("signalling_harness_socket_closed", {
    proof: "stub bye after harness left the room",
    reason: bye.value.reason,
    harness_left_room: bye.value.reason === "harness_left",
  });
  assert(bye.value.reason === "harness_left", `unexpected bye reason: ${bye.value.reason}`);
  ws.close();
  log("summary", {
    handshake_ms: handshakeMs,
    first_envelope_ms: tResult1 - tBinding,
    denied_row_expected: true,
    candidate_pair_type: candidatePair,
    harness_signalling_socket_closed: true,
    unknown_knocker_refused: true,
  });
  fs.writeFileSync(
    LOG_FILE.replace(/\.jsonl$/, "-summary.json"),
    JSON.stringify(
      {
        handshake_ms: handshakeMs,
        first_envelope_ms: tResult1 - tBinding,
        candidate_pair_type: candidatePair,
        denied_status: result2.value.status,
        denied_error_code: result2.value.error_code,
        harness_left_room: bye.value.reason,
        unknown_knocker_refused: refusal.value.reason,
        signalling_socket_closed_at_session_end: bye.value.reason === "harness_left",
      },
      null,
      2,
    ),
  );
  process.exit(0);
}

main().catch((e) => fail(String(e && e.message ? e.message : e), { stack: e && e.stack ? String(e.stack).split("\n").slice(0, 6) : [] }));
