// D66 B: two-approval records for D8 destructive actions (approval.schema.json).
//
// Flow:
// - The requester opens an approval request (record R0, status pending, required_approvals 2).
// - Approvers with role `approver` decide; the requester's own seat and operator may not approve.
// - When the second granted approval lands, the relay builds one approval record per approver
//   decision (each schema-valid, status granted, both decisions in `approvals`) and the
//   destructive command envelope carries those two distinct record ids as `approval_refs`.
// - A denied decision closes the request (status denied); nothing is sent to the device.
import * as crypto from "node:crypto";
import type { Json } from "./jcs";
import {
  RELEASE_CODE_TTL_MS,
  generateReleaseCode,
  newReleaseChallengeId,
  releaseCodeHash,
} from "./release";

export const REQUIRED_APPROVALS = 2;
export const APPROVAL_TTL_MS = 15 * 60_000;
export const DESTRUCTIVE_APPROVAL_ACTIONS: { [command: string]: string } = {
  "app.uninstall": "uninstall_enrolled_app",
  // D71 F: D8 disarm persistence (two approvers, same flow as D66).
  "persistence.disarm": "disarm_persistence",
  // D68 B: D13 release request (two approvers, same flow as D66).
  "release": "release_requested",
};

export type ApprovalDecisionValue = "granted" | "denied";

export interface ApprovalDecision {
  approver_id: string;
  approver_seat_id: string;
  decision: ApprovalDecisionValue;
  decided_at: string;
  note: string | null;
}

export interface ApprovalRequest {
  /** R0: the request record id (approval_id on approval.requested). */
  approval_id: string;
  action: string;
  command: string;
  /** D71: command family and signed command params for the approved command (defaults: app_management, {package}). */
  command_family: string;
  params: { [key: string]: Json };
  package: string;
  device_id: string;
  campaign_id: string;
  requested_by: string;
  requested_by_name: string;
  requested_by_seat: string;
  requested_at: string;
  expires_at: string;
  status: "pending" | "granted" | "denied" | "expired";
  closed_at: string | null;
  approvals: ApprovalDecision[];
  /** Approval record ids for the command envelope: the two approver records once granted. */
  approval_refs: string[];
  /** The destructive command id that the approvals authorise. */
  command_id: string;
  /** Schema-shaped approval records written to the relay log. */
  records: { [key: string]: Json }[];
  /** D68 B: release code state (only for command `release`; null for D8 actions). */
  release_code: string | null;
  release_code_expires_at: string | null;
  challenge_id: string | null;
}

export interface ApprovalActor {
  seat_id: string;
  operator_id: string;
  role: "operator" | "approver";
}

export interface CreateApprovalInput {
  device_id: string;
  campaign_id: string;
  command: string;
  package: string;
  // D71: optional family and params of the approved command.
  command_family?: string;
  params?: { [key: string]: Json };
  actor: ApprovalActor;
  command_id: string;
  nowMs?: number;
}

export function createApprovalRequest(input: CreateApprovalInput): ApprovalRequest {
  const action = DESTRUCTIVE_APPROVAL_ACTIONS[input.command];
  if (!action) throw new Error(`command is not destructive: ${input.command}`);
  const now = input.nowMs ?? Date.now();
  return {
    approval_id: crypto.randomUUID(),
    action,
    command: input.command,
    command_family: input.command_family ?? "app_management",
    params: input.params ?? (input.package ? { package: input.package } : {}),
    package: input.package,
    device_id: input.device_id,
    campaign_id: input.campaign_id,
    requested_by: input.actor.operator_id,
    requested_by_name: input.actor.operator_id,
    requested_by_seat: input.actor.seat_id,
    requested_at: new Date(now).toISOString(),
    expires_at: new Date(now + APPROVAL_TTL_MS).toISOString(),
    status: "pending",
    closed_at: null,
    approvals: [],
    approval_refs: [],
    command_id: input.command_id,
    records: [],
    release_code: null,
    release_code_expires_at: null,
    challenge_id: null,
  };
}

export interface IssuedReleaseCode {
  challenge_id: string;
  code: string;
  code_hash: string;
  expires_at: string;
}

/**
 * D68 B: issues the 6-digit one-time release code for an approved release request (valid
 * 10 min). The caller sends only `challenge_id`, `code_hash` and `expires_at` to the harness
 * and shows `code` to the approvers only.
 */
