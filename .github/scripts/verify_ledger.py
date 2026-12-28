#!/usr/bin/env python3
"""D52 B / D55: off-device re-verification of the harness audit ledger.

Recomputes the origin hash chain exactly as contracts/README.md (D20c) defines it:
  this_hash = lowercase_hex(SHA-256(prev_material || canonical_row))
  prev_material = 32 raw bytes of the previous row's this_hash, or 32 zero bytes for seq 1
  canonical_row = RFC 8785 canonical JSON of the row without this_hash, ingest_status,
                  relay_chain

All numbers in ledger rows are JSON integers (seq, step, uid, ports), which RFC 8785 and
Python json.dumps both print without a fraction.

Usage:
  verify_ledger.py <ledger.jsonl> [--expect-onboarding] [--expect-tunnel]
                   [--relay-log <relay-log.jsonl>]
                   [--expect-command <command_id>] [--expect-denied]
                   [--expect-shell-command <command_id>]
                   [--expect-session] [--expect-scrcpy]
                   [--expect-tool-command <command_id>] [--expect-tool-denied]
                   [--expect-disconnect-session <session_id>]
                   [--expect-approval-flow <package>] [--expect-unapproved-rejection]
                   [--expect-campaign-lifecycle] [--expect-release]
                   [--expect-campaign-end]
                   [--expect-install <command_id> <package>]
                   [--expect-install-sha-mismatch <command_id>]
                   [--expect-queue-replay <command_id>] [--expect-d71]
                   [--expect-p2p]

Exit code 0 only when the chain verifies, and:
  --expect-onboarding  the ledger reads 6 onboarding_step rows, then pairing_attempted,
                       pairing_succeeded, shell_verified (D50)
  --expect-tunnel      the ledger contains an adb_tunnel_opened row followed by a matching
                       adb_tunnel_closed row (same session_id and options_hash, D21, D55 C)
  --relay-log          the relay-side tunnel log has the same opened/closed pair with the
                       same session_id and options_hash ("ledger events on both ends")
  --expect-command ID  command_received then command_finished for command_id ID: input_automation
                       family, relay signing key, controller initiator, options_hash, result
                       success, duration_ms, after_state.implementation (D59)
  --expect-shell-command ID  the same check, and after_state.implementation must be `shell`
                       (D60: fallback through the Kadb shell with Accessibility disabled)
  --expect-denied      a command_rejected row for input_automation with result.status denied
                       and error_code scope_denied (D59 UNENROLLED denial)
  --expect-session     a controller session_started row followed by a matching session_ended
                       row: session family, controller initiator and indicator_location,
                       relay signing key, success (D61)
  --expect-scrcpy      a scrcpy_server_started row followed by a matching scrcpy_server_stopped
                       row: same session_id and 64-hex options_hash, controller initiator and
                       indicator_location, relay signing key, version in after_state (D60/D61)
  --expect-tool-command ID  command_received then command_finished for command_id ID in
                       state_inventory or app_management: relay signing key, controller
                       initiator, options_hash, result success, duration_ms,
                       after_state.implementation `shell` (D63)
  --expect-tool-denied  a command_rejected row for state_inventory or app_management with
                       result.status denied and error_code scope_denied (D63 UNENROLLED denial)
  --expect-disconnect-session ID  session_started then session_ended for session_id ID with
                       reason device_disconnected: session family, controller initiator and
                       indicator_location, relay signing key, success (D62)
  --expect-approval-flow PKG  D66 two-approval flow for app.uninstall of PKG: an
                       approval_requested row (actor_type operator, approval_refs with the
                       request id), then two approval_granted rows after it with actor_type
                       approver and two distinct operator ids, then command_received and
                       command_finished for app.uninstall (app_management) with two distinct
                       approval_refs, destructive_action uninstall_enrolled_app, options_hash,
                       controller initiator/indicator, success and implementation shell;
                       after_state records the uninstalled package PKG
  --expect-unapproved-rejection  a command_rejected row for app.uninstall (app_management)
                       with result.status denied, error_code approval_required, fewer than
                       two approval_refs and destructive_action null (D66 destructive gate)
  --expect-campaign-lifecycle  D68 A: a hold_campaign row (actor_type operator, family
                       campaign, success, no approval_refs), a session_ended row with reason
                       campaign_held after it, then a resume_campaign row (actor_type
                       operator, family campaign, success, no approval_refs) and a
                       session_started row after the resume (sessions ended and came back)
  --expect-release  D68 B: a release_requested row (family enrollment, success, two distinct
                       approval_refs, after_state.challenge_id), a failed release_code_entered
                       row (wrong_code or code_expired, attempts counted), then a successful
                       release_code_entered row (two distinct approval_refs), a campaign_ended
                       row after it with after_state.reason release and
                       after_state.enrollment_removed true, and a command_rejected row with
                       error_code campaign_released after the release (family not enrollment)
  --expect-campaign-end  D69: a campaign_ended row with reason campaign_ends_at (family
                       campaign, success, after_state.reason campaign_ends_at and
                       after_state.state campaign_ended), then a command_rejected row with
                       error_code campaign_ended (family not enrollment)
  --expect-install ID PKG  D70 A: command_received then command_finished for command_id ID
                       (action app.install, family app_management, relay signing key,
                       controller initiator, options_hash, result success, duration_ms,
                       after_state implementation shell, package PKG, 64-hex sha256 and a
                       non-empty version and apk_id)
  --expect-install-sha-mismatch ID  D70 A: a row for the app.install command ID with
                       error_code install_sha_mismatch (failed/denied), after_state package,
                       sha256 (expected) and actual_sha256 (different, 64-hex each)
  --expect-p2p         D82 (Slice 17): P2P transport rows: every row carries transport
                       relay|p2p; p2p_arm_opened (initiator controller, indicator controller),
                       p2p_handshake_rejected (unknown_knocker negative case),
                       p2p_session_established with after_state.candidate_pair_type in
                       host|srflx|relay|unknown, a state.get command_received + command_finished
                       with transport=p2p and status success, a denied app.uninstall
                       (command_rejected, approval_required) with transport=p2p, session_ended
                       with transport=p2p reason controller_closed, and p2p_arm_closed reason
                       window_expired.
  --expect-queue-replay ID  D70 B: the queued command ID was replayed and executed: the same
                       checks as --expect-tool-command (command_received then command_finished,
                       status success, implementation shell)
  --expect-onboard     D110-D125 (Slice 23/24): onboarding supervisor rows: onboard_wait
                       (reason, once per state change; locked/offline reason present), exactly
                       one successful onboard_attempt (end_reason=done, walk_ms within the 90 s
                       bound, curtain_ms within the 120 s cap, transport wireless|fixed with
                       port 5555 for fixed, D119 switch proof spare_port=5557 spare_verified and
                       back_on_fixed true, already_listening_5555 and service.adb.tcp.port
                       before/after recorded), privilege_durability granted=true, onboard_backoff
                       failures count when present, adb_enabled true with source, shell_unavailable
                       reason when present, handoff_offered/handoff_shared/handoff_prompted rows,
                       and the walk rows onboarding_step x6 + pairing_attempted/pairing_succeeded/
                       shell_verified all transport=p2p.
"""
import hashlib
import json
import sys

EXCLUDED = {"this_hash", "ingest_status", "relay_chain"}
ONBOARDING_EVENTS = ["onboarding_step"] * 6 + [
    "pairing_attempted",
    "pairing_succeeded",
    "shell_verified",
]
HEX64 = set("0123456789abcdef")


