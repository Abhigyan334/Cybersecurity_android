// D126/D132 (Slice 25): local unit tests for the signal relay Worker and Durable Object.
// No Cloudflare account and no dependencies: a fake Durable Object context and fake sockets
// exercise the hibernation handlers directly.
import test from "node:test";
import assert from "node:assert/strict";
import worker, {
  SignalRoom,
  MAX_PEERS,
  MAX_MESSAGE_BYTES,
  RATE_MAX_MESSAGES,
} from "../worker.js";

const ROOM = "abcdefghijklmnopqrstuvwxyz"; // 26 lowercase base32 characters
const ROOM2 = "bcdefghijklmnopqrstuvwxyza";

class FakeSocket {
  constructor() {
    this.readyState = 1;
    this.sent = [];
    this.attachment = null;
    this.closed = null;
  }
  send(text) {
    this.sent.push(text);
  }
  close(code, reason) {
    if (this.readyState === 3) return;
    this.closed = { code, reason };
    this.readyState = 3;
  }
  serializeAttachment(obj) {
    this.attachment = JSON.parse(JSON.stringify(obj));
  }
  deserializeAttachment() {
    return this.attachment ? JSON.parse(JSON.stringify(this.attachment)) : null;
  }
}

class FakeCtx {
  constructor() {
    this.sockets = [];
    this.map = new Map();
    this.ctx = {
      acceptWebSocket: (ws) => {
        this.sockets.push(ws);
      },
      getWebSockets: () => this.sockets.slice(),
      storage: {
        get: async (key) => this.map.get(key),
        put: async (key, value) => {
          this.map.set(key, value);
        },
        deleteAll: async () => {
          this.map.clear();
        },
      },
    };
  }
}

function newRoom() {
  const fake = new FakeCtx();
  return { fake, room: new SignalRoom(fake.ctx, {}) };
}

async function join(fake, room, roomId = ROOM) {
  const server = new FakeSocket();
  await room.accept(server, roomId);
  return server;
}

function send(room, ws, obj) {
  return room.webSocketMessage(ws, typeof obj === "string" ? obj : JSON.stringify(obj));
}

test("presence room broadcasts every frame to every other peer", async () => {
  const { fake, room } = newRoom();
  const a = await join(fake, room);
  const b = await join(fake, room);
  const c = await join(fake, room);
  await send(room, a, { type: "presence", room: ROOM, device_id: "21fe31df", state: "idle", protocol: "ldah/presence/1" });
  assert.equal(b.sent.length, 1);
  assert.equal(c.sent.length, 1);
  assert.equal(a.sent.length, 0);
  await send(room, b, { type: "knock", room: ROOM, device_id: "21fe31df" });
  assert.equal(a.sent.length, 1);
  assert.equal(c.sent.length, 2);
});

test("session room pairs the two peers and forwards both ways", async () => {
  const { fake, room } = newRoom();
  const a = await join(fake, room);
  const b = await join(fake, room);
  await send(room, a, { type: "offer", room: ROOM, sdp: "v=0" });
  await send(room, b, { type: "answer", room: ROOM, sdp: "v=0" });
  assert.equal(b.sent.length, 1);
  assert.equal(a.sent.length, 1);
  assert.equal(JSON.parse(b.sent[0]).type, "offer");
  assert.equal(JSON.parse(a.sent[0]).type, "answer");
});

test("257th peer in a room is refused with HTTP 503 room_full", async () => {
  const { fake, room } = newRoom();
  for (let i = 0; i < MAX_PEERS; i++) await join(fake, room);
  assert.equal(MAX_PEERS, 256);
  const res = await room.fetch(
    new Request(`https://relay.example/signal/room/${ROOM}`, { headers: { Upgrade: "websocket" } }),
  );
  assert.equal(res.status, 503);
  assert.equal(await res.text(), "room_full\n");
});

test("oversized message closes the sender with 1009 and is not forwarded", async () => {
  const { fake, room } = newRoom();
  const a = await join(fake, room);
  const b = await join(fake, room);
  const big = JSON.stringify({ type: "offer", room: ROOM, pad: "x".repeat(MAX_MESSAGE_BYTES + 10) });
  await send(room, a, big);
  assert.equal(b.sent.length, 0);
  assert.deepEqual(a.closed, { code: 1009, reason: "message_too_big" });
  // Exactly at the cap is accepted (and forwarded to a live peer).
  const c = await join(fake, room);
  const okSize = JSON.stringify({ type: "offer", room: ROOM, pad: "" });
  const padLen = MAX_MESSAGE_BYTES - new TextEncoder().encode(okSize).length;
  const exact = JSON.stringify({ type: "offer", room: ROOM, pad: "y".repeat(padLen) });
  assert.equal(new TextEncoder().encode(exact).length, MAX_MESSAGE_BYTES);
  await send(room, b, exact);
  // b is the second connection of a session room that still holds closed a, b and c; c gets it.
  assert.equal(c.sent.length, 1);
});

