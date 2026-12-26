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

// D63: device state and app management requests. Same body shape {family, action, args}:
//   {"family":"state","action":"get","args":{}}                       -> state.get  (state_inventory)
//   {"family":"app","action":"list","args":{}}                        -> app.list   (app_management)
//   {"family":"app","action":"action","args":{"package":..,"action":"force-stop|clear-data|enable|disable"}}
//                                                                       -> app.action (app_management)
//   {"family":"perm","action":"action","args":{"package":..,"permission":..,"action":"grant|revoke"}}
//                                                                       -> perm.action (app_management)
export interface OperatorPlan {
  command: string;
  wireFamily: string;
  args: JsonObject;
  // D66: set for a D8 destructive action; the relay opens an approval request instead of sending it.
  destructive?: string;
  // D70 A: app.install. The relay expands apk_id into sha256, size and a download URL before signing.
  install?: { apk_id: string; package: string };
}

export type OperatorValidation =
  | { ok: true; plan: OperatorPlan }
  | { ok: false; error: string };

const PACKAGE_RE = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$/;
const PERMISSION_RE = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$/;
const APP_ACTIONS = ["force-stop", "clear-data", "enable", "disable"];
const PERM_ACTIONS = ["grant", "revoke"];
const APK_ID_RE = /^[a-zA-Z0-9-]{8,64}$/;

