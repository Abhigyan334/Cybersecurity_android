// RFC 8785 (JCS) canonical JSON for the relay. The harness uses the same canonical
// form for audit hashes and command signature verification (contracts/README.md D20c, D28).
import * as crypto from "node:crypto";

export type Json = null | boolean | number | string | Json[] | { [key: string]: Json };

export function canonical(value: Json): string {
  if (value === null) return "null";
  if (typeof value === "boolean") return value ? "true" : "false";
  if (typeof value === "number") {
    if (!Number.isFinite(value)) throw new Error("non-finite number in canonical JSON");
    return JSON.stringify(value);
  }
  if (typeof value === "string") return JSON.stringify(value);
  if (Array.isArray(value)) return "[" + value.map(canonical).join(",") + "]";
  // Object.keys().sort() compares UTF-16 code units, as RFC 8785 3.2.3 requires.
  const keys = Object.keys(value).sort();
  const parts: string[] = [];
  for (const key of keys) {
    const item = value[key];
    if (item === undefined) continue;
    parts.push(JSON.stringify(key) + ":" + canonical(item));
  }
  return "{" + parts.join(",") + "}";
}

export function sha256Hex(data: string | Buffer): string {
  return crypto.createHash("sha256").update(data).digest("hex");
}
