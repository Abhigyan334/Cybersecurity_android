#!/usr/bin/env node
// D82 (Slice 17): generates the per-run P2P identities and config files for the p2p-control
// job. Outputs:
//   <harnessOut>  files/p2p/config.json content for the debug harness (keys are per-run only)
//   <peerOut>     peer identities and room id for tools/p2p-peer/peer.mjs
// Nothing printed here is used by release builds; no provider URL, key or token is in the repo.
import * as crypto from "node:crypto";
import * as fs from "node:fs";

const [, , harnessOut, peerOut, harnessSignallingUrl, peerSignallingUrl, armMsArg] = process.argv;
if (!harnessOut || !peerOut || !harnessSignallingUrl || !peerSignallingUrl) {
  console.error("usage: gen-config.mjs <harness-config-out> <peer-config-out> <harness-signalling-url> <peer-signalling-url> [arm-ms]");
  process.exit(2);
}
const armMs = Number(armMsArg || 15000);

function ed25519() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const seed = Buffer.from(privateKey.export({ type: "pkcs8", format: "der" })).subarray(16, 48);
  const pub = Buffer.from(publicKey.export({ type: "spki", format: "der" })).subarray(12, 44);
  return { seed, pub };
}

function base32Lower(buf) {
  const alphabet = "abcdefghijklmnopqrstuvwxyz234567";
  let out = "";
  let bits = 0;
  let value = 0;
  for (const b of buf) {
    value = (value << 8) | b;
    bits += 8;
    while (bits >= 5) {
      bits -= 5;
      out += alphabet[(value >>> bits) & 31];
    }
  }
  if (bits > 0) out += alphabet[(value << (5 - bits)) & 31];
  return out;
}

const seat = ed25519(); // enrolled controller seat key (signs knock, answer binding, envelopes)
const harness = ed25519(); // harness identity key (signs the binding on the data channel)
const rogue = ed25519(); // unenrolled key used only for the unknown-knocker negative case
const seatSecret = crypto.randomBytes(32);
const okm = Buffer.from(crypto.hkdfSync("sha256", seatSecret, Buffer.alloc(32), Buffer.from("ldah/p2p/room/v1"), 16));
const room = base32Lower(okm);
const token = "ci-" + crypto.randomBytes(12).toString("hex");

const harnessConfig = {
  signalling_url: harnessSignallingUrl,
  signalling_token: token,
  seat_id: "seat-ci",
  seat_secret: seatSecret.toString("base64"),
  seat_public_key: seat.pub.toString("base64"),
  harness_identity_seed: harness.seed.toString("base64"),
  harness_public_key: harness.pub.toString("base64"),
  ice_servers: [],
  device_id: "emulator-5554",
  campaign_id: "campaign-ci",
  arm_window_ms: armMs,
};
const peerConfig = {
  signalling_url: peerSignallingUrl,
  signalling_token: token,
  room,
  seat_id: "seat-ci",
  seat_secret: seatSecret.toString("base64"),
  seat_seed: seat.seed.toString("base64"),
  seat_public_key: seat.pub.toString("base64"),
  harness_public_key: harness.pub.toString("base64"),
  rogue_seed: rogue.seed.toString("base64"),
  device_id: "emulator-5554",
  campaign_id: "campaign-ci",
};
if (room.length !== 26) { console.error("room id length is not 26"); process.exit(1); }
fs.writeFileSync(harnessOut, JSON.stringify(harnessConfig));
fs.writeFileSync(peerOut, JSON.stringify(peerConfig));
fs.chmodSync(peerOut, 0o600);
console.log(`room_id=${room} harness_config=${harnessOut} peer_config=${peerOut}`);
