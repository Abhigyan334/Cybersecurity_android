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

export const REQUIRED_APPROVALS = 2;
export const APPROVAL_TTL_MS = 15 * 60_000;
export const DESTRUCTIVE_APPROVAL_ACTIONS: { [command: string]: string } = {
  "app.uninstall": "uninstall_enrolled_app",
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
  };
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

/** API view of an approval request for the controller Pending approvals screen. */
export function approvalView(req: ApprovalRequest): Record<string, Json> {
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
  };
}
