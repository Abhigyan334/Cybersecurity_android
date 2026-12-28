// D87/D88 (Slice 18): pure logic of the LDAH static console. No DOM, no network, no secrets:
// base32, seat key display/checksum, per-arm code parsing, room id v2, canonical JSON,
// knock / binding transcripts and envelope creation. Usable from the page and from Node
// (tools/p2p-console/core-check.mjs cross-checks it against the Kotlin test vectors).
(function (root) {
  "use strict";

  const B32_LOWER = "abcdefghijklmnopqrstuvwxyz234567";
  const B32_UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  const PROTOCOL_ID = "ldah/p2p/1";
  const ROOM_INFO = "ldah/p2p/room/v2";
  const SEAT_PREFIX = "ldah/seat-key/v1";
  const SEAT_ID_PREFIX = "ldah/seat-id/v1";
  const HARNESS_PROOF_PREFIX = "ldah/p2p/harness/v1";
  // D105-D107 (Slice 22): presence room, unattended session room v3, presence knock.
  const PRESENCE_INFO = "ldah/presence/v1";
  const ROOM_V3_INFO = "ldah/p2p/room/v3";
  const PRESENCE_KNOCK_PREFIX = "ldah/p2p/1|knock/presence/v1";
  const PRESENCE_PROTOCOL = "ldah/presence/1";
  const ROSTER_GREY_MS = 90000;
  const ROSTER_REMOVE_MS = 900000;
  const ARC = root.nacl;

  function utf8(s) {
    return new TextEncoder().encode(s);
  }
  // D127 (Slice 25): ICE configuration from the operator. Absent/empty -> one public STUN
  // entry. The same shape as provisioning `ice_servers`: [{urls, username?, credential?}].
  // Credentials are only used in the peer connection; they are never logged by this page.
  const DEFAULT_ICE_SERVERS = Object.freeze([
    Object.freeze({ urls: Object.freeze(["stun:stun.cloudflare.com:3478"]) }),
  ]);
  const ICE_SCHEMES = ["stun", "stuns", "turn", "turns"];

  function parseIceServers(input) {
    if (input === undefined || input === null) {
      const servers = DEFAULT_ICE_SERVERS.map((s) => ({ urls: s.urls.slice() }));
      return { ok: true, servers, entries: servers.length, turn: false, default: true, error: null };
    }
    if (typeof input === "string") {
      const text = input.trim();
      if (!text) return parseIceServers(null);
      let parsed;
      try {
        parsed = JSON.parse(text);
      } catch {
        return { ok: false, error: "ICE servers must be valid JSON" };
      }
      input = parsed;
    }
    if (!Array.isArray(input) || input.length === 0 || input.length > 8) {
      return { ok: false, error: "ICE servers must be a non-empty array of at most 8 entries" };
    }
    const servers = [];
    let turn = false;
    for (const item of input) {
      if (!item || typeof item !== "object" || Array.isArray(item)) {
        return { ok: false, error: "each ICE server must be an object" };
      }
      const rawUrls = item.urls;
      const urls = typeof rawUrls === "string" ? [rawUrls] : Array.isArray(rawUrls) ? rawUrls : null;
      if (!urls || urls.length === 0 || urls.some((u) => typeof u !== "string")) {
        return { ok: false, error: "each ICE server needs urls (a string or an array of strings)" };
      }
      if (urls.length > 8) return { ok: false, error: "at most 8 urls per ICE server" };
      const clean = [];
      for (const raw of urls) {
        const url = raw.trim();
        const m = /^([a-z]+):([^\s]+)$/.exec(url);
        if (!m || !ICE_SCHEMES.includes(m[1]) || url.length > 256) {
          return { ok: false, error: "ICE server URL must use stun, stuns, turn or turns and be at most 256 characters" };
        }
        if (m[1] === "turn" || m[1] === "turns") turn = true;
        clean.push(url);
      }
      const server = { urls: clean };
      for (const key of ["username", "credential"]) {
        if (item[key] !== undefined && item[key] !== null) {
          if (typeof item[key] !== "string" || item[key].length > 512) {
            return { ok: false, error: key + " must be a string of at most 512 characters" };
          }
          server[key] = item[key];
        }
      }
      servers.push(server);
    }
    return { ok: true, servers, entries: servers.length, turn, default: false, error: null };
  }

  function b64(bytes) {
    let s = "";
    for (const b of bytes) s += String.fromCharCode(b);
    return btoa(s);
  }
  function unb64(text) {
    const s = atob(text);
    const out = new Uint8Array(s.length);
    for (let i = 0; i < s.length; i++) out[i] = s.charCodeAt(i);
    return out;
  }
  function hex(bytes) {
    return Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
  }
  function concat(...parts) {
    let n = 0;
    for (const p of parts) n += p.length;
    const out = new Uint8Array(n);
    let o = 0;
    for (const p of parts) {
      out.set(p, o);
      o += p.length;
    }
    return out;
  }
  function equalBytes(a, b) {
    if (!a || !b || a.length !== b.length) return false;
    let d = 0;
    for (let i = 0; i < a.length; i++) d |= a[i] ^ b[i];
    return d === 0;
  }

  // ---------------------------------------------------------------- base32

  function base32Encode(data, alphabet) {
    const alpha = alphabet || B32_LOWER;
    let out = "";
    let buffer = 0;
    let bits = 0;
    for (const byte of data) {
      buffer = (buffer << 8) | (byte & 0xff);
      bits += 8;
      while (bits >= 5) {
        bits -= 5;
        out += alpha[(buffer >> bits) & 31];
      }
    }
    if (bits > 0) out += alpha[(buffer << (5 - bits)) & 31];
    return out;
  }

  function base32DecodePartial(text, alphabet) {
    const alpha = alphabet || B32_LOWER;
    const out = [];
    let buffer = 0;
    let bits = 0;
    for (const ch of text) {
      const v = alpha.indexOf(ch);
      if (v < 0) return null;
      buffer = (buffer << 5) | v;
      bits += 5;
      if (bits >= 8) {
        bits -= 8;
        out.push((buffer >> bits) & 0xff);
      }
    }
    const trailingBits = bits > 0 ? buffer & ((1 << bits) - 1) : 0;
    return { bytes: new Uint8Array(out), trailingBits, trailingCount: bits };
  }

  function base32Decode(text, alphabet) {
    const d = base32DecodePartial(text, alphabet);
    if (!d) return null;
    if (d.trailingCount > 0 && d.trailingBits !== 0) return null;
    return d.bytes;
  }

  // ---------------------------------------------------------------- hashing

  async function sha256(bytes) {
    const digest = await crypto.subtle.digest("SHA-256", bytes);
    return new Uint8Array(digest);
  }

  async function hmacSha256(key, data) {
    const k = await crypto.subtle.importKey("raw", key, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
    return new Uint8Array(await crypto.subtle.sign("HMAC", k, data));
  }

  // RFC 5869 HKDF with HMAC-SHA-256 (extract + expand), built on subtle HMAC.
  async function hkdfSha256(ikm, info, length) {
    const prk = await hmacSha256(new Uint8Array(32), ikm);
    const out = new Uint8Array(length);
    let previous = new Uint8Array(0);
    let counter = 1;
    let offset = 0;
    while (offset < length) {
      const input = concat(previous, info, new Uint8Array([counter]));
      previous = await hmacSha256(prk, input);
      const take = Math.min(previous.length, length - offset);
      out.set(previous.subarray(0, take), offset);
      offset += take;
      counter += 1;
    }
    return out;
  }

  // ---------------------------------------------------------------- seat key (D87)

  function seatKeyBase32(publicKey) {
    return base32Encode(publicKey, B32_UPPER);
  }

  async function seatChecksum(keyBase32) {
    const d = await sha256(utf8(SEAT_PREFIX + keyBase32));
    const value = ((d[0] & 0xff) << 12) | ((d[1] & 0xff) << 4) | ((d[2] & 0xff) >> 4);
    let out = "";
    for (let i = 3; i >= 0; i--) out += B32_UPPER[(value >> (i * 5)) & 31];
    return out;
  }

  async function seatDisplay(publicKey) {
    const key = seatKeyBase32(publicKey);
    return key + "-" + (await seatChecksum(key));
  }

  async function seatId(publicKey) {
    const d = await sha256(concat(utf8(SEAT_ID_PREFIX), publicKey));
    return "seat-" + hex(d).slice(0, 16);
  }

  async function seatFingerprint(publicKey) {
    return hex(await sha256(publicKey)).slice(0, 8);
  }

  async function parseSeatDisplay(input) {
    const compact = String(input || "").trim().toUpperCase().replace(/[\s]+/g, "");
    const sep = compact.lastIndexOf("-");
    let key;
    let chk;
    if (sep >= 0) {
      key = compact.slice(0, sep).split("-").join("");
      chk = compact.slice(sep + 1);
    } else if (compact.length === 56) {
      key = compact.slice(0, 52);
      chk = compact.slice(52);
    } else {
      return null;
    }
    if (!/^[A-Z2-7]{52}$/.test(key) || !/^[A-Z2-7]{4}$/.test(chk)) return null;
    const pub = base32Decode(key, B32_UPPER);
    if (!pub || pub.length !== 32 || seatKeyBase32(pub) !== key) return null;
    if ((await seatChecksum(key)) !== chk) return null;
    return { publicKey: pub, keyBase32: key, checksum: chk };
  }

  // ---------------------------------------------------------------- arm code (D84)

  function armCodeParse(input) {
    const normalized = String(input || "").trim().toLowerCase().split("-").join("").split(" ").join("");
    if (!/^[a-z2-7]{12}$/.test(normalized)) return null;
    const d = base32DecodePartial(normalized, B32_LOWER);
    if (!d || d.bytes.length !== 7 || d.trailingCount !== 4) return null;
    const raw = new Uint8Array(8);
    raw.set(d.bytes, 0);
    raw[7] = (d.trailingBits & 0x0f) << 4;
    if (base32Encode(raw, B32_LOWER).slice(0, 12) !== normalized) return null;
    return { code: normalized, bytes: raw };
  }

  function armCodeDisplay(code) {
    const u = String(code || "").toUpperCase();
    return u.slice(0, 4) + "-" + u.slice(4, 8) + "-" + u.slice(8, 12);
  }

  // ---------------------------------------------------------------- room / transcripts (D84/D77)

  async function roomId(armCodeBytes, seatPublicKey) {
    const okm = await hkdfSha256(concat(armCodeBytes, seatPublicKey), utf8(ROOM_INFO), 16);
    return base32Encode(okm, B32_LOWER);
  }

  async function armProof(armCodeBytes, harnessPublicKey, room) {
    return hmacSha256(armCodeBytes, concat(utf8(HARNESS_PROOF_PREFIX), harnessPublicKey, utf8(room)));
  }

  function sessionTranscript(protocolId, ownFingerprint, peerFingerprint, nonce) {
    return concat(utf8(protocolId), utf8(ownFingerprint), utf8(peerFingerprint), nonce);
  }

  function knockTranscript(room, knockNonce) {
    return concat(utf8(PROTOCOL_ID + "|knock|" + room), knockNonce);
  }

  // ---------------------------------------------------------------- presence (D105-D107, Slice 22)

  function inventoryIdBytes(inventoryId) {
    const text = String(inventoryId || "").trim().toLowerCase();
    if (!/^[a-z2-7]{26}$/.test(text)) return null;
    const bytes = base32Decode(text, B32_LOWER);
    if (!bytes || bytes.length !== 16) return null;
    if (base32Encode(bytes, B32_LOWER) !== text) return null;
    return bytes;
  }

  async function presenceRoom(inventoryId) {
    const bytes = inventoryIdBytes(inventoryId);
    if (!bytes) throw new Error("inventory id invalid (26 lowercase base32 characters)");
    return base32Encode(await hkdfSha256(bytes, utf8(PRESENCE_INFO), 16), B32_LOWER);
  }

  async function sessionRoomV3(inventoryId, deviceId) {
    const bytes = inventoryIdBytes(inventoryId);
    if (!bytes) throw new Error("inventory id invalid (26 lowercase base32 characters)");
    if (!/^[0-9a-f]{8}$/.test(String(deviceId || ""))) throw new Error("device id invalid");
    return base32Encode(await hkdfSha256(concat(bytes, utf8(deviceId)), utf8(ROOM_V3_INFO), 16), B32_LOWER);
  }

  async function deviceIdForPublicKey(publicKey) {
    return hex(await sha256(publicKey)).slice(0, 8);
  }

  function presenceKnockTranscript(presenceRoomId, deviceId, nonce) {
    return concat(utf8(PRESENCE_KNOCK_PREFIX + "|" + presenceRoomId + "|" + deviceId), nonce);
  }

  function clampWindowMinutes(value) {
    const w = Math.trunc(Number(value));
    if (!isFinite(w)) return 5;
    return Math.min(30, Math.max(1, w));
  }

  async function buildPresenceKnock(seed, seatIdValue, presenceRoomId, deviceId, windowMin, nonce) {
    const n = nonce || crypto.getRandomValues(new Uint8Array(16));
    const sig = sign(seed, presenceKnockTranscript(presenceRoomId, deviceId, n));
    return {
      type: "knock",
      room: presenceRoomId,
      device_id: deviceId,
      seat_id: seatIdValue,
      window_min: clampWindowMinutes(windowMin),
      nonce: b64(n),
      sig: b64(sig),
    };
  }

  // D107: roster view: most recent first; grey after 90 s, removed after 15 min.
  function rosterEntries(entries, nowMs) {
    const now = typeof nowMs === "number" ? nowMs : Date.now();
    const out = [];
    for (const [id, e] of Object.entries(entries || {})) {
      const age = Math.max(0, now - e.lastSeenMs);
      if (age > ROSTER_REMOVE_MS) continue;
      out.push({
        device_id: id,
        state: e.state === "busy" ? "busy" : "idle",
        last_seen_ms: e.lastSeenMs,
        age_ms: age,
        stale: age > ROSTER_GREY_MS,
      });
    }
    out.sort((a, b) => b.last_seen_ms - a.last_seen_ms || (a.device_id < b.device_id ? -1 : 1));
    return out;
  }

  function fingerprintFromSdp(sdp) {
    const lines = String(sdp || "").split(/\r?\n/);
    for (const line of lines) {
      const t = line.trim();
      if (!t.startsWith("a=fingerprint:")) continue;
      const value = t.slice("a=fingerprint:".length).trim();
      const sp = value.indexOf(" ");
      if (sp <= 0) continue;
      if (value.slice(0, sp).trim().toLowerCase() !== "sha-256") continue;
      const fp = value.slice(sp + 1).trim().replace(/:/g, "").replace(/\s/g, "").toLowerCase();
      if (/^[0-9a-f]{64}$/.test(fp)) return fp;
    }
    return null;
  }

  // ---------------------------------------------------------------- canonical JSON (RFC 8785 subset)

  function canonicalize(v) {
    if (v === null || typeof v !== "object") return JSON.stringify(v);
    if (Array.isArray(v)) return "[" + v.map(canonicalize).join(",") + "]";
    return (
      "{" +
      Object.keys(v)
        .sort()
        .map((k) => JSON.stringify(k) + ":" + canonicalize(v[k]))
        .join(",") +
      "}"
    );
  }

  // ---------------------------------------------------------------- signing / envelopes

  function sign(seed, data) {
    const kp = ARC.sign.keyPair.fromSeed(seed);
    return ARC.sign.detached(data, kp.secretKey);
  }
  function verify(publicKey, data, signature) {
    try {
      return ARC.sign.detached.verify(data, signature, publicKey);
    } catch {
      return false;
    }
  }

  async function buildKnock(seed, seatIdValue, room, nonce) {
    const n = nonce || crypto.getRandomValues(new Uint8Array(16));
    const sig = sign(seed, knockTranscript(room, n));
    return { type: "knock", room, seat_id: seatIdValue, nonce: b64(n), sig: b64(sig) };
  }

  async function makeEnvelope(opts) {
    const now = opts.nowMs || Date.now();
    const params = opts.params || {};
    const optionsHash = hex(await sha256(utf8(canonicalize(params))));
    const env = {
      envelope_version: 1,
      command_id: opts.commandId || crypto.randomUUID(),
      command: opts.command,
      command_family: opts.family,
      device_id: opts.deviceId,
      campaign_id: opts.campaignId,
      session_id: opts.sessionId,
      params,
      options_hash: optionsHash,
      issued_at: new Date(now).toISOString(),
      expires_at: new Date(now + 60000).toISOString(),
      operator_id: null,
      seat_id: opts.seatId || null,
      approval_refs: opts.approvalRefs || [],
      signing_key_id: opts.signingKeyId || "seat-browser",
      transport: "p2p",
    };
    const sig = sign(opts.seed, utf8(canonicalize(env)));
    return {
      commandId: env.command_id,
      message: canonicalize({ type: "command", envelope: env, signature: b64(sig) }),
    };
  }

  root.LdahCore = {
    B32_LOWER,
    B32_UPPER,
    PROTOCOL_ID,
    utf8,
    b64,
    unb64,
    hex,
    concat,
    equalBytes,
    base32Encode,
    base32Decode,
    sha256,
    hmacSha256,
    hkdfSha256,
    seatKeyBase32,
    seatChecksum,
    seatDisplay,
    seatId,
    seatFingerprint,
    parseSeatDisplay,
    armCodeParse,
    armCodeDisplay,
    roomId,
    inventoryIdBytes,
    presenceRoom,
    sessionRoomV3,
    deviceIdForPublicKey,
    presenceKnockTranscript,
    clampWindowMinutes,
    buildPresenceKnock,
    rosterEntries,
    PRESENCE_PROTOCOL,
    ROSTER_GREY_MS,
    ROSTER_REMOVE_MS,
    armProof,
    DEFAULT_ICE_SERVERS,
    parseIceServers,
    sessionTranscript,
    knockTranscript,
    fingerprintFromSdp,
    canonicalize,
    sign,
    verify,
    buildKnock,
    makeEnvelope,
  };
})(typeof window !== "undefined" ? window : globalThis);
