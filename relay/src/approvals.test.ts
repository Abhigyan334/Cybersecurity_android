// D66 B: two-admin approval requests for D8 destructive actions.
import assert from "node:assert/strict";
import test from "node:test";
import {
  APPROVAL_TTL_MS,
  REQUIRED_APPROVALS,
  approvalView,
  createApprovalRequest,
  decideApproval,
  issueReleaseCode,
  type ApprovalActor,
  type ApprovalRequest,
} from "./approvals";
import { RELEASE_CODE_TTL_MS, releaseCodeHash } from "./release";

const REQUESTER: ApprovalActor = { seat_id: "seat-a", operator_id: "op-a", role: "operator" };
const SAME_OPERATOR_OTHER_SEAT: ApprovalActor = { seat_id: "seat-a2", operator_id: "op-a", role: "approver" };
const SAME_SEAT_OTHER_OPERATOR: ApprovalActor = { seat_id: "seat-a", operator_id: "op-a2", role: "approver" };
const OPERATOR_B: ApprovalActor = { seat_id: "seat-b", operator_id: "op-b", role: "operator" };
const APPROVER_B: ApprovalActor = { seat_id: "seat-b", operator_id: "op-b", role: "approver" };
const APPROVER_C: ApprovalActor = { seat_id: "seat-c", operator_id: "op-c", role: "approver" };

function newRequest(nowMs = Date.now()): ApprovalRequest {
  return createApprovalRequest({
    device_id: "emulator-5554",
    campaign_id: "campaign-ci",
    command: "app.uninstall",
    package: "com.android.calculator2",
    actor: REQUESTER,
    command_id: "cmd-uninstall-1",
    nowMs,
  });
}

test("createApprovalRequest opens a pending request for app.uninstall", () => {
  const req = newRequest();
  assert.equal(req.action, "uninstall_enrolled_app");
  assert.equal(req.command, "app.uninstall");
  assert.equal(req.status, "pending");
  assert.equal(req.requested_by, "op-a");
  assert.equal(req.requested_by_seat, "seat-a");
  assert.equal(req.approvals.length, 0);
  assert.deepEqual(req.approval_refs, []);
  assert.equal(Date.parse(req.expires_at) - Date.parse(req.requested_at), APPROVAL_TTL_MS);
  assert.equal(REQUIRED_APPROVALS, 2);
  assert.throws(() =>
    createApprovalRequest({
      device_id: "d",
      campaign_id: "c",
      command: "app.action",
      package: "com.example.app",
      actor: REQUESTER,
      command_id: "x",
    }),
  );
  const view = approvalView(req);
  assert.equal(view["status"], "pending");
  assert.equal(view["required_approvals"], 2);
  assert.deepEqual(view["approvals"], []);
});

test("the requester's own seat may not approve (self check before role check)", () => {
  const req = newRequest();
  // Same seat and same operator: both are operator role, but self_approval_forbidden wins.
  assert.deepEqual(decideApproval(req, REQUESTER, "granted", null), { ok: false, code: "self_approval_forbidden" });
  // Same operator id on another seat: still the requester.
  assert.deepEqual(decideApproval(req, SAME_OPERATOR_OTHER_SEAT, "granted", null), {
    ok: false,
    code: "self_approval_forbidden",
  });
  // Same seat id with another operator id: still the requester's seat.
  assert.deepEqual(decideApproval(req, SAME_SEAT_OTHER_OPERATOR, "granted", null), {
    ok: false,
    code: "self_approval_forbidden",
  });
  assert.equal(req.approvals.length, 0);
  assert.equal(req.status, "pending");
});

test("only an approver seat may decide", () => {
  const req = newRequest();
  assert.deepEqual(decideApproval(req, OPERATOR_B, "granted", null), { ok: false, code: "approver_role_required" });
  assert.equal(req.approvals.length, 0);
});

test("one approval keeps the request pending; the second distinct approver grants it", () => {
  const req = newRequest();
  const first = decideApproval(req, APPROVER_B, "granted", "ok by b");
  assert.equal(first.ok, true);
  if (first.ok) {
    assert.equal(first.justGranted, false);
    assert.equal(first.closedRecords.length, 0);
  }
  assert.equal(req.status, "pending");
  assert.equal(req.approvals.length, 1);
  assert.deepEqual(req.approval_refs, []);
  assert.equal(req.records.length, 0);

  // The same seat or operator cannot approve twice.
  assert.deepEqual(decideApproval(req, APPROVER_B, "granted", null), { ok: false, code: "already_approved" });
  assert.deepEqual(
    decideApproval(req, { seat_id: "seat-b2", operator_id: "op-b", role: "approver" }, "granted", null),
    { ok: false, code: "already_approved" },
  );
  assert.equal(req.status, "pending");

  const second = decideApproval(req, APPROVER_C, "granted", "ok by c");
  assert.equal(second.ok, true);
  if (second.ok) {
    assert.equal(second.justGranted, true);
    assert.equal(second.closedRecords.length, 2);
  }
  assert.equal(req.status, "granted");
  assert.equal(req.approvals.length, 2);
  assert.equal(req.approval_refs.length, 2);
  assert.equal(new Set(req.approval_refs).size, 2);
  assert.equal(req.records.length, 2);
  for (const record of req.records) {
    assert.equal(record["status"], "granted");
    assert.equal(record["action"], "uninstall_enrolled_app");
    assert.equal(record["required_approvals"], 2);
    assert.equal(record["requested_by"], "op-a");
    assert.equal((record["approvals"] as unknown[]).length, 2);
  }
  // A closed request refuses further decisions.
  assert.deepEqual(decideApproval(req, APPROVER_B, "granted", null), { ok: false, code: "approval_closed" });
});

