// Local unit tests for the relay helpers (node --test). Not part of the Android build.
import * as crypto from "node:crypto";
import assert from "node:assert/strict";
import test from "node:test";
import { canonical, sha256Hex, type Json } from "./jcs";
import {
  buildEnvelope,
  commandMessage,
  signEnvelope,
  spkiBase64,
  tunnelOptions,
  tunnelOptionsHash,
} from "./protocol";
import { acceptKey } from "./ws";

test("jcs sorts keys and prints no whitespace", () => {
  const value: Json = { b: 1, a: [true, null, "x"], c: { z: 2, y: "é" } };
  assert.equal(canonical(value), '{"a":[true,null,"x"],"b":1,"c":{"y":"é","z":2}}');
});

test("tunnel options hash follows D28 shape and is stable", () => {
  assert.deepEqual(tunnelOptions(5555), {
    args: ["connect", "127.0.0.1:5555"],
    scrcpy_server_version: "none",
  });
  assert.equal(
    tunnelOptionsHash(5555),
    sha256Hex('{"args":["connect","127.0.0.1:5555"],"scrcpy_server_version":"none"}'),
  );
  assert.match(tunnelOptionsHash(5555), /^[0-9a-f]{64}$/);
});

test("envelope signature verifies over canonical JSON without the signature", () => {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const envelope = buildEnvelope({
    command: "tunnel.open",
    commandFamily: "session",
    deviceId: "emulator-5554",
    campaignId: "campaign-ci",
    sessionId: "11111111-1111-4111-8111-111111111111",
    params: { device_port: 5555 },
    optionsHash: tunnelOptionsHash(5555),
    signingKeyId: "relay-ci-1",
    commandId: "22222222-2222-4222-8222-222222222222",
    nowMs: Date.UTC(2026, 0, 1, 0, 0, 0),
  });
  const signature = Buffer.from(signEnvelope(envelope, privateKey), "base64");
  const message = Buffer.from(canonical(envelope), "utf8");
  assert.equal(crypto.verify(null, message, publicKey, signature), true);

  // A changed field breaks verification.
  const tampered = { ...envelope, params: { device_port: 5556 } };
  assert.equal(crypto.verify(null, Buffer.from(canonical(tampered), "utf8"), publicKey, signature), false);

  // commandMessage carries the envelope and signature as separate fields.
  const msg = JSON.parse(commandMessage(envelope, privateKey)) as Record<string, Json>;
  assert.equal(msg["type"], "command");
  assert.deepEqual(msg["envelope"], envelope);
  assert.equal(typeof msg["signature"], "string");
  assert.ok(spkiBase64(publicKey).length > 0);
});

test("websocket accept key matches the RFC 6455 example", () => {
  assert.equal(acceptKey("dGhlIHNhbXBsZSBub25jZQ=="), "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=");
});
