#!/usr/bin/env node
// D129 (Slice 25): live-transport check. Two real WebRTC peers (one harness side, one
// console side) rendezvous through the hosted wss:// relay: presence exchange, signed
// presence knock, offer, answer (signed, with candidates in the non-trickle SDP), binding,
// and one data-channel ping/pong round trip. No emulator, no Android build.
//
// Usage:
//   node tools/live-check/live-check.mjs --relay-url wss://<worker>.<subdomain>.workers.dev/signal
// Optional: --ice-json '<provisioning ice_servers JSON>' (or LDAH_ICE_SERVERS)
//           --timeout-ms 30000
// Absent ICE configuration = one public STUN entry (D127), same default as the harness.
//
// Prints: connect_ms (knock -> binding verified), round_trip_ms (data-channel ping/pong),
// pair_types (candidate types seen in the exchanged SDPs), then one PASS/FAIL line.
// Logs message kinds and measurements only: never seeds, signatures, SDP bodies or TURN
// credentials.
import * as crypto from "node:crypto";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const { RTCPeerConnection } = require("@roamhq/wrtc");

const args = process.argv.slice(2);
function arg(name, fallback = null) {
  const i = args.indexOf(name);
  return i >= 0 && i + 1 < args.length ? args[i + 1] : fallback;
}
const RELAY_URL = (arg("--relay-url", process.env.LDAH_RELAY_URL || "") || "").trim();
const ICE_RAW = arg("--ice-json", process.env.LDAH_ICE_SERVERS || "");
const TIMEOUT_MS = Number(arg("--timeout-ms", "30000"));
const PROTOCOL = "ldah/p2p/1";
const DEFAULT_STUN = "stun:stun.cloudflare.com:3478";
const B32_LOWER = "abcdefghijklmnopqrstuvwxyz234567";

function out(event, extra = {}) {
  console.log(JSON.stringify({ ts: new Date().toISOString(), event, ...extra }));
}
function fail(reason) {
  out("fail", { reason });
  console.log(`RESULT: LIVE FAIL reason=${reason}`);
  process.exit(1);
}
function assert(cond, reason) {
  if (!cond) fail(reason);
}

// ---------------------------------------------------------------- config

