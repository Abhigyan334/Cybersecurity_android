// D70 B: per-device offline command queue (order, transitions, TTL expiry).
import assert from "node:assert/strict";
import test from "node:test";
import { CommandQueue, type QueueInput } from "./queue";

function input(deviceId: string, commandId: string): QueueInput {
  return {
    command_id: commandId,
    device_id: deviceId,
    campaign_id: "campaign-ci",
    command: "state.get",
    wire_family: "state_inventory",
    params: {},
    options_hash: "0".repeat(64),
    seat_id: "seat-a",
    operator_id: "op-a",
    session_id: "11111111-1111-4111-8111-111111111111",
  };
}

test("queue is FIFO per device and keeps devices separate", () => {
  const q = new CommandQueue(60_000);
  q.enqueue(input("dev-a", "c1"), 1000);
  q.enqueue(input("dev-a", "c2"), 2000);
  q.enqueue(input("dev-b", "c3"), 3000);
  assert.deepEqual(q.list("dev-a").map((e) => e.command_id), ["c1", "c2"]);
  assert.deepEqual(q.list("dev-b").map((e) => e.command_id), ["c3"]);
  assert.equal(q.position("dev-a", "c2"), 2);
  assert.equal(q.position("dev-a", "c3"), 0);
  assert.equal(q.pendingCount("dev-a"), 2);

  const first = q.peek("dev-a", 4000);
  assert.equal(first.entry?.command_id, "c1");
  assert.deepEqual(first.expired, []);
  assert.equal(first.entry?.status, "queued");

  const taken = q.take("dev-a", "c1");
  assert.equal(taken?.command_id, "c1");
  taken!.status = "delivered";
  taken!.delivered_at = 4500;
  assert.equal(q.peek("dev-a", 5000).entry?.command_id, "c2");
  assert.equal(q.list("dev-a").length, 1);
  assert.deepEqual(q.list("dev-b").map((e) => e.command_id), ["c3"]);
});

test("queued commands age out at the TTL and become expired", () => {
  const q = new CommandQueue(10_000);
  q.enqueue(input("dev-a", "c1"), 1000);
  q.enqueue(input("dev-a", "c2"), 5000);
  assert.deepEqual(q.expireDue(6000), []);
  const expired = q.expireDue(11_000);
  assert.deepEqual(expired.map((e) => e.command_id), ["c1"]);
  assert.equal(expired[0].status, "expired");
  assert.equal(expired[0].expires_at, 11_000);
  assert.deepEqual(q.list("dev-a").map((e) => e.command_id), ["c2"]);
  // Exactly at the deadline counts as expired.
  assert.deepEqual(q.peek("dev-a", 15_000).expired.map((e) => e.command_id), ["c2"]);
  assert.equal(q.pendingCount("dev-a"), 0);
});

test("peek drops expired head entries and returns the next live one", () => {
  const q = new CommandQueue(5_000);
  q.enqueue(input("dev-a", "c1"), 0);
  q.enqueue(input("dev-a", "c2"), 4000);
  const { entry, expired } = q.peek("dev-a", 5000);
  assert.deepEqual(expired.map((e) => e.command_id), ["c1"]);
  assert.equal(entry?.command_id, "c2");
});

test("queue TTL must be positive", () => {
  assert.throws(() => new CommandQueue(0));
  assert.throws(() => new CommandQueue(Number.NaN));
});
