// D66 A: seat registry (token hashed at rest, CLI token format, revocation).
import * as fs from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import assert from "node:assert/strict";
import test from "node:test";
import { authenticateSeat, createSeat, loadSeats, revokeSeat } from "./seats";

function tmpSeats(): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "ldah-seats-"));
  return path.join(dir, "seats.json");
}

test("createSeat stores only the token hash and returns the token once", () => {
  const file = tmpSeats();
  const { seat, token } = createSeat(file, {
    name: "Requester A",
    operatorId: "op-a",
    role: "operator",
    enrolledBy: "relay-operator",
  });
  assert.equal(seat.role, "operator");
  assert.equal(seat.status, "active");
  assert.equal(seat.revoked_at, null);
  assert.equal(seat.enrolled_by, "relay-operator");
  assert.equal(seat.client_cert_spki_sha256, null);
  const dot = token.indexOf(".");
  assert.ok(dot > 0);
  assert.equal(token.slice(0, dot), seat.token_id);
  const raw = fs.readFileSync(file, "utf8");
  assert.ok(!raw.includes(token), "seat file must not contain the token value");
  assert.ok(!raw.includes(token.slice(dot + 1)), "seat file must not contain the token secret");
  assert.match(seat.token_sha256, /^[0-9a-f]{64}$/);
  assert.deepEqual(loadSeats(file), [seat]);
});

test("authenticateSeat accepts the issued token and rejects wrong or revoked seats", () => {
  const file = tmpSeats();
  const a = createSeat(file, { name: "A", operatorId: "op-a", role: "operator", enrolledBy: "cli" });
  const b = createSeat(file, { name: "B", operatorId: "op-b", role: "approver", enrolledBy: "cli" });
  const seats = loadSeats(file);

  const ok = authenticateSeat(seats, a.token);
  assert.equal(ok.ok, true);
  if (ok.ok) {
    assert.equal(ok.seat.seat_id, a.seat.seat_id);
    assert.equal(ok.seat.role, "operator");
  }
  const okB = authenticateSeat(seats, b.token);
  assert.equal(okB.ok, true);
  if (okB.ok) assert.equal(okB.seat.role, "approver");

  assert.deepEqual(authenticateSeat(seats, ""), { ok: false, reason: "malformed_token" });
  assert.deepEqual(authenticateSeat(seats, "nodot"), { ok: false, reason: "malformed_token" });
  assert.deepEqual(authenticateSeat(seats, "deadbeef.secret"), { ok: false, reason: "unknown_seat" });
  assert.deepEqual(authenticateSeat(seats, `${a.seat.token_id}.wrongsecret`), { ok: false, reason: "bad_token" });

  revokeSeat(file, a.seat.seat_id, "2026-01-01T00:00:00.000Z");
  const afterRevoke = loadSeats(file);
  const revoked = afterRevoke.find((s) => s.seat_id === a.seat.seat_id);
  assert.equal(revoked?.status, "revoked");
  assert.equal(revoked?.revoked_at, "2026-01-01T00:00:00.000Z");
  assert.deepEqual(authenticateSeat(afterRevoke, a.token), { ok: false, reason: "seat_revoked" });
  // Revoking A does not affect B.
  assert.equal(authenticateSeat(afterRevoke, b.token).ok, true);
});

test("createSeat validates name, operator id and role", () => {
  const file = tmpSeats();
  assert.throws(() => createSeat(file, { name: " ", operatorId: "op", role: "operator", enrolledBy: "cli" }));
  assert.throws(() => createSeat(file, { name: "A", operatorId: "", role: "operator", enrolledBy: "cli" }));
  assert.throws(() =>
    createSeat(file, { name: "A", operatorId: "op", role: "admin" as unknown as "operator", enrolledBy: "cli" }),
  );
});