export function validateOperatorCommand(body: Json): OperatorValidation {
  if (!isObject(body)) return { ok: false, error: "body must be a JSON object" };
  if (!exactKeys(body, ["family", "action", "args"])) {
    return { ok: false, error: "body must have exactly family, action, args" };
  }
  const rawArgs = body["args"];
  if (!isObject(rawArgs)) return { ok: false, error: "args must be an object" };
  const family = body["family"];
  if (family === "input") {
    const v = validateInputCommand(body);
    if (!v.ok) return { ok: false, error: v.error };
    return { ok: true, plan: { command: `input.${v.action}`, wireFamily: INPUT_FAMILY_WIRE, args: v.args } };
  }
  const action = body["action"];
  if (family === "state") {
    if (action !== "get") return { ok: false, error: "state action must be get" };
    if (!exactKeys(rawArgs, [])) return { ok: false, error: "state.get args must be empty" };
    return { ok: true, plan: { command: "state.get", wireFamily: "state_inventory", args: {} } };
  }
  if (family === "app") {
    if (action === "list") {
      if (!exactKeys(rawArgs, [])) return { ok: false, error: "app.list args must be empty" };
      return { ok: true, plan: { command: "app.list", wireFamily: "app_management", args: {} } };
    }
    if (action === "install") {
      // D70 A: APK install/update. Not a D8 destructive action: operator role, no approval.
      if (!exactKeys(rawArgs, ["apk_id", "package"])) {
        return { ok: false, error: "app.install args must be exactly apk_id, package" };
      }
      const apkId = rawArgs["apk_id"];
      const pkg = rawArgs["package"];
      if (typeof apkId !== "string" || !APK_ID_RE.test(apkId)) {
        return { ok: false, error: "apk_id must be a valid uploaded APK id" };
      }
      if (typeof pkg !== "string" || !PACKAGE_RE.test(pkg)) {
        return { ok: false, error: "package must be a valid package name" };
      }
      return {
        ok: true,
        plan: {
          command: "app.install",
          wireFamily: "app_management",
          args: { apk_id: apkId, package: pkg },
          install: { apk_id: apkId, package: pkg },
        },
      };
    }
    if (action === "display_mode") {
      // D71 E (C6): launcher visibility via the activity-alias toggle. Operator role, no approval.
      if (!exactKeys(rawArgs, ["mode"])) return { ok: false, error: "app.display_mode args must be exactly mode" };
      const mode = rawArgs["mode"];
      if (mode !== "visible" && mode !== "hidden") return { ok: false, error: "mode must be visible or hidden" };
      return { ok: true, plan: { command: "app.display_mode", wireFamily: "app_management", args: { mode } } };
    }
    if (action === "uninstall") {
      // D66: D8 destructive action; needs two approvals before the relay signs it.
      if (!exactKeys(rawArgs, ["package"])) return { ok: false, error: "app.uninstall args must be exactly package" };
      const pkg = rawArgs["package"];
      if (typeof pkg !== "string" || !PACKAGE_RE.test(pkg)) {
        return { ok: false, error: "package must be a valid package name" };
      }
      return {
        ok: true,
        plan: {
          command: "app.uninstall",
          wireFamily: "app_management",
          args: { package: pkg },
          destructive: "uninstall_enrolled_app",
        },
      };
    }
    if (action === "action") {
      if (!exactKeys(rawArgs, ["package", "action"])) {
        return { ok: false, error: "app.action args must be exactly package, action" };
      }
      const pkg = rawArgs["package"];
      const act = rawArgs["action"];
      if (typeof pkg !== "string" || !PACKAGE_RE.test(pkg)) {
        return { ok: false, error: "package must be a valid package name" };
      }
      if (typeof act !== "string" || !APP_ACTIONS.includes(act)) {
        return { ok: false, error: "action must be force-stop, clear-data, enable or disable" };
      }
      return { ok: true, plan: { command: "app.action", wireFamily: "app_management", args: { package: pkg, action: act } } };
    }
    return { ok: false, error: "app action must be list, action, install, uninstall or display_mode" };
  }
  if (family === "persistence") {
    // D71: the persistence layer (family persistence).
    if (action === "privileges" || action === "keepalive" || action === "admin_off") {
      if (!exactKeys(rawArgs, [])) return { ok: false, error: `persistence.${action} args must be empty` };
      return { ok: true, plan: { command: `persistence.${action}`, wireFamily: "persistence", args: {} } };
    }
    if (action === "guard") {
      // D71 D: uninstall-dialog block budget (budget_ms, optional max_blocks).
      const keys = Object.keys(rawArgs).sort();
      const allowed = keys.length === 1 && keys[0] === "budget_ms" ? true : exactKeys(rawArgs, ["budget_ms", "max_blocks"]);
      if (!allowed) return { ok: false, error: "persistence.guard args must be budget_ms and optional max_blocks" };
      const budget = rawArgs["budget_ms"];
      if (typeof budget !== "number" || !Number.isInteger(budget) || budget < 500 || budget > 600000) {
        return { ok: false, error: "budget_ms must be an integer in 500..600000" };
      }
      const args: JsonObject = { budget_ms: budget };
      if ("max_blocks" in rawArgs) {
        const maxBlocks = rawArgs["max_blocks"];
        if (typeof maxBlocks !== "number" || !Number.isInteger(maxBlocks) || maxBlocks < 1 || maxBlocks > 20) {
          return { ok: false, error: "max_blocks must be an integer in 1..20" };
        }
        args["max_blocks"] = maxBlocks;
      }
      return { ok: true, plan: { command: "persistence.guard", wireFamily: "persistence", args } };
    }
    if (action === "disarm") {
      // D71 F: D8 destructive action; two approvals before the relay signs it.
      if (!exactKeys(rawArgs, [])) return { ok: false, error: "persistence.disarm args must be empty" };
      return {
        ok: true,
        plan: { command: "persistence.disarm", wireFamily: "persistence", args: {}, destructive: "disarm_persistence" },
      };
    }
    return { ok: false, error: "persistence action must be privileges, keepalive, guard, disarm or admin_off" };
  }
  if (family === "perm") {
    if (action !== "action") return { ok: false, error: "perm action must be action" };
    if (!exactKeys(rawArgs, ["package", "permission", "action"])) {
      return { ok: false, error: "perm.action args must be exactly package, permission, action" };
    }
    const pkg = rawArgs["package"];
    const perm = rawArgs["permission"];
    const act = rawArgs["action"];
    if (typeof pkg !== "string" || !PACKAGE_RE.test(pkg)) {
      return { ok: false, error: "package must be a valid package name" };
    }
    if (typeof perm !== "string" || !PERMISSION_RE.test(perm)) {
      return { ok: false, error: "permission must be a valid permission name" };
    }
    if (typeof act !== "string" || !PERM_ACTIONS.includes(act)) {
      return { ok: false, error: "action must be grant or revoke" };
    }
    return {
      ok: true,
      plan: { command: "perm.action", wireFamily: "app_management", args: { package: pkg, permission: perm, action: act } },
    };
  }
  return { ok: false, error: "family must be input, state, app, perm or persistence" };
}
