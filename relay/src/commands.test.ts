// D59: operator command API validation, options hash and signed input envelope.
import * as crypto from "node:crypto";
import assert from "node:assert/strict";
import test from "node:test";
import { buildEnvelope, commandMessage, signEnvelope } from "./protocol";
import { INPUT_FAMILY_WIRE, inputOptionsHash, validateInputCommand } from "./commands";
import { canonical } from "./jcs";

test("input command validation accepts tap, swipe and key with exact args", () => {
  const tap = validateInputCommand({ family: "input", action: "tap", args: { x: 540, y: 960 } });
  assert.deepEqual(tap, { ok: true, action: "tap", args: { x: 540, y: 960 } });

  const swipe = validateInputCommand({
    family: "input",
    action: "swipe",
    args: { x1: 100, y1: 900, x2: 100, y2: 300, duration_ms: 300 },
  });
  assert.equal(swipe.ok, true);

  const key = validateInputCommand({ family: "input", action: "key", args: { key: "back" } });
  assert.deepEqual(key, { ok: true, action: "key", args: { key: "back" } });
});

test("input command validation rejects bad family, action and args", () => {
  const bad: unknown[] = [
    null,
    [],
    { family: "session", action: "tap", args: { x: 1, y: 2 } },
    { family: "input", action: "pinch", args: {} },
    { family: "input", action: "tap", args: { x: 1 } },
    { family: "input", action: "tap", args: { x: 1.5, y: 2 } },
    { family: "input", action: "tap", args: { x: -1, y: 2 } },
    { family: "input", action: "tap", args: { x: 1, y: 2, z: 3 } },
    { family: "input", action: "swipe", args: { x1: 1, y1: 2, x2: 3, y2: 4 } },
    { family: "input", action: "swipe", args: { x1: 1, y1: 2, x2: 3, y2: 4, duration_ms: 70000 } },
    { family: "input", action: "key", args: { key: "menu" } },
    { family: "input", action: "tap", args: { x: 1, y: 2 }, extra: true },
  ];
  for (const body of bad) {
    const result = validateInputCommand(body as Parameters<typeof validateInputCommand>[0]);
    assert.equal(result.ok, false, JSON.stringify(body));
  }
});

test("input options hash follows D28 and matches the harness rule", () => {
  const args = { x: 540, y: 960 };
  assert.equal(inputOptionsHash(args), inputOptionsHash({ y: 960, x: 540 }));
  assert.equal(
    inputOptionsHash(args),
    crypto.createHash("sha256").update(Buffer.from('{"x":540,"y":960}', "utf8")).digest("hex"),
  );
  assert.match(inputOptionsHash(args), /^[0-9a-f]{64}$/);
});

test("signed input.tap envelope verifies over canonical JSON", () => {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  const args = { x: 540, y: 960 };
  const envelope = buildEnvelope({
    command: "input.tap",
    commandFamily: INPUT_FAMILY_WIRE,
    deviceId: "emulator-5554",
    campaignId: "campaign-ci",
    sessionId: "11111111-1111-4111-8111-111111111111",
    params: args,
    optionsHash: inputOptionsHash(args),
    signingKeyId: "relay-ci-1",
    commandId: "22222222-2222-4222-8222-222222222222",
  });
  const signature = Buffer.from(signEnvelope(envelope, privateKey), "base64");
  assert.equal(crypto.verify(null, Buffer.from(canonical(envelope), "utf8"), publicKey, signature), true);
  const msg = JSON.parse(commandMessage(envelope, privateKey)) as { type: string; envelope: Record<string, unknown> };
  assert.equal(msg.type, "command");
  assert.equal(msg.envelope["command"], "input.tap");
  assert.equal(msg.envelope["command_family"], "input_automation");
});