function validRelayUrl(url) {
  const m = /^(wss?):\/\/([^/?#]+)(\/[^?#]*)?$/.exec(url);
  if (!m) return false;
  if (m[1] === "ws") {
    const host = m[2].split(":")[0];
    return host === "127.0.0.1" || host === "localhost";
  }
  return true;
}

function loadIce() {
  if (!String(ICE_RAW || "").trim()) {
    return { servers: [{ urls: [DEFAULT_STUN] }], entries: 1, turn: false, source: "default" };
  }
  let parsed;
  try {
    parsed = JSON.parse(ICE_RAW);
  } catch {
    fail("ice_json_invalid");
  }
  assert(Array.isArray(parsed) && parsed.length >= 1 && parsed.length <= 8, "ice_entries_invalid");
  const servers = [];
  let turn = false;
  for (const item of parsed) {
    assert(item && typeof item === "object" && !Array.isArray(item), "ice_entry_invalid");
    const urls = typeof item.urls === "string" ? [item.urls] : Array.isArray(item.urls) ? item.urls : null;
    assert(urls && urls.length >= 1 && urls.every((u) => typeof u === "string"), "ice_urls_invalid");
    for (const u of urls) {
      const url = u.trim();
      const m = /^([a-z]+):([^\s]+)$/.exec(url);
      assert(m && ["stun", "stuns", "turn", "turns"].includes(m[1]), "ice_url_invalid");
      if (m[1] === "turn" || m[1] === "turns") turn = true;
    }
    const server = { urls: urls.map((u) => u.trim()) };
    if (typeof item.username === "string") server.username = item.username;
    if (typeof item.credential === "string") server.credential = item.credential;
    servers.push(server);
  }
  return { servers, entries: servers.length, turn, source: "configured" };
}

// ---------------------------------------------------------------- crypto / encodings

const PKCS8_PREFIX = Buffer.from("302e020100300506032b657004220420", "hex");
const SPKI_PREFIX = Buffer.from("302a300506032b6570032100", "hex");
function ed25519() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const seed = Buffer.from(privateKey.export({ type: "pkcs8", format: "der" })).subarray(16, 48);
  const pub = Buffer.from(publicKey.export({ type: "spki", format: "der" })).subarray(12, 44);
  return { seed, pub };
}
function sign(seed, data) {
  const key = crypto.createPrivateKey({
    key: Buffer.concat([PKCS8_PREFIX, seed]),
    format: "der",
    type: "pkcs8",
  });
  return crypto.sign(null, data, key);
}
function verify(pub, data, sig) {
  try {
    const key = crypto.createPublicKey({
      key: Buffer.concat([SPKI_PREFIX, pub]),
      format: "der",
      type: "spki",
    });
    return crypto.verify(null, data, key, sig);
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
function base32Encode(buf) {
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
function sha256(buf) {
  return crypto.createHash("sha256").update(buf).digest();
}
function hkdf16(ikm, info) {
  return Buffer.from(crypto.hkdfSync("sha256", ikm, Buffer.alloc(32), Buffer.from(info, "utf8"), 16));
}
function b64(buf) {
  return Buffer.from(buf).toString("base64");
}
function unb64(text) {
  return Buffer.from(String(text || ""), "base64");
}
function fingerprint(sdp) {
  const m = /a=fingerprint:sha-256 ([0-9A-Fa-f:]+)/.exec(sdp || "");
  return m ? m[1].replace(/:/g, "").toLowerCase() : null;
}
function transcript(ownFp, peerFp, nonce) {
  return Buffer.concat([
    Buffer.from(PROTOCOL, "utf8"),
    Buffer.from(ownFp, "ascii"),
    Buffer.from(peerFp, "ascii"),
    nonce,
  ]);
}
function candidateTypes(sdp) {
  const out = new Set();
  const re = /a=candidate:\S+ \d+ \S+ \d+ \S+ \d+ typ (host|srflx|prflx|relay)/g;
  let m;
  while ((m = re.exec(String(sdp || "")))) out.add(m[1]);
  return out;
}

// ---------------------------------------------------------------- signalling

function makeInbox(ws) {
  const items = [];
  const pending = [];
  ws.addEventListener("message", (ev) => {
    let msg;
    try {
      msg = JSON.parse(typeof ev.data === "string" ? ev.data : Buffer.from(ev.data).toString("utf8"));
    } catch {
      return;
    }
    items.push(msg);
    for (let i = pending.length - 1; i >= 0; i--) {
      const p = pending[i];
      const idx = items.findIndex((x, j) => j >= p.from && p.pred(x));
      if (idx >= 0) {
        pending.splice(i, 1);
        clearTimeout(p.timer);
        p.resolve(items[idx]);
      }
    }
  });
  return {
    push(msg) {
      items.push(msg);
    },
    wait(pred, timeoutMs, label, from = 0) {
      for (let i = from; i < items.length; i++) {
        if (pred(items[i])) return Promise.resolve(items[i]);
      }
      return new Promise((resolve, reject) => {
        const p = { pred, from, resolve, reject };
        p.timer = setTimeout(() => {
          pending.splice(pending.indexOf(p), 1);
          reject(new Error(`timeout waiting for ${label}`));
        }, timeoutMs);
        pending.push(p);
      });
    },
    all() {
      return items.slice();
    },
  };
}

function openWs(url, timeoutMs = 10000) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url);
    const timer = setTimeout(() => {
      try {
        ws.close();
      } catch {}
      reject(new Error("websocket open timeout"));
    }, timeoutMs);
    ws.addEventListener("open", () => {
      clearTimeout(timer);
      resolve(ws);
    });
    ws.addEventListener("error", () => {
      clearTimeout(timer);
      reject(new Error("websocket error"));
    });
  });
}

