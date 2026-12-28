#!/usr/bin/env node
// D88 (Slice 18): cross-checks the vendored pure-JS Ed25519 (TweetNaCl 1.0.3) and the console
// core logic against the same test vectors the Kotlin Ed25519Pure and p2p tests use.
// Runs in Node (no browser): node tools/p2p-console/core-check.mjs
import * as crypto from "node:crypto";
import * as fs from "node:fs";
import * as vm from "node:vm";

const root = { crypto: globalThis.crypto, TextEncoder, TextDecoder, btoa, atob, Uint8Array, ArrayBuffer };
root.window = undefined;
// TweetNaCl UMD (vendor) + console core into one context.
const ctx = vm.createContext({
  crypto: globalThis.crypto,
  btoa: (s) => Buffer.from(s, "binary").toString("base64"),
  atob: (s) => Buffer.from(s, "base64").toString("binary"),
  console,
});
const RealmU8 = vm.runInContext("Uint8Array", ctx);
function u8(buf) {
  const a = new RealmU8(buf.length);
  a.set(buf);
  return a;
}
ctx.TextEncoder = class {
  encode(s) {
    return u8(Buffer.from(String(s), "utf8"));
  }
};
ctx.TextDecoder = class {
  decode(b) {
    return Buffer.from(b).toString("utf8");
  }
};
ctx.self = ctx;
vm.runInContext(fs.readFileSync(new URL("../../web/vendor/tweetnacl.min.js", import.meta.url), "utf8"), ctx);
ctx.nacl = ctx.self.nacl;
vm.runInContext(fs.readFileSync(new URL("../../web/console-core.js", import.meta.url), "utf8"), ctx);
const C = ctx.LdahCore;

function hexToBytes(h) {
  return u8(Buffer.from(h, "hex"));
}
function hexOf(b) {
  return Buffer.from(b).toString("hex");
}
function eq(a, b, label) {
  if (a !== b) {
    console.error(`FAIL ${label}: ${a} != ${b}`);
    process.exit(1);
  }
  console.log(`ok ${label}`);
}

