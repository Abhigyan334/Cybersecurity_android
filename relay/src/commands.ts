// D59: operator command API request validation and input-family helpers.
//
// API body: {"family":"input","action":"tap|swipe|key","args":{...}}
// Wire envelope: command "input.<action>", command_family "input_automation",
// params = args, options_hash = SHA-256 of RFC 8785 canonical JSON of args (D28).
import { canonical, sha256Hex, type Json } from "./jcs";

export const INPUT_FAMILY = "input";
export const INPUT_FAMILY_WIRE = "input_automation";
export const INPUT_ACTIONS = ["tap", "swipe", "key"] as const;
export type InputAction = (typeof INPUT_ACTIONS)[number];

export type InputValidation =
  | { ok: true; action: InputAction; args: { [key: string]: Json } }
  | { ok: false; error: string };

type JsonObject = { [key: string]: Json };

function isObject(v: Json | undefined): v is JsonObject {
  return v !== null && typeof v === "object" && !Array.isArray(v);
}

function intIn(args: JsonObject, key: string, min: number, max: number): number | null {
  const v = args[key];
  if (typeof v !== "number" || !Number.isInteger(v) || v < min || v > max) return null;
  return v;
}

function exactKeys(obj: JsonObject, keys: string[]): boolean {
  const actual = Object.keys(obj).sort();
  const expected = [...keys].sort();
  return actual.length === expected.length && actual.every((k, i) => k === expected[i]);
}

export function validateInputCommand(body: Json): InputValidation {
  if (!isObject(body)) return { ok: false, error: "body must be a JSON object" };
  if (!exactKeys(body, ["family", "action", "args"])) {
    return { ok: false, error: "body must have exactly family, action, args" };
  }
  if (body["family"] !== INPUT_FAMILY) return { ok: false, error: "family must be input" };
  const rawAction = body["action"];
  if (typeof rawAction !== "string" || !(INPUT_ACTIONS as readonly string[]).includes(rawAction)) {
    return { ok: false, error: "action must be tap, swipe or key" };
  }
  const action = rawAction as InputAction;
  const rawArgs = body["args"];
  if (!isObject(rawArgs)) return { ok: false, error: "args must be an object" };

  if (action === "tap") {
    if (!exactKeys(rawArgs, ["x", "y"])) return { ok: false, error: "tap args must be exactly x, y" };
    const x = intIn(rawArgs, "x", 0, 20000);
    const y = intIn(rawArgs, "y", 0, 20000);
    if (x === null || y === null) return { ok: false, error: "tap x, y must be integers in 0..20000" };
    return { ok: true, action, args: { x, y } };
  }
  if (action === "swipe") {
    if (!exactKeys(rawArgs, ["x1", "y1", "x2", "y2", "duration_ms"])) {
      return { ok: false, error: "swipe args must be exactly x1, y1, x2, y2, duration_ms" };
    }
    const x1 = intIn(rawArgs, "x1", 0, 20000);
    const y1 = intIn(rawArgs, "y1", 0, 20000);
    const x2 = intIn(rawArgs, "x2", 0, 20000);
    const y2 = intIn(rawArgs, "y2", 0, 20000);
    const duration = intIn(rawArgs, "duration_ms", 0, 60000);
    if (x1 === null || y1 === null || x2 === null || y2 === null || duration === null) {
      return { ok: false, error: "swipe x1, y1, x2, y2 must be integers in 0..20000 and duration_ms in 0..60000" };
    }
    return { ok: true, action, args: { x1, y1, x2, y2, duration_ms: duration } };
  }
  if (!exactKeys(rawArgs, ["key"])) return { ok: false, error: "key args must be exactly key" };
  const key = rawArgs["key"];
  if (key !== "back" && key !== "home" && key !== "recents") {
    return { ok: false, error: "key must be back, home or recents" };
  }
  return { ok: true, action, args: { key } };
}

/** D28 options_hash of the input argument object: SHA-256 of RFC 8785 canonical JSON, UTF-8. */
export function inputOptionsHash(args: JsonObject): string {
  return sha256Hex(Buffer.from(canonical(args), "utf8"));
}