function waitIce(pc, timeoutMs = 5000) {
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

async function selectedPairType(pc) {
  try {
    if (typeof pc.getStats !== "function") return null;
    const report = await Promise.race([
      pc.getStats(),
      new Promise((resolve) => setTimeout(() => resolve(null), 1000)),
    ]);
    if (!report) return null;
    const stats = new Map();
    report.forEach((stat) => stats.set(stat.id, stat));
    for (const stat of stats.values()) {
      if (stat.type !== "candidate-pair") continue;
      const ok = stat.nominated === true || stat.selected === true || stat.state === "succeeded";
      if (!ok) continue;
      const local = stats.get(stat.localCandidateId);
      const remote = stats.get(stat.remoteCandidateId);
      if (local && remote) return `${local.candidateType}+${remote.candidateType}`;
    }
  } catch {}
  return null;
}

// ---------------------------------------------------------------- main

async function main() {
  if (!RELAY_URL) {
    console.error("usage: node tools/live-check/live-check.mjs --relay-url wss://host/signal");
    process.exit(2);
  }
  assert(validRelayUrl(RELAY_URL), "relay_url_invalid");
  const ice = loadIce();
  const base = RELAY_URL.replace(/\/$/, "");

  const inventory = crypto.randomBytes(16);
  const presenceRoom = base32Encode(hkdf16(inventory, "ldah/presence/v1"));
  const harnessKeys = ed25519();
  const seatKeys = ed25519();
  const deviceId = sha256(harnessKeys.pub).toString("hex").slice(0, 8);
  const seatId = "seat-" + sha256(Buffer.concat([Buffer.from("ldah/seat-id/v1", "utf8"), seatKeys.pub])).toString("hex").slice(0, 16);
  const sessionRoom = base32Encode(
    hkdf16(Buffer.concat([inventory, Buffer.from(deviceId, "ascii")]), "ldah/p2p/room/v3"),
  );
  out("config", {
    relay_host: new URL(base).host,
    ice_entries: ice.entries,
    ice_turn: ice.turn,
    ice_source: ice.source,
    presence_room_len: presenceRoom.length,
    session_room_len: sessionRoom.length,
    device_id: deviceId,
  });

  const presenceHarness = await openWs(`${base}/room/${presenceRoom}`);
  const presenceConsole = await openWs(`${base}/room/${presenceRoom}`);
  const harnessPresenceInbox = makeInbox(presenceHarness);
  const consolePresenceInbox = makeInbox(presenceConsole);

  presenceHarness.send(
    canonical({
      type: "presence",
      room: presenceRoom,
      device_id: deviceId,
      state: "idle",
      protocol: "ldah/presence/1",
    }),
  );
  const seenPresence = await consolePresenceInbox.wait(
    (m) => m.type === "presence" && m.device_id === deviceId && m.room === presenceRoom,
    8000,
    "presence frame",
  );
  assert(seenPresence.protocol === "ldah/presence/1", "presence_protocol_mismatch");
  out("presence_exchanged", { device_id: deviceId });

  // Console joins the session room first, then knocks in the presence room.
  const sessionConsole = await openWs(`${base}/room/${sessionRoom}`);
  const consoleSessionInbox = makeInbox(sessionConsole);
  const tKnock = Date.now();
  const knockNonce = crypto.randomBytes(16);
  const knockTranscript = Buffer.concat([
    Buffer.from(`${PROTOCOL}|knock/presence/v1|${presenceRoom}|${deviceId}`, "utf8"),
    knockNonce,
  ]);
  const knockSig = sign(seatKeys.seed, knockTranscript);
  presenceConsole.send(
    canonical({
      type: "knock",
      room: presenceRoom,
      device_id: deviceId,
      seat_id: seatId,
      window_min: 5,
      nonce: b64(knockNonce),
      sig: b64(knockSig),
    }),
  );

  const knock = await harnessPresenceInbox.wait(
    (m) => m.type === "knock" && m.device_id === deviceId && m.room === presenceRoom,
    8000,
    "presence knock",
  );
  assert(
    verify(
      seatKeys.pub,
      Buffer.concat([
        Buffer.from(`${PROTOCOL}|knock/presence/v1|${presenceRoom}|${deviceId}`, "utf8"),
        unb64(knock.nonce),
      ]),
      unb64(knock.sig),
    ),
    "knock_signature_invalid",
  );
  out("knock_verified", { seat_id: seatId, window_min: knock.window_min });

  // Harness: offer with candidates gathered (non-trickle), same as WebRtcLink.
  const sessionHarness = await openWs(`${base}/room/${sessionRoom}`);
  const harnessSessionInbox = makeInbox(sessionHarness);
  const pcHarness = new RTCPeerConnection({ iceServers: ice.servers });
  const dcHarness = pcHarness.createDataChannel("ldah/ctrl", { ordered: true });
  const offerDesc = await pcHarness.createOffer();
  await pcHarness.setLocalDescription(offerDesc);
  await waitIce(pcHarness);
  const offerSdp = pcHarness.localDescription.sdp;
  const harnessFp = fingerprint(offerSdp);
  assert(harnessFp, "offer_fingerprint_missing");
  const offerNonce = crypto.randomBytes(32);
  sessionHarness.send(
    canonical({
      type: "offer",
      room: sessionRoom,
      sdp: offerSdp,
      nonce: b64(offerNonce),
      protocol: PROTOCOL,
      harness_pub: b64(harnessKeys.pub),
      device_id: deviceId,
    }),
  );
  out("offer_sent", {
    candidates: candidateTypes(offerSdp).size,
    candidate_types: [...candidateTypes(offerSdp)].sort(),
  });

  const offer = await consoleSessionInbox.wait(
    (m) => m.type === "offer" && m.room === sessionRoom,
    10000,
    "offer",
  );
  assert(offer.device_id === deviceId, "offer_device_mismatch");
  assert(sha256(unb64(offer.harness_pub)).toString("hex").slice(0, 8) === deviceId, "offer_harness_pub_mismatch");
  assert(typeof offer.sdp === "string" && fingerprint(offer.sdp) === harnessFp, "offer_fingerprint_mismatch");

  // Console: answer signed with the seat key, candidates in the answer SDP.
  const pcConsole = new RTCPeerConnection({ iceServers: ice.servers });
  let dcConsole = null;
  const channelOpened = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error("data channel open timeout")), 12000);
    pcConsole.ondatachannel = (ev) => {
      dcConsole = ev.channel;
      if (dcConsole.label !== "ldah/ctrl") {
        reject(new Error("data channel label mismatch"));
        return;
      }
      dcConsole.onopen = () => {
        clearTimeout(timer);
        resolve();
      };
    };
  });
  await pcConsole.setRemoteDescription({ type: "offer", sdp: offer.sdp });
  const answerDesc = await pcConsole.createAnswer();
  await pcConsole.setLocalDescription(answerDesc);
  await waitIce(pcConsole);
  const answerSdp = pcConsole.localDescription.sdp;
  const consoleFp = fingerprint(answerSdp);
  assert(consoleFp, "answer_fingerprint_missing");
  const answerNonce = unb64(offer.nonce);
  const answerSig = sign(seatKeys.seed, transcript(consoleFp, harnessFp, answerNonce));
  sessionConsole.send(
    canonical({
      type: "answer",
      room: sessionRoom,
      nonce: offer.nonce,
      sdp: answerSdp,
      sig: b64(answerSig),
    }),
  );
  out("answer_sent", {
    candidate_types: [...candidateTypes(answerSdp)].sort(),
  });

  const answer = await harnessSessionInbox.wait(
    (m) => m.type === "answer" && m.room === sessionRoom,
    10000,
    "answer",
  );
  assert(answer.nonce === offer.nonce, "answer_nonce_mismatch");
  assert(fingerprint(answer.sdp) === consoleFp, "answer_fingerprint_mismatch");
  assert(
    verify(seatKeys.pub, transcript(consoleFp, harnessFp, answerNonce), unb64(answer.sig)),
    "answer_signature_invalid",
  );
  await pcHarness.setRemoteDescription({ type: "answer", sdp: answer.sdp });

  const harnessOpened = new Promise((resolve, reject) => {
    if (dcHarness.readyState === "open") return resolve();
    const timer = setTimeout(() => reject(new Error("harness data channel open timeout")), 12000);
    dcHarness.onopen = () => {
      clearTimeout(timer);
      resolve();
    };
  });
  await Promise.all([harnessOpened, channelOpened]);
  out("channel_open", { channel: "ldah/ctrl" });

  // Harness binding frame over the data channel (same signature transcript as P2pSession).
  const bindingSig = sign(harnessKeys.seed, transcript(harnessFp, consoleFp, answerNonce));
  const pingNonce = crypto.randomBytes(16);
  let resolvePong;
  let tPing = 0;
  const pong = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error("pong timeout")), 10000);
    resolvePong = (msg) => {
      clearTimeout(timer);
      resolve(msg);
    };
  });
  const ping = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error("ping timeout")), 10000);
    dcConsole.onmessage = (m) => {
      let msg;
      try {
        msg = JSON.parse(typeof m.data === "string" ? m.data : Buffer.from(m.data).toString("utf8"));
      } catch {
        return;
      }
      if (msg.type === "binding") {
        const ok =
          msg.transport === "p2p" &&
          msg.nonce === offer.nonce &&
          verify(unb64(offer.harness_pub), transcript(harnessFp, consoleFp, answerNonce), unb64(msg.sig));
        if (!ok) {
          clearTimeout(timer);
          reject(new Error("binding signature does not verify"));
          return;
        }
        resolve(Date.now());
        return;
      }
      if (msg.type === "live.pong" && msg.nonce === b64(pingNonce)) resolvePong(Date.now());
    };
  });
  dcHarness.onmessage = (m) => {
    let msg;
    try {
      msg = JSON.parse(typeof m.data === "string" ? m.data : Buffer.from(m.data).toString("utf8"));
    } catch {
      return;
    }
    if (msg.type === "live.ping" && msg.nonce === b64(pingNonce) && typeof msg.sent_at_ms === "number") {
      dcHarness.send(canonical({ type: "live.pong", nonce: msg.nonce, sent_at_ms: msg.sent_at_ms }));
    }
  };
  dcHarness.send(
    canonical({
      type: "binding",
      sig: b64(bindingSig),
      nonce: offer.nonce,
      transport: "p2p",
      device_id: deviceId,
      campaign_id: "live-check",
      seat_id: seatId,
      window_remaining_ms: 300000,
    }),
  );
  const tBound = await ping;
  const connectMs = tBound - tKnock;
  tPing = Date.now();
  dcConsole.send(canonical({ type: "live.ping", nonce: b64(pingNonce), sent_at_ms: tPing }));
  const tPong = await pong;
  const roundTripMs = tPong - tPing;

  const pairTypes = new Set([
    ...candidateTypes(offerSdp),
    ...candidateTypes(answerSdp),
  ]);
  const selected = (await selectedPairType(pcConsole)) || (await selectedPairType(pcHarness));
  const pairList = [...pairTypes].sort().join(",") || "none";
  out("bound", { connect_ms: connectMs, round_trip_ms: roundTripMs, pair_types: pairList, selected_pair_type: selected });

  // Clean close: bye over the signalling sockets, then close peers.
  try {
    sessionConsole.send(canonical({ type: "bye", room: sessionRoom, reason: "controller_closed" }));
    presenceConsole.send(canonical({ type: "bye", room: presenceRoom, device_id: deviceId, reason: "controller_closed" }));
  } catch {}
  for (const pc of [pcConsole, pcHarness]) {
    try {
      pc.close();
    } catch {}
  }
  for (const ws of [sessionConsole, sessionHarness, presenceConsole, presenceHarness]) {
    try {
      ws.close();
    } catch {}
  }

  console.log(
    `LIVE relay_host=${new URL(base).host} connect_ms=${connectMs} round_trip_ms=${roundTripMs} pair_types=${pairList}` +
      `${selected ? ` selected_pair_type=${selected}` : ""} ice_entries=${ice.entries} ice_turn=${ice.turn} ice_source=${ice.source}`,
  );
  console.log(
    `RESULT: LIVE PASS connect_ms=${connectMs} round_trip_ms=${roundTripMs} pair_types=${pairList}` +
      `${selected ? ` selected_pair_type=${selected}` : ""} ice_entries=${ice.entries} ice_turn=${ice.turn}`,
  );
  process.exit(0);
}

const watchdog = setTimeout(() => {
  fail("timeout");
}, Math.max(5000, TIMEOUT_MS));
watchdog.unref?.();

main().catch((e) => {
  fail(String(e && e.message ? e.message : e));
});
