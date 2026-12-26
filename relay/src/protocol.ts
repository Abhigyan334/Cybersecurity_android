// D55 relay wire protocol helpers shared by the relay and its tests.
// The harness implementation lives in app/src/main/kotlin/dev/ldah/harness/relay.
import * as crypto from "node:crypto";
import { canonical, sha256Hex, type Json } from "./jcs";

export const PROTOCOL_VERSION = 1;
export const ENVELOPE_VERSION = 1;
export const COMMAND_TTL_MS = 60_000;
// D28: scrcpy-server events and ADB tunnel events hash {args, scrcpy_server_version}.
// Slice 8 has no scrcpy-server yet (D55 C); the tunnel options object uses the
// exact argument strings passed to the tunnel dial and the version sentinel "none".
export const SCRCPY_SERVER_VERSION = "none";

export function tunnelOptions(devicePort: number): Json {
  return {
    args: ["connect", `127.0.0.1:${devicePort}`],
    scrcpy_server_version: SCRCPY_SERVER_VERSION,
  };
}

export function tunnelOptionsHash(devicePort: number): string {
  return sha256Hex(Buffer.from(canonical(tunnelOptions(devicePort)), "utf8"));
}

export interface EnvelopeInput {
  command: string;
  commandFamily: string;
  deviceId: string;
  campaignId: string;
  sessionId: string;
  params: Json;
  optionsHash: string;
  signingKeyId: string;
  nowMs?: number;
  commandId?: string;
  // D66: operator seat and approval references (D8 destructive actions).
  operatorId?: string | null;
  seatId?: string | null;
  approvalRefs?: string[];
  // D74: transport that carries the envelope (relay | p2p). Relay-signed envelopes use "relay".
  transport?: "relay" | "p2p";
}

export function buildEnvelope(input: EnvelopeInput): Record<string, Json> {
  const now = input.nowMs ?? Date.now();
  return {
    envelope_version: ENVELOPE_VERSION,
    command_id: input.commandId ?? crypto.randomUUID(),
    command: input.command,
    command_family: input.commandFamily,
    device_id: input.deviceId,
    campaign_id: input.campaignId,
    session_id: input.sessionId,
    params: input.params,
    options_hash: input.optionsHash,
    issued_at: new Date(now).toISOString(),
    expires_at: new Date(now + COMMAND_TTL_MS).toISOString(),
    operator_id: input.operatorId ?? null,
    seat_id: input.seatId ?? null,
    approval_refs: input.approvalRefs ?? [],
    signing_key_id: input.signingKeyId,
    transport: input.transport ?? "relay",
  };
}

// Ed25519 signature over the RFC 8785 canonical JSON of the envelope, UTF-8, no whitespace.
export function signEnvelope(envelope: Record<string, Json>, privateKey: crypto.KeyObject): string {
  const message = Buffer.from(canonical(envelope), "utf8");
  return crypto.sign(null, message, privateKey).toString("base64");
}

export function commandMessage(envelope: Record<string, Json>, privateKey: crypto.KeyObject): string {
  const signature = signEnvelope(envelope, privateKey);
  return canonical({ type: "command", envelope, signature });
}

export function spkiBase64(publicKey: crypto.KeyObject): string {
  return (publicKey.export({ type: "spki", format: "der" }) as Buffer).toString("base64");
}

export function spkiSha256(publicKey: crypto.KeyObject): string {
  const der = publicKey.export({ type: "spki", format: "der" }) as Buffer;
  return crypto.createHash("sha256").update(der).digest("hex");
}