export function issueReleaseCode(req: ApprovalRequest, nowMs = Date.now()): IssuedReleaseCode {
  if (req.command !== "release" || req.status !== "granted") {
    throw new Error("release code needs a granted release request");
  }
  const challengeId = newReleaseChallengeId();
  const code = generateReleaseCode();
  const expiresAt = new Date(nowMs + RELEASE_CODE_TTL_MS).toISOString();
  req.release_code = code;
  req.release_code_expires_at = expiresAt;
  req.challenge_id = challengeId;
  return { challenge_id: challengeId, code, code_hash: releaseCodeHash(challengeId, code), expires_at: expiresAt };
}

function approvalRecord(req: ApprovalRequest, id: string): { [key: string]: Json } {
  return {
    approval_id: id,
    action: req.action,
    command_id: req.command_id,
    device_id: req.device_id,
    campaign_id: req.campaign_id,
    requested_by: req.requested_by,
    requested_at: req.requested_at,
    required_approvals: REQUIRED_APPROVALS,
    approvals: req.approvals.map((d) => ({
      approver_id: d.approver_id,
      decision: d.decision,
      decided_at: d.decided_at,
      note: d.note,
    })),
    status: req.status,
    expires_at: req.expires_at,
    closed_at: req.closed_at,
  };
}

export type DecideResult =
  | { ok: false; code: "approval_closed" | "approval_expired" | "self_approval_forbidden" | "approver_role_required" | "already_approved" | "invalid_decision" }
  | { ok: true; request: ApprovalRequest; justGranted: boolean; justDenied: boolean; closedRecords: { [key: string]: Json }[] };

export function decideApproval(
  req: ApprovalRequest,
  actor: ApprovalActor,
  decision: ApprovalDecisionValue,
  note: string | null,
  nowMs = Date.now(),
): DecideResult {
  if (decision !== "granted" && decision !== "denied") return { ok: false, code: "invalid_decision" };
  if (req.status !== "pending") return { ok: false, code: "approval_closed" };
  if (nowMs > Date.parse(req.expires_at)) {
    req.status = "expired";
    req.closed_at = new Date(nowMs).toISOString();
    return { ok: false, code: "approval_expired" };
  }
  // The requester's own seat and operator may not approve (checked before the role).
  if (actor.seat_id === req.requested_by_seat || actor.operator_id === req.requested_by) {
    return { ok: false, code: "self_approval_forbidden" };
  }
  if (actor.role !== "approver") return { ok: false, code: "approver_role_required" };
  if (req.approvals.some((a) => a.approver_seat_id === actor.seat_id || a.approver_id === actor.operator_id)) {
    return { ok: false, code: "already_approved" };
  }
  const decidedAt = new Date(nowMs).toISOString();
  req.approvals.push({
    approver_id: actor.operator_id,
    approver_seat_id: actor.seat_id,
    decision,
    decided_at: decidedAt,
    note,
  });
  if (decision === "denied") {
    req.status = "denied";
    req.closed_at = decidedAt;
    const record = approvalRecord(req, crypto.randomUUID());
    req.records.push(record);
    return { ok: true, request: req, justGranted: false, justDenied: true, closedRecords: [record] };
  }
  if (req.approvals.length < REQUIRED_APPROVALS) {
    return { ok: true, request: req, justGranted: false, justDenied: false, closedRecords: [] };
  }
  req.status = "granted";
  req.closed_at = decidedAt;
  // One approval record per approver decision; both are schema-valid granted records.
  const records = req.approvals.map(() => approvalRecord(req, crypto.randomUUID()));
  req.records.push(...records);
  req.approval_refs = records.map((r) => String(r["approval_id"]));
  return { ok: true, request: req, justGranted: true, justDenied: false, closedRecords: records };
}

/**
 * API view of an approval request for the controller Pending approvals screen.
 * D68 B: `includeReleaseCode` is true only for approver seats (not the requester), so the
 * release code is shown to the approvers only.
 */
export function approvalView(
  req: ApprovalRequest,
  opts: { includeReleaseCode?: boolean } = {},
): Record<string, Json> {
  const showCode = opts.includeReleaseCode === true;
  return {
    approval_id: req.approval_id,
    action: req.action,
    command: req.command,
    package: req.package,
    device_id: req.device_id,
    campaign_id: req.campaign_id,
    requested_by: req.requested_by,
    requested_by_name: req.requested_by_name,
    requested_at: req.requested_at,
    expires_at: req.expires_at,
    status: req.status,
    closed_at: req.closed_at,
    required_approvals: REQUIRED_APPROVALS,
    approvals: req.approvals.map((d) => ({
      approver_id: d.approver_id,
      decision: d.decision,
      decided_at: d.decided_at,
    })),
    approval_refs: req.approval_refs,
    release_code: showCode ? req.release_code : null,
    release_code_expires_at: showCode ? req.release_code_expires_at : null,
    challenge_id: showCode ? req.challenge_id : null,
  };
}
