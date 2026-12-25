#!/usr/bin/env python3
"""D52 B: off-device re-verification of the harness audit ledger.

Recomputes the origin hash chain exactly as contracts/README.md (D20c) defines it:
  this_hash = lowercase_hex(SHA-256(prev_material || canonical_row))
  prev_material = 32 raw bytes of the previous row's this_hash, or 32 zero bytes for seq 1
  canonical_row = RFC 8785 canonical JSON of the row without this_hash, ingest_status,
                  relay_chain

All numbers in ledger rows are JSON integers (seq, step, uid, ports), which RFC 8785 and
Python json.dumps both print without a fraction.

Usage: verify_ledger.py <ledger.jsonl> [--expect-onboarding]
Exit code 0 only when the chain verifies (and, with --expect-onboarding, when the ledger
reads: 6 onboarding_step rows, then pairing_attempted, pairing_succeeded, shell_verified).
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


def main():
    args = sys.argv[1:]
    expect_onboarding = "--expect-onboarding" in args
    paths = [a for a in args if not a.startswith("--")]
    if not paths:
        print("usage: verify_ledger.py <ledger.jsonl> [--expect-onboarding]")
        return 2
    path = paths[0]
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
            f"status={res.get('status')} error={res.get('error_code')}"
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
    print("LEDGER VERIFY OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