test("per-connection rate cap drops the 61st message and closes with 1008", async () => {
  const { fake, room } = newRoom();
  const a = await join(fake, room);
  const b = await join(fake, room);
  for (let i = 0; i < RATE_MAX_MESSAGES; i++) {
    await send(room, a, { type: "candidate", room: ROOM, n: i });
  }
  assert.equal(b.sent.length, RATE_MAX_MESSAGES);
  assert.equal(a.closed, null);
  await send(room, a, { type: "candidate", room: ROOM, n: RATE_MAX_MESSAGES });
  assert.equal(b.sent.length, RATE_MAX_MESSAGES);
  assert.equal(a.closed.code, 1008);
  assert.equal(a.closed.reason, "rate_limited");
});

test("unknown frame kind, bad JSON and binary frames are dropped, not forwarded", async () => {
  const { fake, room } = newRoom();
  const a = await join(fake, room);
  const b = await join(fake, room);
  await send(room, a, { type: "mystery", room: ROOM });
  await send(room, a, "not-json");
  await send(room, a, JSON.stringify([1, 2, 3]));
  await room.webSocketMessage(a, new Uint8Array([1, 2, 3]));
  await send(room, a, { room: ROOM });
  assert.equal(b.sent.length, 0);
  assert.equal(a.closed, null);
  // A known frame still works afterwards.
  await send(room, a, { type: "offer", room: ROOM, sdp: "v=0" });
  assert.equal(b.sent.length, 1);
});

test("a frame naming another room is dropped", async () => {
  const { fake, room } = newRoom();
  const a = await join(fake, room);
  const b = await join(fake, room);
  await send(room, a, { type: "offer", room: ROOM2, sdp: "v=0" });
  assert.equal(b.sent.length, 0);
});

test("closing a session peer sends bye harness_left / peer_left like the stub", async () => {
  const { fake, room } = newRoom();
  const a = await join(fake, room);
  const b = await join(fake, room);
  await send(room, a, { type: "offer", room: ROOM, sdp: "v=0" });
  a.readyState = 3;
  await room.webSocketClose(a, 1000, "", true);
  assert.equal(b.sent.length, 2);
  assert.deepEqual(JSON.parse(b.sent[1]), { type: "bye", room: ROOM, reason: "harness_left" });
  // Peer closes last: room emptied, presence flag cleared.
  b.readyState = 3;
  await room.webSocketClose(b, 1000, "", true);
  assert.equal(fake.map.size, 0);
});

test("closing a presence peer sends no auto bye", async () => {
  const { fake, room } = newRoom();
  const a = await join(fake, room);
  const b = await join(fake, room);
  await send(room, a, { type: "presence", room: ROOM, device_id: "21fe31df", state: "idle", protocol: "ldah/presence/1" });
  assert.equal(fake.map.get("presence"), true);
  a.readyState = 3;
  await room.webSocketClose(a, 1000, "", true);
  assert.equal(b.sent.length, 1); // only the presence frame
  b.readyState = 3;
  await room.webSocketClose(b, 1000, "", true);
  assert.equal(fake.map.size, 0);
});

test("worker routes /room/<id> to the room object, serves assets, and rejects other requests", async () => {
  const calls = [];
  const env = {
    SIGNAL_ROOM: {
      idFromName: (name) => {
        calls.push(["idFromName", name]);
        return `id:${name}`;
      },
      get: (id) => ({
        fetch: async (req) => {
          calls.push(["do.fetch", id, new URL(req.url).pathname]);
          return new Response("do", { status: 200 });
        },
      }),
    },
    ASSETS: {
      fetch: async (req) => new Response("asset:" + new URL(req.url).pathname, { status: 200 }),
    },
  };
  const notWs = await worker.fetch(new Request(`https://relay.example/signal/room/${ROOM}`), env);
  assert.equal(notWs.status, 426);
  const wsReq = new Request(`https://relay.example/signal/room/${ROOM}`, { headers: { Upgrade: "websocket" } });
  const routed = await worker.fetch(wsReq, env);
  assert.equal(routed.status, 200);
  assert.deepEqual(calls, [
    ["idFromName", ROOM],
    ["do.fetch", `id:${ROOM}`, `/signal/room/${ROOM}`],
  ]);
  const page = await worker.fetch(new Request("https://relay.example/"), env);
  assert.equal(await page.text(), "asset:/");
  const plainEnv = {};
  const missing = await worker.fetch(new Request("https://relay.example/"), plainEnv);
  assert.equal(missing.status, 404);
});
