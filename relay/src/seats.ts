// D66 A: operator seat registry (relay-side bootstrap).
//
// A seat is a separate registry record (D11, D20b); a seat is never a target device.
// The seat file stores no secret: only the token id and the SHA-256 of the token secret
// (`token_sha256`). The token value is printed once by the CLI and never stored.
//
// Token format: `<token_id>.<secret>` (token_id = 8 hex, secret = 32 random bytes hex).
// Revoking a seat sets status `revoked` and `revoked_at`; the relay reloads the seat file
// when its mtime changes, so a revoked token is rejected immediately.
import * as crypto from "node:crypto";
import * as fs from "node:fs";

export type SeatRole = "operator" | "approver";

export interface SeatRecord {
  seat_id: string;
  operator_id: string;
  display_name: string;
  role: SeatRole;
  status: "active" | "revoked";
  client_cert_spki_sha256: string | null;
  token_id: string;
  token_sha256: string;
  enrolled_by: string;
  enrolled_at: string;
  revoked_at: string | null;
}

export interface SeatFile {
  seats: SeatRecord[];
}

function sha256Hex(text: string): string {
  return crypto.createHash("sha256").update(text, "utf8").digest("hex");
}

export function loadSeats(path: string): SeatRecord[] {
  try {
    if (!fs.existsSync(path)) return [];
    const parsed = JSON.parse(fs.readFileSync(path, "utf8")) as SeatFile;
    return Array.isArray(parsed.seats) ? parsed.seats : [];
  } catch {
    return [];
  }
}

export function saveSeats(path: string, seats: SeatRecord[]): void {
  const tmp = `${path}.tmp`;
  fs.writeFileSync(tmp, JSON.stringify({ seats }, null, 2) + "\n", "utf8");
  fs.renameSync(tmp, path);
}

export interface CreateSeatInput {
  name: string;
  operatorId: string;
  role: SeatRole;
  enrolledBy: string;
  nowIso?: string;
}

export function createSeat(path: string, input: CreateSeatInput): { seat: SeatRecord; token: string } {
  if (!input.name || !input.name.trim()) throw new Error("seat name is required");
  if (!input.operatorId || !input.operatorId.trim()) throw new Error("operator id is required");
  if (input.role !== "operator" && input.role !== "approver") throw new Error("role must be operator or approver");
  const seats = loadSeats(path);
  const tokenId = crypto.randomBytes(4).toString("hex");
  const secret = crypto.randomBytes(32).toString("hex");
  const now = input.nowIso ?? new Date().toISOString();
  const seat: SeatRecord = {
    seat_id: crypto.randomUUID(),
    operator_id: input.operatorId.trim(),
    display_name: input.name.trim(),
    role: input.role,
    status: "active",
    client_cert_spki_sha256: null,
    token_id: tokenId,
    token_sha256: sha256Hex(secret),
    enrolled_by: input.enrolledBy,
    enrolled_at: now,
    revoked_at: null,
  };
  seats.push(seat);
  saveSeats(path, seats);
  return { seat, token: `${tokenId}.${secret}` };
}

export function revokeSeat(path: string, seatId: string, nowIso?: string): SeatRecord {
  const seats = loadSeats(path);
  const seat = seats.find((s) => s.seat_id === seatId);
  if (!seat) throw new Error(`seat not found: ${seatId}`);
  if (seat.status === "revoked") return seat;
  seat.status = "revoked";
  seat.revoked_at = nowIso ?? new Date().toISOString();
  saveSeats(path, seats);
  return seat;
}

export type SeatAuth =
  | { ok: true; seat: SeatRecord }
  | { ok: false; reason: "malformed_token" | "unknown_seat" | "seat_revoked" | "bad_token" };

/** Authenticates a bearer token against the seat list (constant-time secret compare). */
export function authenticateSeat(seats: SeatRecord[], token: string): SeatAuth {
  if (!token || typeof token !== "string") return { ok: false, reason: "malformed_token" };
  const dot = token.indexOf(".");
  if (dot <= 0 || dot === token.length - 1) return { ok: false, reason: "malformed_token" };
  const tokenId = token.slice(0, dot);
  const secret = token.slice(dot + 1);
  const seat = seats.find((s) => s.token_id === tokenId);
  if (!seat) return { ok: false, reason: "unknown_seat" };
  const given = crypto.createHash("sha256").update(secret, "utf8").digest();
  const stored = Buffer.from(seat.token_sha256, "hex");
  if (given.length !== stored.length || !crypto.timingSafeEqual(given, stored)) {
    return { ok: false, reason: "bad_token" };
  }
  if (seat.status !== "active" || seat.revoked_at !== null) return { ok: false, reason: "seat_revoked" };
  return { ok: true, seat };
}

export function publicSeat(seat: SeatRecord): Record<string, unknown> {
  return {
    seat_id: seat.seat_id,
    operator_id: seat.operator_id,
    display_name: seat.display_name,
    role: seat.role,
    status: seat.status,
    token_id: seat.token_id,
    enrolled_by: seat.enrolled_by,
    enrolled_at: seat.enrolled_at,
    revoked_at: seat.revoked_at,
  };
}

// D66 A CLI: `node dist/seats.js --seats <path> create --name <name> --operator-id <id> --role operator|approver`
// prints one JSON line with the seat and (on create) the token; `revoke --seat-id <id>`;
// `list`. The token is printed once and never stored.
function runCli(argv: string[]): void {
  let seatsPath = "seats.json";
  const rest: string[] = [];
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === "--seats") {
      seatsPath = argv[i + 1];
      i++;
    } else {
      rest.push(argv[i]);
    }
  }
  const command = rest[0];
  const opt = (name: string): string => {
    const i = rest.indexOf(name);
    return i >= 0 ? rest[i + 1] ?? "" : "";
  };
  if (command === "create") {
    const created = createSeat(seatsPath, {
      name: opt("--name"),
      operatorId: opt("--operator-id"),
      role: opt("--role") as SeatRole,
      enrolledBy: opt("--enrolled-by") || "relay-operator",
    });
    console.log(
      JSON.stringify({
        seat_id: created.seat.seat_id,
        operator_id: created.seat.operator_id,
        display_name: created.seat.display_name,
        role: created.seat.role,
        token_id: created.seat.token_id,
        token: created.token,
      }),
    );
    return;
  }
  if (command === "revoke") {
    const seat = revokeSeat(seatsPath, opt("--seat-id"));
    console.log(JSON.stringify(publicSeat(seat)));
    return;
  }
  if (command === "list") {
    console.log(JSON.stringify({ seats: loadSeats(seatsPath).map(publicSeat) }));
    return;
  }
  console.error("usage: seats.js --seats <path> create --name <name> --operator-id <id> --role operator|approver");
  console.error("       seats.js --seats <path> revoke --seat-id <seat_id>");
  console.error("       seats.js --seats <path> list");
  process.exitCode = 2;
}

if (require.main === module) {
  try {
    runCli(process.argv.slice(2));
  } catch (e) {
    console.error((e as Error).message);
    process.exitCode = 1;
  }
}
