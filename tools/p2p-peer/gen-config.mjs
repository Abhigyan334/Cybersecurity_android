#!/usr/bin/env node
// D82/D87/D89 (Slice 17/18): generates the per-run identities for the p2p-control job.
//   <peerOut>          peer identities for tools/p2p-peer/peer.mjs (negative-case driver)
//   <peerSignallingUrl> ws://127.0.0.1:<port>/signal (runner side)
// The peer seat key pair is enrolled on the harness through the Settings paste field (the
// CI script types the printed base32 display string and two approver ids). The browser seat
// key is generated in the page; no seed or key ever comes from the repository.
// The room id v2 is derived per arm window from the arm code (shown on the harness) and the
// seat public key; the arm code is never written to an artifact.
import * as crypto from "node:crypto";
import * as fs from "node:fs";

const [, , peerOut, peerSignallingUrl] = process.argv;
if (!peerOut || !peerSignallingUrl) {
  console.error("usage: gen-config.mjs <peer-config-out> <peer-signalling-url>");
  process.exit(2);
}

function ed25519() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const seed = Buffer.from(privateKey.export({ type: "pkcs8", format: "der" })).subarray(16, 48);
  const pub = Buffer.from(publicKey.export({ type: "spki", format: "der" })).subarray(12, 44);
  return { seed, pub };
}

const U = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
function base32Upper(buf) {
  let out = "";
  let bits = 0;
  let value = 0;
  for (const b of buf) {
    value = (value << 8) | b;
    bits += 8;
    while (bits >= 5) {
      bits -= 5;
      out += U[(value >>> bits) & 31];
    }
  }
  if (bits > 0) out += U[(value << (5 - bits)) & 31];
  return out;
}

function seatDisplay(pub) {
  const key = base32Upper(pub);
  const digest = crypto.createHash("sha256").update("ldah/seat-key/v1" + key, "utf8").digest();
  const value = ((digest[0] & 0xff) << 12) | ((digest[1] & 0xff) << 4) | ((digest[2] & 0xff) >> 4);
  let chk = "";
  for (let i = 3; i >= 0; i--) chk += U[(value >>> (i * 5)) & 31];
  return key + "-" + chk;
}

function seatId(pub) {
  return "seat-" + crypto.createHash("sha256").update(Buffer.concat([Buffer.from("ldah/seat-id/v1", "utf8"), pub])).digest("hex").slice(0, 16);
}

const seat = ed25519(); // enrolled peer seat (negative-case driver): signs knock and answers
const rogue = ed25519(); // unenrolled key used for the wrong-key and knock-flood cases
const peerConfig = {
  signalling_url: peerSignallingUrl,
  seat_id: seatId(seat.pub),
  seat_display: seatDisplay(seat.pub),
  seat_seed: seat.seed.toString("base64"),
  seat_public_key: seat.pub.toString("base64"),
  rogue_seed: rogue.seed.toString("base64"),
  device_id: "emulator-5554",
  campaign_id: "campaign-ci",
};
fs.writeFileSync(peerOut, JSON.stringify(peerConfig));
fs.chmodSync(peerOut, 0o600);
console.log(`PEER_SEAT_ID=${peerConfig.seat_id}`);
console.log(`PEER_SEAT_DISPLAY=${peerConfig.seat_display}`);
