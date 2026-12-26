// D60/D61: relay-side scrcpy-server observation and controller session helpers.
//
// The harness app uid cannot see other-uid processes on the device (D58 finding), so the
// controller side (the relay, on the server host with its own ADB view of the device)
// observes scrcpy-server and records `scrcpy_server_started` / `scrcpy_server_stopped`.
// The D28 options hash is built from the observed argv, same rule as D58.
import * as crypto from "node:crypto";
import { canonical, sha256Hex, type Json } from "./jcs";

export const SCRCPY_MARKER = "com.genymobile.scrcpy.Server";

export interface ScrcpyObservation {
  user: string | null;
  pid: string;
  comm: string | null;
  version: string;
  args: string[];
}

/**
 * Finds the scrcpy-server process in `ps -A -o USER,PID,NAME,ARGS` output. Same rule as
 * the harness `ScrcpyServerWatcher.parse`: the Android 15 kernel comm is `app_process`, so
 * the match is on the argv token `com.genymobile.scrcpy.Server`; the tokens after it are
 * the version and the argument strings.
 */
export function parseScrcpyPs(output: string | null | undefined): ScrcpyObservation | null {
  if (!output) return null;
  for (const raw of output.split(/\r?\n/)) {
    const line = raw.trim();
    if (!line.includes(SCRCPY_MARKER)) continue;
    const tokens = line.split(/\s+/);
    const markerIndex = tokens.findIndex((t) => t.includes(SCRCPY_MARKER));
    if (markerIndex < 0) continue;
    const before = tokens.slice(0, markerIndex);
    const pid = before.find((t) => /^\d+$/.test(t));
    if (!pid) continue;
    const pidIndex = before.indexOf(pid);
    const user = pidIndex > 0 ? before[0] : null;
    let comm: string | null = null;
    if (pidIndex === 1 && tokens.length > 2) comm = tokens[2];
    else {
      const last = before[before.length - 1];
      comm = last && last !== "/" ? last : null;
    }
    const after = tokens.slice(markerIndex + 1);
    const version = after[0];
    if (!version) continue;
    return { user, pid, comm, version, args: after.slice(1) };
  }
  return null;
}

/** D28 scrcpy-server options hash: `{args:[...], scrcpy_server_version}` from the observed argv. */
export function scrcpyOptionsHash(args: string[], version: string): string {
  return sha256Hex(Buffer.from(canonical({ args, scrcpy_server_version: version }), "utf8"));
}

/** D28 options hash of a session command params object ({} for start). */
export function sessionOptionsHash(params: { [key: string]: Json }): string {
  return sha256Hex(Buffer.from(canonical(params), "utf8"));
}

/** Register `display` field (D61): object with integer w, h in 1..20000, else null. */
export function parseDisplay(value: Json | undefined): { w: number; h: number } | null {
  if (value === null || value === undefined || typeof value !== "object" || Array.isArray(value)) return null;
  const obj = value as { [key: string]: Json };
  const w = obj["w"];
  const h = obj["h"];
  if (typeof w !== "number" || !Number.isInteger(w) || w < 1 || w > 20000) return null;
  if (typeof h !== "number" || !Number.isInteger(h) || h < 1 || h > 20000) return null;
  return { w, h };
}

/** Observation params for the signed `scrcpy.server.*` command, built from the argv observation. */
export function scrcpyParams(observation: ScrcpyObservation): { [key: string]: Json } {
  return {
    version: observation.version,
    pid: Number(observation.pid),
    user: observation.user ?? "",
    comm: observation.comm ?? "",
  };
}

export function scrcpyStoppedParams(observation: ScrcpyObservation, reason: string): { [key: string]: Json } {
  return {
    version: observation.version,
    pid: Number(observation.pid),
    user: observation.user ?? "",
    comm: observation.comm ?? "",
    reason,
  };
}

/** Random id for a controller session table key (relay side) is the relay `session_id`. */
export function newSessionId(): string {
  return crypto.randomUUID();
}
