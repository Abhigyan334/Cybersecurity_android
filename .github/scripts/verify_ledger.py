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

Exit code 0 only when the chain verifies, and:
  --expect-onboarding  the ledger reads 6 onboarding_step rows, then pairing_attempted,
                       pairing_succeeded, shell_verified (D50)
  --expect-tunnel      the ledger contains an adb_tunnel_opened row followed by a matching
                       adb_tunnel_closed row (same session_id and options_hash, D21, D55 C)
  --relay-log          the relay-side tunnel log has the same opened/closed pair with the
                       same session_id and options_hash ("ledger events on both ends")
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


def main():
    args = sys.argv[1:]
    expect_onboarding = "--expect-onboarding" in args
    expect_tunnel = "--expect-tunnel" in args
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
        if not args[i].startswith("--"):
            rest.append(args[i])
        i += 1
    if not rest:
        print("usage: verify_ledger.py <ledger.jsonl> [--expect-onboarding] [--expect-tunnel] [--relay-log <path>]")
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
    print("LEDGER VERIFY OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
