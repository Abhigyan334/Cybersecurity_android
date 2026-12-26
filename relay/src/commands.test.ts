// D59: operator command API validation, options hash and signed input envelope.
import * as crypto from "node:crypto";
import assert from "node:assert/strict";
import test from "node:test";
import { buildEnvelope, commandMessage, signEnvelope } from "./protocol";
import { INPUT_FAMILY_WIRE, inputOptionsHash, validateInputCommand, validateOperatorCommand } from "./commands";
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

test("operator command validation maps the D71 persistence layer and display_mode", () => {
  assert.deepEqual(validateOperatorCommand({ family: "app", action: "display_mode", args: { mode: "hidden" } }), {
    ok: true,
    plan: { command: "app.display_mode", wireFamily: "app_management", args: { mode: "hidden" } },
  });
  assert.equal(validateOperatorCommand({ family: "app", action: "display_mode", args: { mode: "bogus" } }).ok, false);
  assert.deepEqual(validateOperatorCommand({ family: "persistence", action: "privileges", args: {} }), {
    ok: true,
    plan: { command: "persistence.privileges", wireFamily: "persistence", args: {} },
  });
  assert.deepEqual(validateOperatorCommand({ family: "persistence", action: "keepalive", args: {} }), {
    ok: true,
    plan: { command: "persistence.keepalive", wireFamily: "persistence", args: {} },
  });
  assert.deepEqual(validateOperatorCommand({ family: "persistence", action: "guard", args: { budget_ms: 8000, max_blocks: 2 } }), {
    ok: true,
    plan: { command: "persistence.guard", wireFamily: "persistence", args: { budget_ms: 8000, max_blocks: 2 } },
  });
  assert.equal(validateOperatorCommand({ family: "persistence", action: "guard", args: { budget_ms: 100 } }).ok, false);
  assert.deepEqual(validateOperatorCommand({ family: "persistence", action: "disarm", args: {} }), {
    ok: true,
    plan: { command: "persistence.disarm", wireFamily: "persistence", args: {}, destructive: "disarm_persistence" },
  });
  assert.equal(validateOperatorCommand({ family: "persistence", action: "disarm", args: { x: 1 } }).ok, false);
  assert.deepEqual(validateOperatorCommand({ family: "persistence", action: "admin_off", args: {} }), {
    ok: true,
    plan: { command: "persistence.admin_off", wireFamily: "persistence", args: {} },
  });
  assert.equal(validateOperatorCommand({ family: "persistence", action: "admin_off", args: { x: 1 } }).ok, false);
});

test("operator command validation maps state, app and perm requests (D63)", () => {
  const state = validateOperatorCommand({ family: "state", action: "get", args: {} });
  assert.deepEqual(state, {
    ok: true,
    plan: { command: "state.get", wireFamily: "state_inventory", args: {} },
  });
  const list = validateOperatorCommand({ family: "app", action: "list", args: {} });
  assert.deepEqual(list, {
    ok: true,
    plan: { command: "app.list", wireFamily: "app_management", args: {} },
  });
  const action = validateOperatorCommand({
    family: "app",
    action: "action",
    args: { package: "com.example.app", action: "force-stop" },
  });
  assert.deepEqual(action, {
    ok: true,
    plan: {
      command: "app.action",
      wireFamily: "app_management",
      args: { package: "com.example.app", action: "force-stop" },
    },
  });
  const perm = validateOperatorCommand({
    family: "perm",
    action: "action",
    args: { package: "com.example.app", permission: "android.permission.CAMERA", action: "grant" },
  });
  assert.deepEqual(perm, {
    ok: true,
    plan: {
      command: "perm.action",
      wireFamily: "app_management",
      args: { package: "com.example.app", permission: "android.permission.CAMERA", action: "grant" },
    },
  });
  const input = validateOperatorCommand({ family: "input", action: "tap", args: { x: 1, y: 2 } });
  assert.equal(input.ok, true);
  if (input.ok) {
    assert.equal(input.plan.command, "input.tap");
    assert.equal(input.plan.wireFamily, INPUT_FAMILY_WIRE);
  }
});