// RFC 8032 test vector 1 (same as TransportCoreTest / Ed25519VerifyTest in Kotlin).
const seed = hexToBytes("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60");
const pub = ctx.nacl.sign.keyPair.fromSeed(seed).publicKey;
eq(hexOf(pub), "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "ed25519 public key vector 1");
const sig = C.sign(seed, u8([]));
eq(
  hexOf(sig),
  "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
    "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
  "ed25519 signature vector 1",
);
if (!C.verify(pub, u8([]), sig)) {
  console.error("FAIL ed25519 verify");
  process.exit(1);
}
console.log("ok ed25519 verify");

// D84 arm code + room id v2 vectors (Kotlin ArmCodeTest / TransportCoreTest).
const armBytes = hexToBytes("123456789abcdef0");
const arm = C.armCodeParse("ci2fm6e2xtpp");
if (!arm) {
  console.error("FAIL arm code parse");
  process.exit(1);
}
eq(hexOf(arm.bytes), "123456789abcdef0", "arm code bytes");
const seatPub = u8(Buffer.from("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f", "hex"));
eq(await C.roomId(arm.bytes, seatPub), "v6zibekypqsb3qq4lo24fgyj7a", "room id v2 vector");
eq(await C.roomId(u8(new Array(8).fill(0)), u8(new Array(32).fill(0))), "fl7tmdzuexnrc4xaypmolj5mbe", "room id v2 zero vector");

// D87 seat display / checksum / seat id vectors.
eq(C.seatKeyBase32(seatPub), "AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQTCQKRMFYYDENBWHA5DYPQ", "seat key base32");
eq(await C.seatDisplay(seatPub), "AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQTCQKRMFYYDENBWHA5DYPQ-P3A3", "seat display");
eq(await C.seatId(seatPub), "seat-07c44cfc9b9cfdcf", "seat id");
eq(await C.seatFingerprint(seatPub), "630dcd29", "seat fingerprint");

// D87 parse: wrong checksum must fail.
const parsed = await C.parseSeatDisplay("AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQTCQKRMFYYDENBWHA5DYPQ-P3A3");
if (!parsed || hexOf(parsed.publicKey) !== hexOf(seatPub)) {
  console.error("FAIL seat display parse");
  process.exit(1);
}
const bad = await C.parseSeatDisplay("AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQTCQKRMFYYDENBWHA5DYPQ-P3A4");
eq(bad, null, "wrong checksum rejected");
console.log("ok seat display parse");

// D84/D87 arm proof vector (Python/contract vector).
const room = await C.roomId(arm.bytes, seatPub);
const hp = u8(new Array(32).fill(0xaa));
eq(
  hexOf(await C.armProof(arm.bytes, hp, room)),
  "d57536d2504c4f90cbe5e6b799234ee091969b3409cac2e9dada76a9f3f976c6",
  "harness arm proof vector",
);

// Canonical JSON matches Kotlin RFC 8785 output for a sample envelope.
eq(
  C.canonicalize({ b: 1, a: [true, null, "x"], c: { z: "1", y: 2 } }),
  '{"a":[true,null,"x"],"b":1,"c":{"y":2,"z":"1"}}',
  "canonical json",
);

// Envelope signature over canonical JSON verifies with the Node crypto Ed25519 implementation.
const env = await C.makeEnvelope({
  seed,
  seatId: "seat-test",
  deviceId: "emulator-5554",
  campaignId: "campaign-ci",
  command: "state.get",
  family: "state_inventory",
  params: {},
  sessionId: "s1",
  nowMs: 1893456000000,
});
const msg = JSON.parse(env.message);
const spki = Buffer.concat([Buffer.from("302a300506032b6570032100", "hex"), Buffer.from(pub)]);
const key = crypto.createPublicKey({ key: spki, format: "der", type: "spki" });
const ok = crypto.verify(null, Buffer.from(C.canonicalize(msg.envelope), "utf8"), key, Buffer.from(msg.signature, "base64"));
if (!ok) {
  console.error("FAIL envelope signature cross-check with Node crypto");
  process.exit(1);
}
console.log("ok envelope signature cross-check (Node crypto Ed25519)");
// D105-D107 (Slice 22): presence room, room v3, device id and roster vectors.
const invId = "aaaqeayeaudaocajbifqydiob4";
eq(hexOf(C.inventoryIdBytes(invId)), "000102030405060708090a0b0c0d0e0f", "inventory id bytes");
eq(C.inventoryIdBytes("aaaqeayeaudaocajbifqydiob5"), null, "inventory id trailing bits rejected");
eq(await C.presenceRoom(invId), "5r7rph3q2juroempapg4htxl5i", "presence room vector");
const rfcPub = hexToBytes("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
eq(await C.deviceIdForPublicKey(rfcPub), "21fe31df", "presence device id vector");
eq(await C.sessionRoomV3(invId, "21fe31df"), "2vbryrdsfhxuigthedkxw27tfm", "session room v3 vector");
const presenceNonce = u8(new Array(16).fill(0x11));
eq(
  hexOf(C.presenceKnockTranscript("5r7rph3q2juroempapg4htxl5i", "21fe31df", presenceNonce)),
  "6c6461682f7032702f317c6b6e6f636b2f70726573656e63652f76317c3572377270683371326a75726f656d70617067346874786c35697c323166653331646611111111111111111111111111111111",
  "presence knock transcript vector",
);
eq(C.clampWindowMinutes(0), 1, "window minutes clamped low");
eq(C.clampWindowMinutes(99), 30, "window minutes clamped high");
eq(C.clampWindowMinutes(7), 7, "window minutes kept");
const pk = await C.buildPresenceKnock(seed, "seat-test", "5r7rph3q2juroempapg4htxl5i", "21fe31df", 9, presenceNonce);
if (pk.type !== "knock" || pk.device_id !== "21fe31df" || pk.window_min !== 9) {
  console.error("FAIL presence knock frame fields");
  process.exit(1);
}
if (!C.verify(pub, C.presenceKnockTranscript(pk.room, pk.device_id, u8(Buffer.from(pk.nonce, "base64"))), u8(Buffer.from(pk.sig, "base64")))) {
  console.error("FAIL presence knock signature");
  process.exit(1);
}
console.log("ok presence knock signature");
// Roster: most recent first, grey after 90 s, removed after 15 min.
let rosterNow = 1000000;
const entries = {
  aaaaaaaa: { state: "idle", lastSeenMs: rosterNow - 5_000 },
  bbbbbbbb: { state: "busy", lastSeenMs: rosterNow - 100_000 },
  cccccccc: { state: "idle", lastSeenMs: rosterNow - 901_000 },
};
const view = C.rosterEntries(entries, rosterNow);
eq(view.length, 2, "roster removes a device after 15 min");
eq(view[0].device_id, "aaaaaaaa", "roster most recent first");
eq(view[0].stale, false, "fresh device is not grey");
eq(view[1].stale, true, "device is grey after 90 s");
eq(view[1].state, "busy", "roster keeps state");
// D127 (Slice 25): ICE configuration parsing: absent -> one public STUN; custom list kept;
// invalid fails closed. Credentials are kept for the peer connection but never logged.
const iceDefault = C.parseIceServers("");
eq(iceDefault.ok, true, "ice absent ok");
eq(iceDefault.entries, 1, "ice absent entries");
eq(iceDefault.turn, false, "ice absent turn flag");
eq(iceDefault.default, true, "ice absent default flag");
eq(iceDefault.servers[0].urls[0], "stun:stun.cloudflare.com:3478", "ice absent default STUN");
const iceCustom = C.parseIceServers(
  JSON.stringify([
    { urls: "stun:stun.cloudflare.com:3478" },
    { urls: ["turn:turn.example:3478?transport=udp"], username: "u", credential: "c" },
  ]),
);
eq(iceCustom.ok, true, "ice custom ok");
eq(iceCustom.entries, 2, "ice custom entries");
eq(iceCustom.turn, true, "ice custom turn flag");
eq(iceCustom.default, false, "ice custom default flag");
eq(iceCustom.servers[1].credential, "c", "ice custom keeps credential for the peer connection");
for (const bad of ["not json", "[]", JSON.stringify([{ urls: ["http://x"] }]), JSON.stringify([{ urls: [] }])]) {
  if (C.parseIceServers(bad).ok) {
    console.error(`FAIL ice invalid input accepted: ${bad}`);
    process.exit(1);
  }
}
console.log("ok ice invalid inputs fail closed");
console.log("CORE CHECK OK");
