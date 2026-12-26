// D68 B: D13 release code helpers.
//
// On the second approval of a release request the relay issues a 6-digit one-time code,
// valid 10 minutes. The plaintext code goes to the approvers only (approval response and
// approver view); the device gets only `release.challenge` with a hash of the code and the
// expiry. The hash input is `<challenge_id>:<code>` (UTF-8), SHA-256 lowercase hex; the
// harness recomputes the same value from the digits typed on the phone.
import * as crypto from "node:crypto";

export const RELEASE_CODE_TTL_MS = 10 * 60_000;

/** 6-digit code, zero padded (`000000`..`999999`). */
export function generateReleaseCode(): string {
  return String(crypto.randomInt(0, 1_000_000)).padStart(6, "0");
}

export function releaseCodeHash(challengeId: string, code: string): string {
  return crypto.createHash("sha256").update(`${challengeId}:${code}`, "utf8").digest("hex");
}

export function newReleaseChallengeId(): string {
  return crypto.randomUUID();
}

export function isSixDigitCode(value: unknown): value is string {
  return typeof value === "string" && /^[0-9]{6}$/.test(value);
}