test("operator command validation rejects unsafe packages and unknown actions (D63)", () => {
  const bad: unknown[] = [
    { family: "state", action: "get", args: { extra: 1 } },
    { family: "state", action: "set", args: {} },
    { family: "app", action: "list", args: { package: "x" } },
    { family: "app", action: "action", args: { package: "com.example; rm -rf /", action: "force-stop" } },
    { family: "app", action: "action", args: { package: "com.example.app", action: "uninstall" } },
    { family: "app", action: "action", args: { package: "nodot", action: "enable" } },
    { family: "app", action: "action", args: { package: "com.example.app", action: "enable", extra: true } },
    { family: "perm", action: "action", args: { package: "com.example.app", permission: "android.permission.CAMERA; id", action: "grant" } },
    { family: "perm", action: "action", args: { package: "com.example.app", permission: "android.permission.CAMERA", action: "reset" } },
    { family: "perm", action: "grant", args: { package: "com.example.app", permission: "android.permission.CAMERA" } },
    { family: "other", action: "x", args: {} },
  ];
  for (const body of bad) {
    const result = validateOperatorCommand(body as Parameters<typeof validateOperatorCommand>[0]);
    assert.equal(result.ok, false, JSON.stringify(body));
  }
});

test("D70: app.install maps to an install plan without a destructive gate", () => {
  const plan = validateOperatorCommand({
    family: "app",
    action: "install",
    args: { apk_id: "11111111-2222-4333-8444-555555555555", package: "dev.ldah.harness" },
  });
  assert.deepEqual(plan, {
    ok: true,
    plan: {
      command: "app.install",
      wireFamily: "app_management",
      args: { apk_id: "11111111-2222-4333-8444-555555555555", package: "dev.ldah.harness" },
      install: { apk_id: "11111111-2222-4333-8444-555555555555", package: "dev.ldah.harness" },
    },
  });
  const bad: unknown[] = [
    { family: "app", action: "install", args: {} },
    { family: "app", action: "install", args: { apk_id: "short", package: "dev.ldah.harness" } },
    { family: "app", action: "install", args: { apk_id: "../etc/passwd", package: "dev.ldah.harness" } },
    { family: "app", action: "install", args: { apk_id: "11111111-2222-4333-8444-555555555555", package: "bad pkg" } },
    { family: "app", action: "install", args: { apk_id: "11111111-2222-4333-8444-555555555555", package: "nodot" } },
    {
      family: "app",
      action: "install",
      args: { apk_id: "11111111-2222-4333-8444-555555555555", package: "dev.ldah.harness", extra: 1 },
    },
    { family: "app", action: "install", args: { package: "dev.ldah.harness" } },
  ];
  for (const body of bad) {
    const result = validateOperatorCommand(body as Parameters<typeof validateOperatorCommand>[0]);
    assert.equal(result.ok, false, JSON.stringify(body));
  }
});

test("D66: app.uninstall maps to the destructive gate and rejects unsafe packages", () => {
  const plan = validateOperatorCommand({
    family: "app",
    action: "uninstall",
    args: { package: "com.android.calculator2" },
  });
  assert.deepEqual(plan, {
    ok: true,
    plan: {
      command: "app.uninstall",
      wireFamily: "app_management",
      args: { package: "com.android.calculator2" },
      destructive: "uninstall_enrolled_app",
    },
  });
  const bad: unknown[] = [
    { family: "app", action: "uninstall", args: {} },
    { family: "app", action: "uninstall", args: { package: "com.android; reboot" } },
    { family: "app", action: "uninstall", args: { package: "nodot" } },
    { family: "app", action: "uninstall", args: { package: "com.example.app", extra: true } },
    { family: "app", action: "uninstall", args: { package: 42 } },
  ];
  for (const body of bad) {
    const result = validateOperatorCommand(body as Parameters<typeof validateOperatorCommand>[0]);
    assert.equal(result.ok, false, JSON.stringify(body));
  }
});

test("D66: buildEnvelope carries operator_id, seat_id and approval_refs", () => {
  const envelope = buildEnvelope({
    command: "app.uninstall",
    commandFamily: "app_management",
    deviceId: "emulator-5554",
    campaignId: "campaign-ci",
    sessionId: "11111111-1111-4111-8111-111111111111",
    params: { package: "com.android.calculator2" },
    optionsHash: inputOptionsHash({ package: "com.android.calculator2" }),
    signingKeyId: "relay-ci-1",
    operatorId: "op-a",
    seatId: "seat-a",
    approvalRefs: ["approval-1", "approval-2"],
  });
  assert.equal(envelope["operator_id"], "op-a");
  assert.equal(envelope["seat_id"], "seat-a");
  assert.deepEqual(envelope["approval_refs"], ["approval-1", "approval-2"]);
  const plain = buildEnvelope({
    command: "state.get",
    commandFamily: "state_inventory",
    deviceId: "emulator-5554",
    campaignId: "campaign-ci",
    sessionId: "11111111-1111-4111-8111-111111111111",
    params: {},
    optionsHash: inputOptionsHash({}),
    signingKeyId: "relay-ci-1",
  });
  assert.equal(plain["operator_id"], null);
  assert.equal(plain["seat_id"], null);
  assert.deepEqual(plain["approval_refs"], []);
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