def canonical(row):
    return json.dumps(row, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")


def verify_chain(rows):
    prev = None
    for i, row in enumerate(rows, start=1):
        if row.get("seq") != i:
            return False, f"seq mismatch at row {i}: {row.get('seq')!r}"
        if i == 1:
            if row.get("prev_hash") is not None:
                return False, "seq 1 prev_hash is not null"
            material = bytes(32)
        else:
            if row.get("prev_hash") != prev:
                return False, f"prev_hash mismatch at seq {i}"
            material = bytes.fromhex(prev)
        body = {k: v for k, v in row.items() if k not in EXCLUDED}
        computed = hashlib.sha256(material + canonical(body)).hexdigest()
        if row.get("this_hash") != computed:
            return False, f"this_hash mismatch at seq {i}"
        prev = row["this_hash"]
    return True, f"{len(rows)} rows verified"


def is_hex64(value):
    return isinstance(value, str) and len(value) == 64 and set(value) <= HEX64


def check_onboarding(rows):
    events = [r.get("event_type") for r in rows]
    if events != ONBOARDING_EVENTS:
        return False, f"event sequence is {events}, expected {ONBOARDING_EVENTS}"
    for i in range(6):
        row = rows[i]
        if row.get("step") != i + 1:
            return False, f"seq {i + 1} onboarding_step has step={row.get('step')!r}, expected {i + 1}"
        if not isinstance(row.get("step_name"), str) or not row["step_name"]:
            return False, f"seq {i + 1} onboarding_step has no step_name"
        result = row.get("result")
        if not isinstance(result, dict) or result.get("status") != "success":
            return False, f"seq {i + 1} onboarding_step result is not success: {result!r}"
    return True, "6 onboarding_step rows (steps 1-6), then pairing_attempted, pairing_succeeded, shell_verified"


def result_status(row):
    result = row.get("result")
    return result.get("status") if isinstance(result, dict) else None


def check_tunnel(rows):
    opened = [r for r in rows if r.get("event_type") == "adb_tunnel_opened"]
    closed = [r for r in rows if r.get("event_type") == "adb_tunnel_closed"]
    if not opened:
        return False, "no adb_tunnel_opened row in the ledger"
    if not closed:
        return False, "no adb_tunnel_closed row in the ledger"
    for row in opened + closed:
        label = f"seq {row.get('seq')} {row.get('event_type')}"
        if not isinstance(row.get("session_id"), str) or not row["session_id"]:
            return False, f"{label} has no session_id"
        if not is_hex64(row.get("options_hash")):
            return False, f"{label} has no 64-hex options_hash"
        if row.get("initiator") != "controller" or row.get("indicator_location") != "controller":
            return False, f"{label} initiator/indicator_location must be controller (D21)"
        if not isinstance(row.get("signing_key_id"), str) or not row["signing_key_id"]:
            return False, f"{label} has no signing_key_id (relay-signed command)"
        if result_status(row) != "success":
            return False, f"{label} result is not success: {row.get('result')!r}"
    pairs = []
    used_closed = set()
    for op in opened:
        match = None
        for cl in closed:
            if cl.get("seq") in used_closed:
                continue
            if cl.get("seq") > op.get("seq") and cl.get("session_id") == op.get("session_id"):
                match = cl
                break
        if match is None:
            return False, f"adb_tunnel_opened seq {op.get('seq')} has no later adb_tunnel_closed with the same session_id"
        if match.get("options_hash") != op.get("options_hash"):
            return False, f"tunnel session {op.get('session_id')} options_hash differs between opened and closed"
        used_closed.add(match.get("seq"))
        pairs.append((op, match))
    if len(opened) != len(closed):
        return False, f"{len(opened)} adb_tunnel_opened rows but {len(closed)} adb_tunnel_closed rows"
    op, cl = pairs[-1]
    return True, (
        f"{len(pairs)} tunnel session(s); session_id={op['session_id']} "
        f"options_hash={op['options_hash']} reason={cl.get('reason')} "
        f"seq {op.get('seq')} opened -> seq {cl.get('seq')} closed"
    )


def check_relay_log(path, rows):
    try:
        with open(path, encoding="utf-8") as f:
            entries = [json.loads(line) for line in f if line.strip()]
    except Exception as e:
        return False, f"cannot read relay log {path}: {e}"
    opened = [r for r in entries if r.get("event_type") == "adb_tunnel_opened"]
    closed = [r for r in entries if r.get("event_type") == "adb_tunnel_closed"]
    if not opened or not closed:
        return False, f"relay log has opened={len(opened)} closed={len(closed)} events"
    ledger_opened = {r.get("session_id"): r.get("options_hash") for r in rows if r.get("event_type") == "adb_tunnel_opened"}
    ledger_closed = {r.get("session_id"): r.get("options_hash") for r in rows if r.get("event_type") == "adb_tunnel_closed"}
    for op in opened:
        sid = op.get("session_id")
        if sid not in ledger_opened:
            return False, f"relay opened session {sid!r} is not in the harness ledger"
        if op.get("options_hash") != ledger_opened[sid]:
            return False, f"relay opened session {sid} options_hash differs from the harness ledger"
        if not any(c.get("session_id") == sid for c in closed):
            return False, f"relay opened session {sid} has no relay close event"
        if sid not in ledger_closed or ledger_closed[sid] != op.get("options_hash"):
            return False, f"relay session {sid} close does not match the harness ledger"
        if not any(c.get("session_id") == sid and c.get("options_hash") == op.get("options_hash") for c in closed):
            return False, f"relay closed session {sid} options_hash differs from the opened event"
    last_open = opened[-1]
    last_close = [c for c in closed if c.get("session_id") == last_open.get("session_id")][-1]
    return True, (
        f"opened={len(opened)} closed={len(closed)}; session_id={last_open.get('session_id')} "
        f"options_hash={last_open.get('options_hash')} close_reason={last_close.get('reason')} "
        f"matches the harness ledger"
    )


def check_command(rows, command_id):
    received = [r for r in rows if r.get("event_type") == "command_received" and r.get("command_id") == command_id]
    finished = [r for r in rows if r.get("event_type") == "command_finished" and r.get("command_id") == command_id]
    if len(received) != 1:
        return False, f"expected 1 command_received row for {command_id}, found {len(received)}"
    if len(finished) != 1:
        return False, f"expected 1 command_finished row for {command_id}, found {len(finished)}"
    rec, fin = received[0], finished[0]
    if rec.get("seq") >= fin.get("seq"):
        return False, f"command_received seq {rec.get('seq')} is not before command_finished seq {fin.get('seq')}"
    for row in (rec, fin):
        label = f"seq {row.get('seq')} {row.get('event_type')}"
        if row.get("command_family") != "input_automation":
            return False, f"{label} command_family is {row.get('command_family')!r}, expected input_automation"
        if not is_hex64(row.get("options_hash")):
            return False, f"{label} has no 64-hex options_hash"
        if not isinstance(row.get("signing_key_id"), str) or not row["signing_key_id"]:
            return False, f"{label} has no signing_key_id"
        if row.get("initiator") != "controller" or row.get("indicator_location") != "controller":
            return False, f"{label} initiator/indicator_location must be controller"
        if not isinstance(row.get("session_id"), str) or not row["session_id"]:
            return False, f"{label} has no session_id"
    if rec.get("options_hash") != fin.get("options_hash"):
        return False, "options_hash differs between command_received and command_finished"
    if result_status(fin) != "success":
        return False, f"command_finished result is not success: {fin.get('result')!r}"
    duration = fin.get("duration_ms")
    if not isinstance(duration, int) or isinstance(duration, bool) or duration < 0:
        return False, f"command_finished duration_ms is invalid: {duration!r}"
    after = fin.get("after_state")
    if not isinstance(after, dict) or after.get("implementation") not in ("accessibility", "shell"):
        return False, f"command_finished after_state.implementation is invalid: {after!r}"
    return True, (
        f"command {command_id}: {fin.get('action')} received seq {rec.get('seq')} -> finished seq {fin.get('seq')} "
        f"status=success duration_ms={duration} implementation={after.get('implementation')} "
        f"options_hash={fin.get('options_hash')}"
    )


def check_controller_session(rows):
    started = [r for r in rows if r.get("event_type") == "session_started"]
    ended = [r for r in rows if r.get("event_type") == "session_ended"]
    if not started:
        return False, "no session_started row in the ledger"
    if not ended:
        return False, "no session_ended row in the ledger"
    for row in started + ended:
        label = f"seq {row.get('seq')} {row.get('event_type')}"
        if row.get("command_family") != "session":
            return False, f"{label} command_family is {row.get('command_family')!r}, expected session"
        if not isinstance(row.get("session_id"), str) or not row["session_id"]:
            return False, f"{label} has no session_id"
        if row.get("initiator") != "controller" or row.get("indicator_location") != "controller":
            return False, f"{label} initiator/indicator_location must be controller (D61)"
        if not isinstance(row.get("signing_key_id"), str) or not row["signing_key_id"]:
            return False, f"{label} has no signing_key_id (relay-signed command)"
        if result_status(row) != "success":
            return False, f"{label} result is not success: {row.get('result')!r}"
    if len(started) != len(ended):
        return False, f"{len(started)} session_started rows but {len(ended)} session_ended rows"
    used = set()
    pairs = []
    for st in started:
        match = None
        for en in ended:
            if en.get("seq") in used:
                continue
            if en.get("seq") > st.get("seq") and en.get("session_id") == st.get("session_id"):
                match = en
                break
        if match is None:
            return False, f"session_started seq {st.get('seq')} has no later session_ended with the same session_id"
        used.add(match.get("seq"))
        pairs.append((st, match))
    st, en = pairs[-1]
    return True, (
        f"{len(pairs)} controller session(s); session_id={st['session_id']} "
        f"seq {st.get('seq')} started -> seq {en.get('seq')} ended reason={en.get('reason')}"
    )


def check_scrcpy(rows):
    started = [r for r in rows if r.get("event_type") == "scrcpy_server_started"]
    stopped = [r for r in rows if r.get("event_type") == "scrcpy_server_stopped"]
    if not started:
        return False, "no scrcpy_server_started row in the ledger"
    if not stopped:
        return False, "no scrcpy_server_stopped row in the ledger"
    for row in started + stopped:
        label = f"seq {row.get('seq')} {row.get('event_type')}"
        if not is_hex64(row.get("options_hash")):
            return False, f"{label} has no 64-hex options_hash"
        if not isinstance(row.get("session_id"), str) or not row["session_id"]:
            return False, f"{label} has no session_id"
        if row.get("initiator") != "controller" or row.get("indicator_location") != "controller":
            return False, f"{label} initiator/indicator_location must be controller (D21)"
        if not isinstance(row.get("signing_key_id"), str) or not row["signing_key_id"]:
            return False, f"{label} has no signing_key_id (relay-signed command)"
        if result_status(row) != "success":
            return False, f"{label} result is not success: {row.get('result')!r}"
        after = row.get("after_state")
        if not isinstance(after, dict) or not isinstance(after.get("scrcpy_server_version"), str):
            return False, f"{label} after_state has no scrcpy_server_version: {after!r}"
    if len(started) != len(stopped):
        return False, f"{len(started)} scrcpy_server_started rows but {len(stopped)} scrcpy_server_stopped rows"
    used = set()
    pairs = []
    for st in started:
        match = None
        for sp in stopped:
            if sp.get("seq") in used:
                continue
            if (
                sp.get("seq") > st.get("seq")
                and sp.get("session_id") == st.get("session_id")
                and sp.get("options_hash") == st.get("options_hash")
            ):
                match = sp
                break
        if match is None:
            return False, f"scrcpy_server_started seq {st.get('seq')} has no later matching scrcpy_server_stopped"
        used.add(match.get("seq"))
        pairs.append((st, match))
    st, sp = pairs[-1]
    after = st.get("after_state") or {}
    return True, (
        f"{len(pairs)} scrcpy-server start/stop pair(s); session_id={st['session_id']} "
        f"options_hash={st['options_hash']} version={after.get('scrcpy_server_version')} "
        f"seq {st.get('seq')} started -> seq {sp.get('seq')} stopped reason={sp.get('reason')}"
    )


def check_tool_command(rows, command_id):
    received = [r for r in rows if r.get("event_type") == "command_received" and r.get("command_id") == command_id]
    finished = [r for r in rows if r.get("event_type") == "command_finished" and r.get("command_id") == command_id]
    if len(received) != 1:
        return False, f"expected 1 command_received row for {command_id}, found {len(received)}"
    if len(finished) != 1:
        return False, f"expected 1 command_finished row for {command_id}, found {len(finished)}"
    rec, fin = received[0], finished[0]
    if rec.get("seq") >= fin.get("seq"):
        return False, f"command_received seq {rec.get('seq')} is not before command_finished seq {fin.get('seq')}"
    for row in (rec, fin):
        label = f"seq {row.get('seq')} {row.get('event_type')}"
        if row.get("command_family") not in ("state_inventory", "app_management"):
            return False, f"{label} command_family is {row.get('command_family')!r}, expected state_inventory or app_management"
        if not is_hex64(row.get("options_hash")):
            return False, f"{label} has no 64-hex options_hash"
        if not isinstance(row.get("signing_key_id"), str) or not row["signing_key_id"]:
            return False, f"{label} has no signing_key_id"
        if row.get("initiator") != "controller" or row.get("indicator_location") != "controller":
            return False, f"{label} initiator/indicator_location must be controller"
        if not isinstance(row.get("session_id"), str) or not row["session_id"]:
            return False, f"{label} has no session_id"
    if rec.get("options_hash") != fin.get("options_hash"):
        return False, "options_hash differs between command_received and command_finished"
    if result_status(fin) != "success":
        return False, f"command_finished result is not success: {fin.get('result')!r}"
    duration = fin.get("duration_ms")
    if not isinstance(duration, int) or isinstance(duration, bool) or duration < 0:
        return False, f"command_finished duration_ms is invalid: {duration!r}"
    after = fin.get("after_state")
    if not isinstance(after, dict) or after.get("implementation") != "shell":
        return False, f"command_finished after_state.implementation is invalid: {after!r}"
    if after.get("packages") is not None:
        return False, "command_finished after_state must not store the package list (D63)"
    return True, (
        f"tool command {command_id}: {fin.get('action')} family={fin.get('command_family')} "
        f"received seq {rec.get('seq')} -> finished seq {fin.get('seq')} status=success "
        f"duration_ms={duration} implementation=shell options_hash={fin.get('options_hash')}"
    )


def check_tool_denied(rows):
    denied = [
        r for r in rows
        if r.get("event_type") == "command_rejected"
        and r.get("command_family") in ("state_inventory", "app_management")
        and result_status(r) == "denied"
        and (r.get("result") or {}).get("error_code") == "scope_denied"
    ]
    if not denied:
        return False, "no command_rejected row for state_inventory or app_management with scope_denied"
    row = denied[-1]
    if not is_hex64(row.get("options_hash")):
        return False, f"seq {row.get('seq')} command_rejected has no 64-hex options_hash"
    if not isinstance(row.get("session_id"), str) or not row["session_id"]:
        return False, f"seq {row.get('seq')} command_rejected has no session_id"
    if row.get("initiator") != "controller" or row.get("indicator_location") != "controller":
        return False, f"seq {row.get('seq')} command_rejected initiator/indicator_location must be controller"
    return True, (
        f"seq {row.get('seq')} command_rejected action={row.get('action')} "
        f"family={row.get('command_family')} error_code=scope_denied"
    )


def check_disconnect_session(rows, session_id):
    started = [r for r in rows if r.get("event_type") == "session_started" and r.get("session_id") == session_id]
    ended = [r for r in rows if r.get("event_type") == "session_ended" and r.get("session_id") == session_id]
    if len(started) != 1:
        return False, f"expected 1 session_started row for {session_id}, found {len(started)}"
    if len(ended) != 1:
        return False, f"expected 1 session_ended row for {session_id}, found {len(ended)}"
    st, en = started[0], ended[0]
    if en.get("seq") <= st.get("seq"):
        return False, f"session_ended seq {en.get('seq')} is not after session_started seq {st.get('seq')}"
    for row in (st, en):
        label = f"seq {row.get('seq')} {row.get('event_type')}"
        if row.get("command_family") != "session":
            return False, f"{label} command_family is {row.get('command_family')!r}, expected session"
        if row.get("initiator") != "controller" or row.get("indicator_location") != "controller":
            return False, f"{label} initiator/indicator_location must be controller (D62)"
        if not isinstance(row.get("signing_key_id"), str) or not row["signing_key_id"]:
            return False, f"{label} has no signing_key_id"
        if result_status(row) != "success":
            return False, f"{label} result is not success: {row.get('result')!r}"
        if not is_hex64(row.get("options_hash")):
            return False, f"{label} has no 64-hex options_hash"
    if en.get("reason") != "device_disconnected":
        return False, f"session {session_id} ended with reason {en.get('reason')!r}, expected device_disconnected"
    return True, (
        f"disconnect session {session_id}: seq {st.get('seq')} started -> seq {en.get('seq')} "
        f"ended reason=device_disconnected (D62)"
    )


def check_denied(rows):
    denied = [
        r for r in rows
        if r.get("event_type") == "command_rejected"
        and r.get("command_family") == "input_automation"
        and result_status(r) == "denied"
        and (r.get("result") or {}).get("error_code") == "scope_denied"
    ]
    if not denied:
        return False, "no command_rejected row for input_automation with scope_denied"
    row = denied[-1]
    if not is_hex64(row.get("options_hash")):
        return False, f"seq {row.get('seq')} command_rejected has no 64-hex options_hash"
    if not isinstance(row.get("session_id"), str) or not row["session_id"]:
        return False, f"seq {row.get('seq')} command_rejected has no session_id"
    if row.get("initiator") != "controller" or row.get("indicator_location") != "controller":
        return False, f"seq {row.get('seq')} command_rejected initiator/indicator_location must be controller"
    return True, (
        f"seq {row.get('seq')} command_rejected action={row.get('action')} error_code=scope_denied "
        f"options_hash={row.get('options_hash')}"
    )


def check_approval_flow(rows, package):
    # D68 adds a release approval_requested row (action release_requested); keep this check on
    # the D66 destructive app.uninstall request.
    requested = [
        r for r in rows
        if r.get("event_type") == "approval_requested"
        and (r.get("after_state") or {}).get("action") == "uninstall_enrolled_app"
    ]
    granted = [r for r in rows if r.get("event_type") == "approval_granted"]
    if not requested:
        return False, "no approval_requested row for uninstall_enrolled_app in the ledger"
    req = requested[-1]
    label = f"seq {req.get('seq')} approval_requested"
    if result_status(req) != "success":
        return False, f"{label} result is not success: {req.get('result')!r}"
    if req.get("command_family") != "approval":
        return False, f"{label} command_family is {req.get('command_family')!r}, expected approval"
    if req.get("actor_type") != "operator" or not isinstance(req.get("operator_id"), str) or not req["operator_id"]:
        return False, f"{label} must have actor_type operator and an operator_id"
    refs = req.get("approval_refs") or []
    if not refs or not isinstance(refs[0], str) or not refs[0]:
        return False, f"{label} has no approval request id in approval_refs"
    approval_id = refs[0]
    req_after = req.get("after_state") or {}
    if req_after.get("action") != "uninstall_enrolled_app":
        return False, f"{label} after_state.action is {req_after.get('action')!r}, expected uninstall_enrolled_app"
    grants = [
        g for g in granted
        if isinstance(g.get("seq"), int) and g["seq"] > req.get("seq") and approval_id in (g.get("approval_refs") or [])
    ]
    if len(grants) < 2:
        return False, f"expected at least 2 approval_granted rows after seq {req.get('seq')} for {approval_id}, found {len(grants)}"
    grants = grants[-2:]
    approvers = []
    for g in grants:
        glabel = f"seq {g.get('seq')} approval_granted"
        if g.get("actor_type") != "approver":
            return False, f"{glabel} actor_type is {g.get('actor_type')!r}, expected approver"
        if not isinstance(g.get("operator_id"), str) or not g["operator_id"]:
            return False, f"{glabel} has no operator_id"
        if g.get("command_family") != "approval":
            return False, f"{glabel} command_family is {g.get('command_family')!r}, expected approval"
        if result_status(g) != "success":
            return False, f"{glabel} result is not success: {g.get('result')!r}"
        approvers.append(g["operator_id"])
    if len(set(approvers)) < 2:
        return False, f"the two approval_granted rows must come from two distinct approvers: {approvers}"
    if req.get("operator_id") in approvers:
        return False, f"the requester {req.get('operator_id')} must not be one of the approvers: {approvers}"
    received = [
        r for r in rows
        if r.get("event_type") == "command_received"
        and r.get("action") == "app.uninstall"
        and r.get("command_family") == "app_management"
    ]
    if not received:
        return False, "no command_received row for app.uninstall (app_management)"
    rec = received[-1]
    fins = [r for r in rows if r.get("event_type") == "command_finished" and r.get("command_id") == rec.get("command_id")]
    if len(fins) != 1:
        return False, f"expected 1 command_finished row for {rec.get('command_id')}, found {len(fins)}"
    fin = fins[0]
    if rec.get("seq") <= max(g["seq"] for g in grants):
        return False, f"app.uninstall command_received seq {rec.get('seq')} is not after the second approval"
    if fin.get("seq") <= rec.get("seq"):
        return False, f"command_finished seq {fin.get('seq')} is not after command_received seq {rec.get('seq')}"
    for row in (rec, fin):
        rlabel = f"seq {row.get('seq')} {row.get('event_type')}"
        row_refs = row.get("approval_refs") or []
        if len(row_refs) < 2 or len(set(row_refs)) < 2:
            return False, f"{rlabel} must carry two distinct approval_refs, got {row_refs!r}"
        if row.get("destructive_action") != "uninstall_enrolled_app":
            return False, f"{rlabel} destructive_action is {row.get('destructive_action')!r}, expected uninstall_enrolled_app"
        if not is_hex64(row.get("options_hash")):
            return False, f"{rlabel} has no 64-hex options_hash"
        if not isinstance(row.get("signing_key_id"), str) or not row["signing_key_id"]:
            return False, f"{rlabel} has no signing_key_id"
        if row.get("initiator") != "controller" or row.get("indicator_location") != "controller":
            return False, f"{rlabel} initiator/indicator_location must be controller"
        if not isinstance(row.get("session_id"), str) or not row["session_id"]:
            return False, f"{rlabel} has no session_id"
    if rec.get("options_hash") != fin.get("options_hash"):
        return False, "options_hash differs between command_received and command_finished"
    if set(rec.get("approval_refs") or []) != set(fin.get("approval_refs") or []):
        return False, "approval_refs differ between command_received and command_finished"
    if result_status(fin) != "success":
        return False, f"command_finished result is not success: {fin.get('result')!r}"
    duration = fin.get("duration_ms")
    if not isinstance(duration, int) or isinstance(duration, bool) or duration < 0:
        return False, f"command_finished duration_ms is invalid: {duration!r}"
    fin_after = fin.get("after_state") or {}
    if fin_after.get("implementation") != "shell":
        return False, f"command_finished after_state.implementation is invalid: {fin_after!r}"
    if fin_after.get("package") != package:
        return False, f"command_finished after_state.package is {fin_after.get('package')!r}, expected {package}"
    return True, (
        f"approval flow: seq {req.get('seq')} approval_requested ({approval_id}) -> "
        f"seq {grants[0].get('seq')}/{grants[1].get('seq')} approval_granted by {approvers} -> "
        f"seq {rec.get('seq')} command_received app.uninstall -> seq {fin.get('seq')} command_finished "
        f"success implementation=shell package={package} approval_refs={sorted(set(fin.get('approval_refs') or []))}"
    )


def check_unapproved_rejection(rows):
    rejected = [
        r for r in rows
        if r.get("event_type") == "command_rejected"
        and r.get("action") == "app.uninstall"
        and r.get("command_family") == "app_management"
        and result_status(r) == "denied"
        and (r.get("result") or {}).get("error_code") == "approval_required"
    ]
    if not rejected:
        return False, "no command_rejected row for app.uninstall with approval_required"
    row = rejected[-1]
    refs = row.get("approval_refs") or []
    if len(refs) >= 2 and len(set(refs)) >= 2:
        return False, f"seq {row.get('seq')} rejected app.uninstall must carry fewer than two approval_refs, got {refs!r}"
    if row.get("destructive_action") is not None:
        return False, f"seq {row.get('seq')} rejected app.uninstall must have destructive_action null"
    if not is_hex64(row.get("options_hash")):
        return False, f"seq {row.get('seq')} command_rejected has no 64-hex options_hash"
    if not isinstance(row.get("signing_key_id"), str) or not row["signing_key_id"]:
        return False, f"seq {row.get('seq')} command_rejected has no signing_key_id"
    if row.get("initiator") != "controller" or row.get("indicator_location") != "controller":
        return False, f"seq {row.get('seq')} command_rejected initiator/indicator_location must be controller"
    if not isinstance(row.get("session_id"), str) or not row["session_id"]:
        return False, f"seq {row.get('seq')} command_rejected has no session_id"
    return True, (
        f"seq {row.get('seq')} command_rejected app.uninstall family=app_management "
        f"error_code=approval_required approval_refs={refs!r} destructive_action=null"
    )


def check_campaign_lifecycle(rows):
    holds = [r for r in rows if r.get("event_type") == "hold_campaign"]
    resumes = [r for r in rows if r.get("event_type") == "resume_campaign"]
    if not holds:
        return False, "no hold_campaign row in the ledger"
    if not resumes:
        return False, "no resume_campaign row in the ledger"
    hold = holds[-1]
    for row in (hold, resumes[-1]):
        label = f"seq {row.get('seq')} {row.get('event_type')}"
        if row.get("command_family") != "campaign":
            return False, f"{label} command_family is {row.get('command_family')!r}, expected campaign"
        if row.get("actor_type") != "operator" or not isinstance(row.get("operator_id"), str) or not row["operator_id"]:
            return False, f"{label} must have actor_type operator and an operator_id"
        if result_status(row) != "success":
            return False, f"{label} result is not success: {row.get('result')!r}"
        if row.get("approval_refs"):
            return False, f"{label} must have no approval_refs (operator role, no approvals): {row.get('approval_refs')!r}"
        if not isinstance(row.get("signing_key_id"), str) or not row["signing_key_id"]:
            return False, f"{label} has no signing_key_id"
    later = [r for r in resumes if isinstance(r.get("seq"), int) and r["seq"] > hold.get("seq", 0)]
    if not later:
        return False, f"no resume_campaign row after hold_campaign seq {hold.get('seq')}"
    resume = later[-1]
    ended = [
        r for r in rows
        if r.get("event_type") == "session_ended"
        and r.get("reason") == "campaign_held"
        and hold.get("seq", 0) < r.get("seq", 0) < resume.get("seq", 0)
    ]
    if not ended:
        return False, "no session_ended row with reason campaign_held between hold_campaign and resume_campaign"
    started = [
        r for r in rows
        if r.get("event_type") == "session_started" and r.get("seq", 0) > resume.get("seq", 0)
    ]
    if not started:
        return False, "no session_started row after resume_campaign (sessions did not come back)"
    return True, (
        f"seq {hold.get('seq')} hold_campaign ({hold.get('operator_id')}) -> "
        f"seq {ended[-1].get('seq')} session_ended reason=campaign_held -> "
        f"seq {resume.get('seq')} resume_campaign ({resume.get('operator_id')}) -> "
        f"seq {started[-1].get('seq')} session_started"
    )


def check_release(rows):
    requested = [r for r in rows if r.get("event_type") == "release_requested"]
    if not requested:
        return False, "no release_requested row in the ledger"
    req = requested[-1]
    refs = req.get("approval_refs") or []
    if len(refs) < 2 or len(set(refs)) < 2:
        return False, f"release_requested must carry two distinct approval_refs, got {refs!r}"
    if req.get("command_family") != "enrollment":
        return False, f"release_requested command_family is {req.get('command_family')!r}, expected enrollment"
    if result_status(req) != "success":
        return False, f"release_requested result is not success: {req.get('result')!r}"
    if not isinstance(req.get("signing_key_id"), str) or not req["signing_key_id"]:
        return False, "release_requested has no signing_key_id (relay-signed release.challenge)"
    req_after = req.get("after_state") or {}
    if not isinstance(req_after.get("challenge_id"), str) or not req_after["challenge_id"]:
        return False, f"release_requested after_state has no challenge_id: {req_after!r}"
    entered = [r for r in rows if r.get("event_type") == "release_code_entered"]
    if not entered:
        return False, "no release_code_entered row in the ledger"
    failed = [
        r for r in entered
        if result_status(r) == "failed"
        and (r.get("result") or {}).get("error_code") in ("wrong_code", "code_expired")
    ]
    success = [r for r in entered if result_status(r) == "success"]
    if not failed:
        return False, "no failed release_code_entered row (wrong/expired code path)"
    if not success:
        return False, "no successful release_code_entered row"
    wrong, done = failed[-1], success[-1]
    if wrong.get("seq", 0) >= done.get("seq", 0):
        return False, "wrong-code release_code_entered row is not before the successful one"
    for row in (wrong, done):
        label = f"seq {row.get('seq')} release_code_entered"
        if row.get("command_family") != "enrollment" or row.get("action") != "release.code":
            return False, f"{label} must be family enrollment action release.code"
        if not is_hex64(row.get("options_hash")):
            return False, f"{label} has no 64-hex options_hash"
        after = row.get("after_state") or {}
        attempts = after.get("attempts")
        if not isinstance(attempts, int) or isinstance(attempts, bool) or attempts < 1:
            return False, f"{label} did not count the attempt: {after!r}"
        if after.get("accepted") is not (row is done):
            return False, f"{label} after_state.accepted is wrong: {after!r}"
    done_refs = done.get("approval_refs") or []
    if len(done_refs) < 2 or len(set(done_refs)) < 2:
        return False, f"successful release_code_entered must carry two distinct approval_refs, got {done_refs!r}"
    ended = [
        r for r in rows
        if r.get("event_type") == "campaign_ended"
        and r.get("seq", 0) > done.get("seq", 0)
        and (r.get("after_state") or {}).get("reason") == "release"
    ]
    if not ended:
        return False, "no campaign_ended row with after_state.reason release after release_code_entered"
    end_row = ended[-1]
    if end_row.get("command_family") != "campaign" or result_status(end_row) != "success":
        return False, f"seq {end_row.get('seq')} campaign_ended must be family campaign success"
    end_after = end_row.get("after_state") or {}
    if end_after.get("enrollment_removed") is not True:
        return False, f"seq {end_row.get('seq')} campaign_ended after release must record enrollment_removed true: {end_after!r}"
    denied = [
        r for r in rows
        if r.get("event_type") == "command_rejected"
        and r.get("seq", 0) > done.get("seq", 0)
        and result_status(r) == "denied"
        and (r.get("result") or {}).get("error_code") == "campaign_released"
        and r.get("command_family") != "enrollment"
    ]
    if not denied:
        return False, "no command_rejected row with campaign_released after the release"
    return True, (
        f"seq {req.get('seq')} release_requested (approval_refs={sorted(set(refs))}) -> "
        f"seq {wrong.get('seq')} release_code_entered {wrong.get('result', {}).get('error_code')} "
        f"attempts={(wrong.get('after_state') or {}).get('attempts')} -> "
        f"seq {done.get('seq')} release_code_entered success -> "
        f"seq {end_row.get('seq')} campaign_ended reason=release enrollment_removed=true -> "
        f"seq {denied[-1].get('seq')} command_rejected {(denied[-1].get('result') or {}).get('error_code')}"
    )


def check_install(rows, command_id, package):
    received = [r for r in rows if r.get("event_type") == "command_received" and r.get("command_id") == command_id]
    finished = [r for r in rows if r.get("event_type") == "command_finished" and r.get("command_id") == command_id]
    if len(received) != 1:
        return False, f"expected 1 command_received row for {command_id}, found {len(received)}"
    if len(finished) != 1:
        return False, f"expected 1 command_finished row for {command_id}, found {len(finished)}"
    rec, fin = received[0], finished[0]
    if rec.get("seq") >= fin.get("seq"):
        return False, f"command_received seq {rec.get('seq')} is not before command_finished seq {fin.get('seq')}"
    for row in (rec, fin):
        label = f"seq {row.get('seq')} {row.get('event_type')}"
        if row.get("command_family") != "app_management" or row.get("action") != "app.install":
            return False, f"{label} must be action app.install family app_management"
        if not is_hex64(row.get("options_hash")):
            return False, f"{label} has no 64-hex options_hash"
        if not isinstance(row.get("signing_key_id"), str) or not row["signing_key_id"]:
            return False, f"{label} has no signing_key_id"
        if row.get("initiator") != "controller" or row.get("indicator_location") != "controller":
            return False, f"{label} initiator/indicator_location must be controller"
        if not isinstance(row.get("session_id"), str) or not row["session_id"]:
            return False, f"{label} has no session_id"
    if rec.get("options_hash") != fin.get("options_hash"):
        return False, "options_hash differs between command_received and command_finished"
    if result_status(fin) != "success":
        return False, f"command_finished result is not success: {fin.get('result')!r}"
    duration = fin.get("duration_ms")
    if not isinstance(duration, int) or isinstance(duration, bool) or duration < 0:
        return False, f"command_finished duration_ms is invalid: {duration!r}"
    after = fin.get("after_state") or {}
    if after.get("implementation") != "shell":
        return False, f"command_finished after_state.implementation is invalid: {after!r}"
    if after.get("package") != package:
        return False, f"command_finished after_state.package is {after.get('package')!r}, expected {package}"
    if not is_hex64(after.get("sha256")):
        return False, f"command_finished after_state has no 64-hex sha256: {after!r}"
    if not isinstance(after.get("version"), str) or not after["version"]:
        return False, f"command_finished after_state has no version: {after!r}"
    if not isinstance(after.get("apk_id"), str) or not after["apk_id"]:
        return False, f"command_finished after_state has no apk_id: {after!r}"
    return True, (
        f"app.install {command_id}: seq {rec.get('seq')} received -> seq {fin.get('seq')} finished "
        f"status=success package={package} version={after.get('version')} sha256={after.get('sha256')} "
        f"apk_id={after.get('apk_id')} implementation=shell options_hash={fin.get('options_hash')}"
    )


def check_install_sha_mismatch(rows, command_id):
    received = [r for r in rows if r.get("event_type") == "command_received" and r.get("command_id") == command_id]
    if not received:
        return False, f"no command_received row for {command_id}"
    hits = [
        r for r in rows
        if r.get("command_id") == command_id
        and (r.get("result") or {}).get("error_code") == "install_sha_mismatch"
    ]
    if not hits:
        return False, f"no row for {command_id} with error_code install_sha_mismatch"
    row = hits[-1]
    label = f"seq {row.get('seq')} {row.get('event_type')}"
    if row.get("event_type") not in ("command_finished", "command_rejected"):
        return False, f"{label} must be command_finished or command_rejected"
    if row.get("command_family") != "app_management" or row.get("action") != "app.install":
        return False, f"{label} must be action app.install family app_management"
    if result_status(row) not in ("failed", "denied"):
        return False, f"{label} result is not failed/denied: {row.get('result')!r}"
    if row.get("seq", 0) <= received[0].get("seq", 0):
        return False, f"{label} is not after command_received seq {received[0].get('seq')}"
    after = row.get("after_state") or {}
    if not isinstance(after.get("package"), str) or not after["package"]:
        return False, f"{label} after_state has no package: {after!r}"
    if not is_hex64(after.get("sha256")) or not is_hex64(after.get("actual_sha256")):
        return False, f"{label} after_state needs sha256 and actual_sha256 (64-hex each): {after!r}"
    if after["sha256"] == after["actual_sha256"]:
        return False, f"{label} expected and actual sha256 are equal: {after['sha256']}"
    return True, (
        f"install sha mismatch {command_id}: seq {received[0].get('seq')} received -> {label} "
        f"error_code=install_sha_mismatch package={after.get('package')} "
        f"expected={after.get('sha256')} actual={after.get('actual_sha256')}"
    )


def check_d71(rows):
    """D71 (Slice 16): persistence layer rows."""
    problems = []

    def finished(action):
        return [
            r for r in rows
            if r.get("event_type") == "command_finished" and r.get("action") == action
        ]

    priv = finished("persistence.privileges")
    if not priv:
        problems.append("no command_finished row for persistence.privileges")
    else:
        r = priv[-1]
        after = r.get("after_state") or {}
        if r.get("command_family") != "persistence":
            problems.append(f"persistence.privileges command_family is {r.get('command_family')!r}")
        if result_status(r) != "success":
            problems.append(f"persistence.privileges result is not success: {r.get('result')!r}")
        if after.get("device_admin") != "ok" or after.get("write_secure_settings") != "ok":
            problems.append(f"persistence.privileges after_state incomplete: {after!r}")

    ka_cmd = finished("persistence.keepalive")
    if not ka_cmd:
        problems.append("no command_finished row for persistence.keepalive")
    elif result_status(ka_cmd[-1]) != "success":
        problems.append(f"persistence.keepalive result is not success: {ka_cmd[-1].get('result')!r}")

    guard_cmd = finished("persistence.guard")
    if not guard_cmd:
        problems.append("no command_finished row for persistence.guard")
    elif result_status(guard_cmd[-1]) != "success":
        problems.append(f"persistence.guard result is not success: {guard_cmd[-1].get('result')!r}")

    display = finished("app.display_mode")
    modes = {(r.get("after_state") or {}).get("mode") for r in display}
    if not display:
        problems.append("no command_finished row for app.display_mode")
    elif "hidden" not in modes or "visible" not in modes:
        problems.append(f"app.display_mode rows do not cover hidden and visible: {sorted(m for m in modes if m)}")

    ka = [r for r in rows if r.get("event_type") == "keepalive_activated"]
    if not ka:
        problems.append("no keepalive_activated row")
    else:
        after = ka[-1].get("after_state") or {}
        if not isinstance(after.get("reason"), str) or not after["reason"]:
            problems.append(f"keepalive_activated row has no after_state.reason: {after!r}")

    sh = [r for r in rows if r.get("event_type") == "self_heal_activated"]
    if not sh:
        problems.append("no self_heal_activated row")

    armed = [r for r in rows if r.get("event_type") == "block_budget_armed"]
    if not armed:
        problems.append("no block_budget_armed row")
    else:
        r = armed[-1]
        a = r.get("after_state") or {}
        expires = r.get("block_expires_at") or a.get("block_expires_at")
        if not isinstance(expires, str) or not expires:
            problems.append(f"block_budget_armed row has no block_expires_at: seq {r.get('seq')}")
        if not isinstance(r.get("device_id"), str) or not r["device_id"]:
            problems.append(f"block_budget_armed row has no device_id: seq {r.get('seq')}")

    blocked = [r for r in rows if r.get("event_type") == "uninstall_prompt_blocked"]
    if not blocked:
        problems.append("no uninstall_prompt_blocked row")
    expired = [r for r in rows if r.get("event_type") == "block_budget_expired"]
    if not expired:
        problems.append("no block_budget_expired row")
    exhausted = [r for r in rows if r.get("event_type") == "block_budget_exhausted"]
    if not exhausted:
        problems.append("no block_budget_exhausted row")

    vis = [r for r in rows if r.get("event_type") == "launcher_visibility_changed"]
    vis_modes = {(r.get("after_state") or {}).get("mode") for r in vis}
    if "hidden" not in vis_modes or "visible" not in vis_modes:
        problems.append(f"launcher_visibility_changed rows do not cover hidden and visible: {sorted(m for m in vis_modes if m)}")

    disarm_rows = [r for r in rows if r.get("event_type") == "disarm_persistence"]
    if not disarm_rows:
        problems.append("no disarm_persistence row")
    else:
        r = disarm_rows[-1]
        refs = [x for x in (r.get("approval_refs") or []) if x]
        if r.get("destructive_action") != "disarm_persistence":
            problems.append(f"disarm_persistence row destructive_action is {r.get('destructive_action')!r}")
        if len(set(refs)) < 2:
            problems.append(f"disarm_persistence row needs two distinct approval_refs, got {refs!r}")
        if result_status(r) != "success":
            problems.append(f"disarm_persistence result is not success: {r.get('result')!r}")

    disarm_cmd = finished("persistence.disarm")
    if not disarm_cmd:
        problems.append("no command_finished row for persistence.disarm")
    else:
        r = disarm_cmd[-1]
        refs = [x for x in (r.get("approval_refs") or []) if x]
        if r.get("destructive_action") != "disarm_persistence":
            problems.append(f"persistence.disarm command_finished destructive_action is {r.get('destructive_action')!r}")
        if len(set(refs)) < 2:
            problems.append(f"persistence.disarm command_finished needs two distinct approval_refs, got {refs!r}")
        if result_status(r) != "success":
            problems.append(f"persistence.disarm result is not success: {r.get('result')!r}")
        after = r.get("after_state") or {}
        if after.get("enrollment_kept") is not True:
            problems.append(f"persistence.disarm after_state.enrollment_kept is {after.get('enrollment_kept')!r}")

    if problems:
        return False, "; ".join(problems)
    return True, (
        f"persistence.privileges + keepalive + guard + display_mode (hidden/visible) command rows; "
        f"keepalive_activated x{len(ka)}, self_heal_activated x{len(sh)}, block_budget_armed x{len(armed)}, "
        f"uninstall_prompt_blocked x{len(blocked)}, block_budget_expired x{len(expired)}, "
        f"block_budget_exhausted x{len(exhausted)}, launcher_visibility_changed x{len(vis)}, "
        f"disarm_persistence seq {disarm_rows[-1].get('seq')} with "
        f"{len(set(x for x in (disarm_rows[-1].get('approval_refs') or []) if x))} approval_refs"
    )


def check_campaign_end(rows):
    ended = [
        r for r in rows
        if r.get("event_type") == "campaign_ended" and r.get("reason") == "campaign_ends_at"
    ]
    if not ended:
        return False, "no campaign_ended row with reason campaign_ends_at in the ledger"
    row = ended[-1]
    label = f"seq {row.get('seq')} campaign_ended"
    if row.get("command_family") != "campaign":
        return False, f"{label} command_family is {row.get('command_family')!r}, expected campaign"
    if result_status(row) != "success":
        return False, f"{label} result is not success: {row.get('result')!r}"
    after = row.get("after_state") or {}
    if after.get("reason") != "campaign_ends_at":
        return False, f"{label} after_state.reason is {after.get('reason')!r}, expected campaign_ends_at"
    if after.get("state") != "campaign_ended":
        return False, f"{label} after_state.state is {after.get('state')!r}, expected campaign_ended"
    denied = [
        r for r in rows
        if r.get("event_type") == "command_rejected"
        and r.get("seq", 0) > row.get("seq", 0)
        and result_status(r) == "denied"
        and (r.get("result") or {}).get("error_code") == "campaign_ended"
        and r.get("command_family") != "enrollment"
    ]
    if not denied:
        return False, "no command_rejected row with campaign_ended after the campaign_ended row"
    return True, (
        f"seq {row.get('seq')} campaign_ended reason=campaign_ends_at state=campaign_ended -> "
        f"seq {denied[-1].get('seq')} command_rejected {(denied[-1].get('result') or {}).get('error_code')}"
    )



def check_p2p(rows):
    """D82/D83/D84/D85/D87/D89 (Slice 17/18): P2P rows over two armed windows.

    Window 1 (Node peer, negative driver): unknown knocker, wrong key, replay, expired
    nonce and five failed knocks -> p2p_arm_closed reason knock_flood.
    Window 2 (browser console): browser seat enrolled through two approvals, arm code typed
    in the page, state.get ok, app.uninstall denied, session end -> p2p_arm_closed reason
    session_ended.
    """
    problems = []
    transports = [r.get("transport") for r in rows]
    bad = [t for t in transports if t not in ("relay", "p2p")]
    if bad:
        problems.append(f"{len(bad)} rows carry an invalid or missing transport: {sorted(set(map(str, bad)))}")
    non_p2p = [r.get("event_type") for r in rows if r.get("transport") != "p2p"]
    if non_p2p:
        problems.append(f"{len(non_p2p)} rows are not transport=p2p: {sorted(set(map(str, non_p2p)))}")

    def after(r):
        return r.get("after_state") or {}

    arm = [r for r in rows if r.get("event_type") == "p2p_arm_opened" and r.get("transport") == "p2p"]
    if len(arm) < 3:
        problems.append(f"expected at least 3 p2p_arm_opened rows (negative window + console window + expiry window), got {len(arm)}")
    for a in arm:
        if after(a).get("initiator") != "controller":
            problems.append(f"p2p_arm_opened initiator is {after(a).get('initiator')!r}")
        if a.get("indicator_location") != "controller":
            problems.append(f"p2p_arm_opened indicator_location is {a.get('indicator_location')!r}")

    rejected = [r for r in rows if r.get("event_type") == "p2p_handshake_rejected" and r.get("transport") == "p2p"]
    codes = [(r.get("result") or {}).get("error_code") for r in rejected]
    if not rejected:
        problems.append("no p2p_handshake_rejected row (negative cases missing)")
    else:
        for need in ("unknown_knocker", "signature_invalid", "replayed_nonce", "expired_nonce"):
            if need not in codes:
                problems.append(f"p2p_handshake_rejected has no {need} case: {codes}")
        if codes.count("unknown_knocker") < 5:
            problems.append(f"expected at least 5 unknown_knocker rows (knock flood), got {codes.count('unknown_knocker')}")

    # D87: two local seat enrollments, each with two distinct approvers.
    enrolled = [r for r in rows if r.get("event_type") == "p2p_seat_enrolled" and r.get("transport") == "p2p"]
    if len(enrolled) < 2:
        problems.append(f"expected at least 2 p2p_seat_enrolled rows (peer seat + browser seat), got {len(enrolled)}")
    for e in enrolled:
        approvers = after(e).get("approvers") or []
        if len(set(approvers)) < 2:
            problems.append(f"p2p_seat_enrolled approvers are not two distinct ids: {approvers}")
        if e.get("command_family") != "enrollment":
            problems.append(f"p2p_seat_enrolled command_family is {e.get('command_family')!r}")
    if not [r for r in rows if r.get("event_type") == "approval_requested" and r.get("transport") == "p2p"]:
        problems.append("no approval_requested row with transport=p2p")
    if len([r for r in rows if r.get("event_type") == "approval_granted" and r.get("transport") == "p2p"]) < 4:
        problems.append("expected at least 4 approval_granted rows with transport=p2p (2 per seat)")

    established = [r for r in rows if r.get("event_type") == "p2p_session_established" and r.get("transport") == "p2p"]
    pair_type = None
    if not established:
        problems.append("no p2p_session_established row with transport=p2p")
    else:
        pair_type = after(established[0]).get("candidate_pair_type")
        if pair_type not in ("host", "prflx", "srflx", "relay", "unknown"):
            problems.append(f"candidate_pair_type is {pair_type!r}")

    recv = [r for r in rows if r.get("event_type") == "command_received" and r.get("action") == "state.get" and r.get("transport") == "p2p"]
    fin = [r for r in rows if r.get("event_type") == "command_finished" and r.get("action") == "state.get" and r.get("transport") == "p2p"]
    fin_ok = [r for r in fin if result_status(r) == "success"]
    if not recv or not fin_ok:
        problems.append("no state.get command_received + command_finished (success) with transport=p2p")
    elif not any(r.get("command_id") == fin_ok[0].get("command_id") for r in recv):
        problems.append("state.get command_received and command_finished command ids differ")

    denied = [
        r for r in rows
        if r.get("event_type") == "command_rejected"
        and r.get("transport") == "p2p"
        and r.get("action") == "app.uninstall"
        and result_status(r) == "denied"
        and (r.get("result") or {}).get("error_code") == "approval_required"
    ]
    if not denied:
        problems.append("no denied app.uninstall row (transport=p2p, approval_required)")

    ended = [r for r in rows if r.get("event_type") == "session_ended" and r.get("transport") == "p2p"]
    if not ended:
        problems.append("no session_ended row with transport=p2p")
    elif not any(r.get("reason") == "controller_closed" for r in ended):
        problems.append(f"session_ended reasons: {[r.get('reason') for r in ended]}")

    closed = [r for r in rows if r.get("event_type") == "p2p_arm_closed" and r.get("transport") == "p2p"]
    reasons = [after(r).get("reason") for r in closed]
    if not closed:
        problems.append("no p2p_arm_closed row with transport=p2p")
    else:
        if "session_ended" not in reasons:
            problems.append(f"no p2p_arm_closed reason session_ended (D83): {reasons}")
        if "knock_flood" not in reasons:
            problems.append(f"no p2p_arm_closed reason knock_flood (D85): {reasons}")
        if "window_expired" not in reasons:
            problems.append(f"no p2p_arm_closed reason window_expired (D93): {reasons}")

    ended_reasons = [r.get("reason") for r in ended]
    if "window_closed" not in ended_reasons:
        problems.append(f"no session_ended reason window_closed (window expiry mid-stream): {ended_reasons}")

    # D91/D93/D96 (Slice 19): video stream rows, fields and stop reasons.
    started = [r for r in rows if r.get("event_type") == "video_stream_started" and r.get("transport") == "p2p"]
    stopped = [r for r in rows if r.get("event_type") == "video_stream_stopped" and r.get("transport") == "p2p"]
    if len(started) < 2:
        problems.append(f"expected at least 2 video_stream_started rows (console window + expiry window), got {len(started)}")
    for r in started:
        a = after(r)
        for field in ("capture_source", "codec", "width", "height"):
            if a.get(field) in (None, ""):
                problems.append(f"video_stream_started seq {r.get('seq')} misses after_state.{field}")
        if a.get("capture_source") != "scrcpy":
            problems.append(f"video_stream_started capture_source is {a.get('capture_source')!r}")
        if a.get("codec") != "h264":
            problems.append(f"video_stream_started codec is {a.get('codec')!r}")
        if r.get("command_family") != "screen":
            problems.append(f"video_stream_started command_family is {r.get('command_family')!r}")
        if a.get("os_indicator") is not False:
            problems.append(f"video_stream_started os_indicator is {a.get('os_indicator')!r}")
    if len(stopped) < 2:
        problems.append(f"expected at least 2 video_stream_stopped rows, got {len(stopped)}")
    stop_reasons = []
    for r in stopped:
        a = after(r)
        for field in ("capture_source", "codec", "width", "height", "frames_sent", "bytes_sent", "duration_ms", "stop_reason"):
            if field not in a or a.get(field) is None:
                problems.append(f"video_stream_stopped seq {r.get('seq')} misses after_state.{field}")
        stop_reasons.append(a.get("stop_reason"))
        if r.get("command_family") != "screen":
            problems.append(f"video_stream_stopped command_family is {r.get('command_family')!r}")
    if "session_ended" not in stop_reasons:
        problems.append(f"no video_stream_stopped stop_reason session_ended: {stop_reasons}")
    if "window_expired" not in stop_reasons:
        problems.append(f"no video_stream_stopped stop_reason window_expired: {stop_reasons}")
    for r in stopped:
        a = after(r)
        if a.get("stop_reason") == "session_ended" and not (a.get("frames_sent") or 0) >= 3:
            problems.append(f"video stream in the console window sent only {a.get('frames_sent')} frames")
        if a.get("stop_reason") == "session_ended" and not (a.get("bytes_sent") or 0) > 0:
            problems.append("video stream in the console window sent 0 bytes")

    # D97: campaign commands over P2P are exercised in the CI emulator (not JVM-only).
    hold_rows = [r for r in rows if r.get("event_type") == "hold_campaign" and r.get("transport") == "p2p"]
    resume_rows = [r for r in rows if r.get("event_type") == "resume_campaign" and r.get("transport") == "p2p"]
    if not hold_rows:
        problems.append("no hold_campaign row with transport=p2p (campaign.hold over P2P)")
    if not resume_rows:
        problems.append("no resume_campaign row with transport=p2p (campaign.resume over P2P)")

    if problems:
        return False, "; ".join(problems)
    return True, (
        f"transport=p2p on all {len(rows)} rows; p2p_arm_opened x{len(arm)}; p2p_arm_closed reasons={sorted(set(reasons))}; "
        f"p2p_handshake_rejected {sorted(set(codes))} (unknown_knocker x{codes.count('unknown_knocker')}); "
        f"p2p_seat_enrolled x{len(enrolled)}; p2p_session_established candidate_pair_type={pair_type}; "
        f"state.get success + app.uninstall denied approval_required; session_ended {sorted(set(map(str, ended_reasons)))}; "
        f"video_stream_started x{len(started)}, video_stream_stopped x{len(stopped)} stop_reasons={stop_reasons}; "
        f"campaign rows over p2p hold={len(hold_rows)} resume={len(resume_rows)}"
    )


def check_onboard(rows):
    """D110-D117 (Slice 23): operator-absent onboarding on a provisioned unattended unit.

    New rows (all transport=p2p, family enrollment): onboard_wait (reason, once per state
    change; at least one locked/offline reason), onboard_attempt (start_reason, end_reason,
    curtain_ms, walk_ms, transport wireless|fixed|none; exactly one success with
    end_reason=done, walk within the 90 s bound), privilege_durability (granted) and
    onboard_backoff (failures count, only when the 24 h cap is hit). The walk itself wrote
    onboarding_step x6, pairing_attempted, pairing_succeeded and shell_verified (p2p).
    """
    problems = []

    def after(r):
        return r.get("after_state") or {}

    new_events = {
        "onboard_wait", "onboard_attempt", "onboard_backoff", "privilege_durability",
        "adb_enabled", "shell_unavailable", "handoff_offered", "handoff_shared", "handoff_prompted",
    }
    for r in rows:
        if r.get("event_type") in new_events:
            if r.get("transport") != "p2p":
                problems.append(f"seq {r.get('seq')} {r.get('event_type')} transport is {r.get('transport')!r}")
            if r.get("command_family") != "enrollment":
                problems.append(f"seq {r.get('seq')} {r.get('event_type')} family is {r.get('command_family')!r}")

    waits = [r for r in rows if r.get("event_type") == "onboard_wait"]
    if not waits:
        problems.append("no onboard_wait row")
    for w in waits:
        if not w.get("reason"):
            problems.append(f"seq {w.get('seq')} onboard_wait has no reason")
    wait_reasons = [w.get("reason") for w in waits]
    if waits and not any(reason in ("device_locked", "screen_off", "no_wifi") for reason in wait_reasons):
        problems.append(f"onboard_wait has no locked/offline reason: {wait_reasons}")

    attempts = [r for r in rows if r.get("event_type") == "onboard_attempt"]
    if not attempts:
        problems.append("no onboard_attempt row")
    ok_attempts = [
        a for a in attempts
        if result_status(a) == "success" and after(a).get("end_reason") == "done"
    ]
    if len(ok_attempts) != 1:
        problems.append(f"expected 1 successful onboard_attempt (end_reason=done), got {len(ok_attempts)} of {len(attempts)}")
    for a in attempts:
        a2 = after(a)
        for field in ("start_reason", "end_reason"):
            if not isinstance(a2.get(field), str) or not a2[field]:
                problems.append(f"seq {a.get('seq')} onboard_attempt misses after_state.{field}")
        for field in ("curtain_ms", "walk_ms"):
            value = a2.get(field)
            if not isinstance(value, (int, float)) or isinstance(value, bool) or value < 0:
                problems.append(f"seq {a.get('seq')} onboard_attempt misses after_state.{field}: {value!r}")
        if a2.get("transport") not in ("wireless", "fixed", "none"):
            problems.append(f"seq {a.get('seq')} onboard_attempt transport is {a2.get('transport')!r}")
        if result_status(a) == "success":
            if a2.get("end_reason") != "done":
                problems.append(f"seq {a.get('seq')} successful attempt end_reason {a2.get('end_reason')!r}")
            if (a2.get("walk_ms") or 0) <= 0:
                problems.append(f"seq {a.get('seq')} successful attempt walk_ms is not positive")
            if a2.get("transport") not in ("wireless", "fixed"):
                problems.append(f"seq {a.get('seq')} successful attempt transport is {a2.get('transport')!r}")
            if a2.get("transport") == "fixed" and a2.get("transport_port") != 5555:
                problems.append(f"seq {a.get('seq')} fixed transport port is {a2.get('transport_port')!r}")
            if (a2.get("walk_ms") or 0) > 95000:
                problems.append(f"seq {a.get('seq')} walk_ms {a2.get('walk_ms')} exceeds the 90 s bound")
            if (a2.get("curtain_ms") or 0) > 125000:
                problems.append(f"seq {a.get('seq')} curtain_ms {a2.get('curtain_ms')} exceeds the 120 s cap")
            # D119 (Slice 24): the real switch and the spare-port proof.
            if a2.get("transport") == "fixed":
                if a2.get("spare_port") != 5557:
                    problems.append(f"seq {a.get('seq')} successful attempt spare_port is {a2.get('spare_port')!r}")
                if a2.get("spare_verified") is not True:
                    problems.append(f"seq {a.get('seq')} successful attempt spare_verified is {a2.get('spare_verified')!r}")
                if a2.get("back_on_fixed") is not True:
                    problems.append(f"seq {a.get('seq')} successful attempt back_on_fixed is {a2.get('back_on_fixed')!r}")
                if not isinstance(a2.get("already_listening_5555"), bool):
                    problems.append(f"seq {a.get('seq')} successful attempt misses after_state.already_listening_5555")
                for key in ("service_adb_tcp_port_before", "service_adb_tcp_port_after"):
                    if not isinstance(a2.get(key), str):
                        problems.append(f"seq {a.get('seq')} successful attempt misses after_state.{key}")

    priv = [r for r in rows if r.get("event_type") == "privilege_durability"]
    if not priv:
        problems.append("no privilege_durability row")
    elif not any(after(p).get("granted") is True for p in priv):
        problems.append(f"privilege_durability granted: {[after(p).get('granted') for p in priv]}")
    for b in [r for r in rows if r.get("event_type") == "onboard_backoff"]:
        failures = after(b).get("failures")
        if not isinstance(failures, (int, float)) or isinstance(failures, bool) or failures < 1:
            problems.append(f"seq {b.get('seq')} onboard_backoff has no failures count")

    # D118-D125 (Slice 24): adb_enabled, shell_unavailable, hand-off rows.
    adb_rows = [r for r in rows if r.get("event_type") == "adb_enabled"]
    if not adb_rows:
        problems.append("no adb_enabled row")
    elif not any(after(r).get("adb_enabled") is True for r in adb_rows):
        problems.append(f"adb_enabled rows: {[after(r).get('adb_enabled') for r in adb_rows]}")
    for r in adb_rows:
        if not isinstance(after(r).get("source"), str) or not after(r).get("source"):
            problems.append(f"seq {r.get('seq')} adb_enabled misses after_state.source")

    for r in [r for r in rows if r.get("event_type") == "shell_unavailable"]:
        reason = after(r).get("reason") or r.get("reason")
        if not isinstance(reason, str) or not reason:
            problems.append(f"seq {r.get('seq')} shell_unavailable has no reason")

    offered = [r for r in rows if r.get("event_type") == "handoff_offered"]
    shared = [r for r in rows if r.get("event_type") == "handoff_shared"]
    prompted = [r for r in rows if r.get("event_type") == "handoff_prompted"]
    if not offered:
        problems.append("no handoff_offered row")
    for r in offered:
        o = after(r)
        if not isinstance(o.get("file"), str) or not o["file"].endswith(".apk"):
            problems.append(f"seq {r.get('seq')} handoff_offered after_state.file is {o.get('file')!r}")
        if not is_hex64(o.get("sha256")):
            problems.append(f"seq {r.get('seq')} handoff_offered has no 64-hex sha256")
        if o.get("type") != "application/vnd.android.package-archive":
            problems.append(f"seq {r.get('seq')} handoff_offered type is {o.get('type')!r}")
    if not shared:
        problems.append("no handoff_shared row")
    if offered and shared and min(r.get("seq") for r in shared) < min(r.get("seq") for r in offered):
        problems.append("handoff_shared precedes handoff_offered")
    if not prompted:
        problems.append("no handoff_prompted row")
    for r in prompted:
        pr = after(r)
        if pr.get("window_days") != 7 or pr.get("max_shows") != 3:
            problems.append(f"seq {r.get('seq')} handoff_prompted window/max is {pr.get('window_days')}/{pr.get('max_shows')}")
        c = pr.get("count")
        if not isinstance(c, int) or isinstance(c, bool) or c < 1 or c > 3:
            problems.append(f"seq {r.get('seq')} handoff_prompted count is {c!r}")

    # D127 (Slice 25): ice_config_applied rows: entry count and TURN flag only, never credentials.
    ice_rows = [r for r in rows if r.get("event_type") == "ice_config_applied"]
    if not ice_rows:
        problems.append("no ice_config_applied row")
    for r in ice_rows:
        if r.get("transport") != "p2p":
            problems.append(f"seq {r.get('seq')} ice_config_applied transport is {r.get('transport')!r}")
        if r.get("command_family") != "session":
            problems.append(f"seq {r.get('seq')} ice_config_applied family is {r.get('command_family')!r}")
        ic = after(r)
        extra = sorted(set(ic.keys()) - {"entries", "turn"})
        if extra:
            problems.append(f"seq {r.get('seq')} ice_config_applied after_state has extra keys {extra}")
        e = ic.get("entries")
        if not isinstance(e, int) or isinstance(e, bool) or e < 1 or e > 8:
            problems.append(f"seq {r.get('seq')} ice_config_applied entries is {e!r}")
        if not isinstance(ic.get("turn"), bool):
            problems.append(f"seq {r.get('seq')} ice_config_applied turn is {ic.get('turn')!r}")

    steps = [r for r in rows if r.get("event_type") == "onboarding_step" and result_status(r) == "success"]
    if len(steps) < 6:
        problems.append(f"expected 6 successful onboarding_step rows from the walk, got {len(steps)}")
    for event in ("pairing_attempted", "pairing_succeeded", "shell_verified"):
        found = [r for r in rows if r.get("event_type") == event and result_status(r) == "success"]
        if not found:
            problems.append(f"no successful {event} row from the walk")
        for r in found:
            if r.get("transport") != "p2p":
                problems.append(f"seq {r.get('seq')} {event} transport is {r.get('transport')!r} (walk rows are p2p)")

    if problems:
        return False, "; ".join(problems)
    ice_summary = [
        (after(r).get("entries"), after(r).get("turn")) for r in ice_rows
    ]
    chosen = after(ok_attempts[0])
    return True, (
        f"onboard_wait reasons={sorted(set(map(str, wait_reasons)))}; onboard_attempt x{len(attempts)} "
        f"(1 success end_reason=done walk_ms={chosen.get('walk_ms')} curtain_ms={chosen.get('curtain_ms')} "
        f"transport={chosen.get('transport')} port={chosen.get('transport_port')}); "
        f"privilege_durability granted={after(priv[-1]).get('granted')}; onboarding_step x{len(steps)}; "
        f"a_existing={chosen.get('a_existing')} a_fresh={chosen.get('a_fresh')} "
        f"b_fixed={chosen.get('b_fixed')} b_wifi_off={chosen.get('b_wifi_off')}; "
        f"adb_enabled x{len(adb_rows)}; switch spare_port={chosen.get('spare_port')} "
        f"spare_verified={chosen.get('spare_verified')} back_on_fixed={chosen.get('back_on_fixed')} "
        f"already_listening_5555={chosen.get('already_listening_5555')} "
        f"tcp_port={chosen.get('service_adb_tcp_port_before')}->{chosen.get('service_adb_tcp_port_after')}; "
        f"handoff_offered x{len(offered)} shared x{len(shared)} prompted x{len(prompted)}; "
        f"ice_config_applied={ice_summary}; "
        f"shell_unavailable={[(after(r).get('reason') or r.get('reason')) for r in rows if r.get('event_type') == 'shell_unavailable']}"
    )


def check_unattended(rows):
    """D104-D109 (Slice 22): unattended operation on a provisioned unit.

    Every row is transport=p2p. Two sessions from the console roster (first session, then a
    second after the device returned to idle) plus the negative cases (unenrolled knock,
    knock while a session is active). No arm code exists in this mode; the row that records
    the window is session_armed (window length from the knock, indicator policy off).
    """
    problems = []
    bad = [r.get("transport") for r in rows if r.get("transport") != "p2p"]
    if bad:
        problems.append(f"{len(bad)} rows are not transport=p2p: {sorted(set(map(str, bad)))}")

    def after(r):
        return r.get("after_state") or {}

    arm = [r for r in rows if r.get("event_type") == "p2p_arm_opened" and r.get("transport") == "p2p"]
    if len(arm) < 2:
        problems.append(f"expected at least 2 p2p_arm_opened rows (two unattended sessions), got {len(arm)}")
    for a in arm:
        budget = after(a).get("budget_ms") or 0
        if budget < 60000 or budget > 1800000:
            problems.append(f"p2p_arm_opened budget_ms {budget} outside 1..30 minutes")
        if after(a).get("initiator") != "controller":
            problems.append(f"p2p_arm_opened initiator is {after(a).get('initiator')!r}")

    armed = [r for r in rows if r.get("event_type") == "session_armed" and r.get("transport") == "p2p"]
    if len(armed) < 2:
        problems.append(f"expected at least 2 session_armed rows, got {len(armed)}")
    for a in armed:
        a2 = after(a)
        window_ms = a2.get("window_ms") or 0
        if window_ms < 60000 or window_ms > 1800000:
            problems.append(f"session_armed window_ms {window_ms} outside 1..30 minutes")
        if a2.get("window_min") != 5:
            problems.append(f"session_armed window_min is {a2.get('window_min')!r} (console asked 5)")
        if a2.get("mode") != "unattended":
            problems.append(f"session_armed mode is {a2.get('mode')!r}")
        if a2.get("indicator") is not False:
            problems.append(f"session_armed indicator is {a2.get('indicator')!r} (expected false, D108)")

    active = [r for r in rows if r.get("event_type") == "session_active" and r.get("transport") == "p2p"]
    if len(active) < 2:
        problems.append(f"expected at least 2 session_active rows, got {len(active)}")
    for a in active:
        a2 = after(a)
        if not a2.get("seat_id"):
            problems.append(f"session_active seq {a.get('seq')} misses after_state.seat_id")
        if a2.get("mode") != "unattended":
            problems.append(f"session_active mode is {a2.get('mode')!r}")

    established = [r for r in rows if r.get("event_type") == "p2p_session_established"]
    if len(established) < 2:
        problems.append(f"expected at least 2 p2p_session_established rows, got {len(established)}")
    for e in established:
        pair = after(e).get("candidate_pair_type")
        if pair not in ("host", "srflx", "prflx", "relay", "unknown"):
            problems.append(f"p2p_session_established candidate_pair_type is {pair!r}")

    rejected = [r for r in rows if r.get("event_type") == "p2p_handshake_rejected"]
    codes = [(r.get("result") or {}).get("error_code") for r in rejected]
    for need in ("unknown_knocker", "session_active"):
        if need not in codes:
            problems.append(f"p2p_handshake_rejected has no {need} case: {codes}")

    closed = [r for r in rows if r.get("event_type") == "p2p_arm_closed"]
    reasons = [after(r).get("reason") for r in closed]
    if "session_ended" not in reasons:
        problems.append(f"no p2p_arm_closed reason session_ended: {reasons}")
    ended = [r for r in rows if r.get("event_type") == "session_ended" and r.get("transport") == "p2p"]
    if len(ended) < 2 or any(r.get("reason") != "controller_closed" for r in ended):
        problems.append(f"session_ended rows: {[(r.get('reason')) for r in ended]}")

    recv = [r for r in rows if r.get("event_type") == "command_received" and r.get("action") == "state.get"]
    fin = [r for r in rows if r.get("event_type") == "command_finished" and r.get("action") == "state.get"]
    if len(recv) < 2 or len(fin) < 2:
        problems.append(f"expected 2 state.get command_received + command_finished, got {len(recv)} / {len(fin)}")
    if not all(result_status(r) == "success" for r in fin):
        problems.append(f"state.get finished status: {[result_status(r) for r in fin]}")
    if {r.get("command_id") for r in recv} != {r.get("command_id") for r in fin}:
        problems.append("state.get command_received and command_finished command ids differ")

    if any("arm_code" in (r.get("after_state") or {}) for r in rows):
        problems.append("an arm_code field is present in the ledger")

    if problems:
        return False, "; ".join(problems)
    return True, (
        f"transport=p2p on all {len(rows)} rows; p2p_arm_opened x{len(arm)}; session_armed x{len(armed)} "
        f"(window_min=5, indicator=false); session_active x{len(active)}; p2p_session_established x{len(established)}; "
        f"p2p_handshake_rejected {sorted(set(map(str, codes)))}; p2p_arm_closed reasons={sorted(set(map(str, reasons)))}; "
        f"session_ended x{len(ended)}; state.get finished x{len(fin)}; no arm code"
    )


def main():
    args = sys.argv[1:]
    expect_onboarding = "--expect-onboarding" in args
    expect_tunnel = "--expect-tunnel" in args
    expect_denied = "--expect-denied" in args
    expect_session = "--expect-session" in args
    expect_scrcpy = "--expect-scrcpy" in args
    expect_tool_denied = "--expect-tool-denied" in args
    expect_unapproved_rejection = "--expect-unapproved-rejection" in args
    expect_campaign_lifecycle = "--expect-campaign-lifecycle" in args
    expect_release = "--expect-release" in args
    expect_campaign_end = "--expect-campaign-end" in args
    expect_d71 = "--expect-d71" in args
    expect_p2p = "--expect-p2p" in args
    expect_unattended = "--expect-unattended" in args
    expect_onboard = "--expect-onboard" in args
    expect_installs = []
    expect_install_sha_mismatches = []
    expect_queue_replays = []
    expect_approval_flows = []
    expect_commands = []
    expect_shell_commands = []
    expect_tool_commands = []
    expect_disconnect_sessions = []
    relay_log = None
    rest = []
    i = 0
    while i < len(args):
        if args[i] == "--relay-log":
            if i + 1 >= len(args):
                print("usage: --relay-log needs a path")
                return 2
            relay_log = args[i + 1]
            i += 2
            continue
        if args[i] == "--expect-command":
            if i + 1 >= len(args):
                print("usage: --expect-command needs a command id")
                return 2
            expect_commands.append(args[i + 1])
            i += 2
            continue
        if args[i] == "--expect-shell-command":
            if i + 1 >= len(args):
                print("usage: --expect-shell-command needs a command id")
                return 2
            expect_shell_commands.append(args[i + 1])
            i += 2
            continue
        if args[i] == "--expect-tool-command":
            if i + 1 >= len(args):
                print("usage: --expect-tool-command needs a command id")
                return 2
            expect_tool_commands.append(args[i + 1])
            i += 2
            continue
        if args[i] == "--expect-install":
            if i + 2 >= len(args):
                print("usage: --expect-install needs a command id and a package name")
                return 2
            expect_installs.append((args[i + 1], args[i + 2]))
            i += 3
            continue
        if args[i] == "--expect-install-sha-mismatch":
            if i + 1 >= len(args):
                print("usage: --expect-install-sha-mismatch needs a command id")
                return 2
            expect_install_sha_mismatches.append(args[i + 1])
            i += 2
            continue
        if args[i] == "--expect-queue-replay":
            if i + 1 >= len(args):
                print("usage: --expect-queue-replay needs a command id")
                return 2
            expect_queue_replays.append(args[i + 1])
            i += 2
            continue
        if args[i] == "--expect-approval-flow":
            if i + 1 >= len(args):
                print("usage: --expect-approval-flow needs a package name")
                return 2
            expect_approval_flows.append(args[i + 1])
            i += 2
            continue
        if args[i] == "--expect-disconnect-session":
            if i + 1 >= len(args):
                print("usage: --expect-disconnect-session needs a session id")
                return 2
            expect_disconnect_sessions.append(args[i + 1])
            i += 2
            continue
        if not args[i].startswith("--"):
            rest.append(args[i])
        i += 1
    if not rest:
        print("usage: verify_ledger.py <ledger.jsonl> [--expect-onboarding] [--expect-tunnel] [--relay-log <path>] [--expect-command <id>] [--expect-denied]")
        return 2
    path = rest[0]
    try:
        with open(path, encoding="utf-8") as f:
            rows = [json.loads(line) for line in f if line.strip()]
    except Exception as e:
        print(f"LEDGER VERIFY FAIL: cannot read {path}: {e}")
        return 1
    if not rows:
        print("LEDGER VERIFY FAIL: no rows")
        return 1
    ok, msg = verify_chain(rows)
    print(f"chain: {'OK' if ok else 'BROKEN'} - {msg}")
    for r in rows:
        res = r.get("result", {})
        print(
            f"seq={r.get('seq')} event={r.get('event_type')} step={r.get('step')} "
            f"step_name={r.get('step_name')} action={r.get('action')} "
            f"session={r.get('session_id')} status={res.get('status')} error={res.get('error_code')}"
        )
    if not ok:
        print(f"LEDGER VERIFY FAIL: {msg}")
        return 1
    if expect_onboarding:
        ok2, msg2 = check_onboarding(rows)
        print(f"onboarding ledger: {'OK' if ok2 else 'MISMATCH'} - {msg2}")
        if not ok2:
            print(f"LEDGER VERIFY FAIL: {msg2}")
            return 1
    if expect_tunnel:
        ok3, msg3 = check_tunnel(rows)
        print(f"tunnel ledger: {'OK' if ok3 else 'MISMATCH'} - {msg3}")
        if not ok3:
            print(f"LEDGER VERIFY FAIL: {msg3}")
            return 1
    if relay_log:
        ok4, msg4 = check_relay_log(relay_log, rows)
        print(f"relay log: {'OK' if ok4 else 'MISMATCH'} - {msg4}")
        if not ok4:
            print(f"LEDGER VERIFY FAIL: {msg4}")
            return 1
    for command_id in expect_commands:
        ok5, msg5 = check_command(rows, command_id)
        print(f"command ledger: {'OK' if ok5 else 'MISMATCH'} - {msg5}")
        if not ok5:
            print(f"LEDGER VERIFY FAIL: {msg5}")
            return 1
    for command_id in expect_shell_commands:
        ok7, msg7 = check_command(rows, command_id)
        if ok7:
            fin = next(r for r in rows if r.get("event_type") == "command_finished" and r.get("command_id") == command_id)
            impl = (fin.get("after_state") or {}).get("implementation")
            if impl != "shell":
                ok7, msg7 = False, f"command {command_id} implementation is {impl!r}, expected shell (D60 fallback)"
        print(f"shell fallback ledger: {'OK' if ok7 else 'MISMATCH'} - {msg7}")
        if not ok7:
            print(f"LEDGER VERIFY FAIL: {msg7}")
            return 1
    if expect_session:
        ok8, msg8 = check_controller_session(rows)
        print(f"controller session ledger: {'OK' if ok8 else 'MISMATCH'} - {msg8}")
        if not ok8:
            print(f"LEDGER VERIFY FAIL: {msg8}")
            return 1
    if expect_scrcpy:
        ok9, msg9 = check_scrcpy(rows)
        print(f"scrcpy observation ledger: {'OK' if ok9 else 'MISMATCH'} - {msg9}")
        if not ok9:
            print(f"LEDGER VERIFY FAIL: {msg9}")
            return 1
    for command_id in expect_tool_commands:
        ok10, msg10 = check_tool_command(rows, command_id)
        print(f"tool command ledger: {'OK' if ok10 else 'MISMATCH'} - {msg10}")
        if not ok10:
            print(f"LEDGER VERIFY FAIL: {msg10}")
            return 1
    if expect_tool_denied:
        ok11, msg11 = check_tool_denied(rows)
        print(f"tool denied ledger: {'OK' if ok11 else 'MISMATCH'} - {msg11}")
        if not ok11:
            print(f"LEDGER VERIFY FAIL: {msg11}")
            return 1
    for session_id in expect_disconnect_sessions:
        ok12, msg12 = check_disconnect_session(rows, session_id)
        print(f"disconnect session ledger: {'OK' if ok12 else 'MISMATCH'} - {msg12}")
        if not ok12:
            print(f"LEDGER VERIFY FAIL: {msg12}")
            return 1
    for package in expect_approval_flows:
        ok13, msg13 = check_approval_flow(rows, package)
        print(f"approval flow ledger: {'OK' if ok13 else 'MISMATCH'} - {msg13}")
        if not ok13:
            print(f"LEDGER VERIFY FAIL: {msg13}")
            return 1
    if expect_unapproved_rejection:
        ok14, msg14 = check_unapproved_rejection(rows)
        print(f"unapproved rejection ledger: {'OK' if ok14 else 'MISMATCH'} - {msg14}")
        if not ok14:
            print(f"LEDGER VERIFY FAIL: {msg14}")
            return 1
    if expect_campaign_lifecycle:
        ok15, msg15 = check_campaign_lifecycle(rows)
        print(f"campaign lifecycle ledger: {'OK' if ok15 else 'MISMATCH'} - {msg15}")
        if not ok15:
            print(f"LEDGER VERIFY FAIL: {msg15}")
            return 1
    if expect_release:
        ok16, msg16 = check_release(rows)
        print(f"release ledger: {'OK' if ok16 else 'MISMATCH'} - {msg16}")
        if not ok16:
            print(f"LEDGER VERIFY FAIL: {msg16}")
            return 1
    if expect_d71:
        ok21, msg21 = check_d71(rows)
        print(f"d71 persistence ledger: {'OK' if ok21 else 'MISMATCH'} - {msg21}")
        if not ok21:
            print(f"LEDGER VERIFY FAIL: {msg21}")
            return 1
    if expect_p2p:
        ok22, msg22 = check_p2p(rows)
        print(f"p2p transport ledger: {'OK' if ok22 else 'MISMATCH'} - {msg22}")
        if not ok22:
            print(f"LEDGER VERIFY FAIL: {msg22}")
            return 1
    if expect_unattended:
        ok23, msg23 = check_unattended(rows)
        print(f"unattended ledger: {'OK' if ok23 else 'MISMATCH'} - {msg23}")
        if not ok23:
            print(f"LEDGER VERIFY FAIL: {msg23}")
            return 1
    if expect_onboard:
        ok24, msg24 = check_onboard(rows)
        print(f"onboard ledger: {'OK' if ok24 else 'MISMATCH'} - {msg24}")
        if not ok24:
            print(f"LEDGER VERIFY FAIL: {msg24}")
            return 1
    if expect_campaign_end:
        ok17, msg17 = check_campaign_end(rows)
        print(f"campaign end ledger: {'OK' if ok17 else 'MISMATCH'} - {msg17}")
        if not ok17:
            print(f"LEDGER VERIFY FAIL: {msg17}")
            return 1
    for command_id, package in expect_installs:
        ok18, msg18 = check_install(rows, command_id, package)
        print(f"install ledger: {'OK' if ok18 else 'MISMATCH'} - {msg18}")
        if not ok18:
            print(f"LEDGER VERIFY FAIL: {msg18}")
            return 1
    for command_id in expect_install_sha_mismatches:
        ok19, msg19 = check_install_sha_mismatch(rows, command_id)
        print(f"install sha mismatch ledger: {'OK' if ok19 else 'MISMATCH'} - {msg19}")
        if not ok19:
            print(f"LEDGER VERIFY FAIL: {msg19}")
            return 1
    for command_id in expect_queue_replays:
        ok20, msg20 = check_tool_command(rows, command_id)
        print(f"queue replay ledger: {'OK' if ok20 else 'MISMATCH'} - {msg20}")
        if not ok20:
            print(f"LEDGER VERIFY FAIL: {msg20}")
            return 1
    if expect_denied:
        ok6, msg6 = check_denied(rows)
        print(f"denied ledger: {'OK' if ok6 else 'MISMATCH'} - {msg6}")
        if not ok6:
            print(f"LEDGER VERIFY FAIL: {msg6}")
            return 1
    print("LEDGER VERIFY OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