test("a denial closes the request with one denied record and no approval_refs", () => {
  const req = newRequest();
  const denied = decideApproval(req, APPROVER_B, "denied", "not now");
  assert.equal(denied.ok, true);
  if (denied.ok) {
    assert.equal(denied.justDenied, true);
    assert.equal(denied.justGranted, false);
    assert.equal(denied.closedRecords.length, 1);
    assert.equal(denied.closedRecords[0]["status"], "denied");
  }
  assert.equal(req.status, "denied");
  assert.deepEqual(req.approval_refs, []);
  assert.deepEqual(decideApproval(req, APPROVER_C, "granted", null), { ok: false, code: "approval_closed" });
});

test("a request expires after its TTL; a later decision is refused", () => {
  const now = Date.now();
  const req = newRequest(now);
  const late = decideApproval(req, APPROVER_B, "granted", null, now + APPROVAL_TTL_MS + 1);
  assert.deepEqual(late, { ok: false, code: "approval_expired" });
  assert.equal(req.status, "expired");
  assert.deepEqual(decideApproval(req, APPROVER_C, "granted", null, now + 1000), { ok: false, code: "approval_closed" });
  assert.deepEqual(decideApproval(newRequest(now), APPROVER_B, "maybe" as unknown as "granted", null), {
    ok: false,
    code: "invalid_decision",
  });
});

function newReleaseRequest(nowMs = Date.now()): ApprovalRequest {
  return createApprovalRequest({
    device_id: "emulator-5554",
    campaign_id: "campaign-ci",
    command: "release",
    package: "",
    actor: REQUESTER,
    command_id: "cmd-release-1",
    nowMs,
  });
}

test("D68 B: a release request uses the same two-approver flow and action release_requested", () => {
  const req = newReleaseRequest();
  assert.equal(req.action, "release_requested");
  assert.equal(req.command, "release");
  assert.equal(req.status, "pending");
  assert.throws(() => issueReleaseCode(req), /granted release request/);
  const first = decideApproval(req, APPROVER_B, "granted", null);
  assert.equal(first.ok, true);
  assert.equal(req.status, "pending");
  assert.equal(req.release_code, null);
  // Self-approval is refused for release too.
  assert.deepEqual(decideApproval(req, REQUESTER, "granted", null), { ok: false, code: "self_approval_forbidden" });
  const second = decideApproval(req, APPROVER_C, "granted", null);
  assert.equal(second.ok, true);
  if (second.ok) assert.equal(second.justGranted, true);
  assert.equal(req.status, "granted");
  assert.equal(req.approval_refs.length, 2);
  assert.equal(req.release_code, null);
});

test("D68 B: the second approval issues a 6-digit code valid 10 minutes; only the challenge hash goes to the device", () => {
  const now = Date.now();
  const req = newReleaseRequest(now);
  decideApproval(req, APPROVER_B, "granted", null, now);
  decideApproval(req, APPROVER_C, "granted", null, now);
  const issued = issueReleaseCode(req, now);
  assert.match(issued.code, /^[0-9]{6}$/);
  assert.match(issued.challenge_id, /^[0-9a-f-]{36}$/);
  assert.equal(issued.code_hash, releaseCodeHash(issued.challenge_id, issued.code));
  assert.match(issued.code_hash, /^[0-9a-f]{64}$/);
  assert.equal(Date.parse(issued.expires_at) - now, RELEASE_CODE_TTL_MS);
  assert.equal(req.release_code, issued.code);
  assert.equal(req.release_code_expires_at, issued.expires_at);
  assert.equal(req.challenge_id, issued.challenge_id);
  // The approver view shows the code; the default (operator / requester) view does not.
  const approverView = approvalView(req, { includeReleaseCode: true });
  assert.equal(approverView["release_code"], issued.code);
  assert.equal(approverView["release_code_expires_at"], issued.expires_at);
  const hiddenView = approvalView(req);
  assert.equal(hiddenView["release_code"], null);
  assert.equal(hiddenView["release_code_expires_at"], null);
  assert.equal(hiddenView["challenge_id"], null);
});
