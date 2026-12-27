#!/usr/bin/env python3
"""D102 (Slice 20): the v1.0 release gate.

The blocking lifecycle run (p2p-control) runs the whole operator story once: enroll a seat,
arm a window, bind over the data channel, first video frame, 10 s frame sample, input tap
round trip, end, ledger chain check, leftover process check. This script reads the artifacts
of that single run and prints ONE summary line with its numbers:

  RESULT: V1.0 GATE enroll=ok arm=ok bind_ms=... ...

Exit 0 only when every element holds; on failure it prints the missing elements and exits 1.
Usage: v1_gate.py [artifacts-dir]
"""
import json
import os
import sys

ART = sys.argv[1] if len(sys.argv) > 1 else "artifacts"


def text(name):
    path = os.path.join(ART, name)
    try:
        with open(path, errors="replace") as f:
            return f.read()
    except OSError:
        return ""


def load(name):
    try:
        with open(os.path.join(ART, name)) as f:
            return json.load(f)
    except Exception:
        return {}


def kv(name):
    out = {}
    for line in text(name).splitlines():
        line = line.strip()
        if "=" in line and not line.startswith("RESULT:"):
            k, _, v = line.partition("=")
            out[k.strip()] = v.strip()
    return out


def as_int(value, default=-1):
    try:
        return int(value)
    except Exception:
        return default


poll = text("p2p-poll.txt")
seat = load("p2p-console-seat.json")
connect = load("p2p-console-connect.json")
expiry = load("p2p-console-expiry.json")
reconnect = load("p2p-console-reconnect.json")
video = kv("p2p-video.txt")
ledger_check = text("p2p-ledger-check.txt")

problems = []


def need(cond, label):
    if not cond:
        problems.append(label)
    return bool(cond)


enroll_ok = need(seat.get("seat_display") and seat.get("seat_id"), "seat key generated on the page")
enroll_ok = need(poll.count("RESULT=seat_enrolled") >= 2, "two seats enrolled on the harness (peer + browser)") and enroll_ok
seat_fp = str(seat.get("seat_fingerprint") or "")
enroll_ok = need(len(seat_fp) == 8, "seat fingerprint shown") and enroll_ok

arm_ok = need(poll.count("RESULT=armed") >= 3, "three armed windows opened") and need(
    poll.count("RESULT=window closed") >= 2 and expiry.get("window_closing_reason") == "window_expired",
    "armed windows closed (two UI reads + the expiry window push)",
)

bind_ms = as_int(connect.get("arm_code_entry_to_channel_ms"))
bind_ok = need(bind_ms >= 0 and bool(connect.get("device_id")), "arm code entry -> channel bound")
first_frame_ms = as_int(connect.get("bind_to_first_frame_ms"))
first_frame_ok = need(
    first_frame_ms >= 0 and connect.get("capture_source") == "scrcpy" and connect.get("codec_string"),
    "bind -> first decoded frame (scrcpy)",
)
frames_10s = as_int(connect.get("frames_10s"))
frames_ok = need(frames_10s >= 3 and connect.get("canvas_non_uniform") is True, "10 s video sample with non-uniform canvas")
tap_rtt = as_int(connect.get("tap_round_trip_ms"))
tap_ok = need(
    tap_rtt >= 0
    and connect.get("input_status") == "ok"
    and connect.get("device_state_changed") is True,
    "input tap round trip (device state changed)",
)
end_ok = need(
    as_int(connect.get("frames_after_end"), 1) == 0
    and as_int(connect.get("frames_after_close"), 1) == 0
    and as_int(connect.get("session_end_wall_ms")) >= 0,
    "session end stops the stream (0 frames after)",
)
campaign_ok = need(
    connect.get("campaign_hold_status") == "ok" and connect.get("campaign_resume_status") == "ok",
    "campaign hold/resume over P2P",
)
diag_path = str(connect.get("diagnostics_path") or "none")
diag_pair = str(connect.get("diagnostics_pair_type") or "none")
diag_rtt = as_int(connect.get("diagnostics_rtt_ms"))
diag_arm = as_int(connect.get("diagnostics_arm_seconds_left"))
diag_ok = need(
    diag_pair in ("host", "srflx", "prflx", "relay")
    and diag_path in ("DIRECT", "RELAYED")
    and diag_path == ("RELAYED" if diag_pair == "relay" else "DIRECT")
    and diag_rtt >= 0
    and diag_arm > 0
    and as_int(connect.get("diagnostics_bytes_received")) > 0
    and connect.get("diagnostics_conn_state") == "bound"
    and connect.get("diagnostics_dom_path") == diag_path,
    "diagnostics panel (path, pair type, bytes, rtt, arm window left)",
)

expiry_ok = need(
    expiry.get("window_closing_reason") == "window_expired"
    and expiry.get("page_state") == "window_expired"
    and as_int(expiry.get("frames_after_close"), 1) == 0
    and as_int(expiry.get("frames_decoded_after_close"), 1) == 0
    and as_int(expiry.get("diagnostics_arm_seconds_left"), 1) == 0,
    "window expiry mid-stream (page says expired, 0 frames after)",
)
reconnect_ok = need(
    reconnect.get("second_arm_on_consumed_arm_refused") is True,
    "consumed arm code refused on reconnect",
)

ledger_ok = need(
    "LEDGER VERIFY OK" in ledger_check and "chain: OK" in ledger_check,
    "ledger chain verified off-device (--expect-p2p)",
)
video_ok = need(video.get("VIDEO_OK") == "1", "video evidence (p2p-video.txt VIDEO_OK=1)")
leftover = as_int(video.get("LEFTOVER_APP_PROCESS"), 99)
leftover_ok = need(leftover == 0, "0 leftover scrcpy app_process")
push_ms = as_int(video.get("WINDOW_CLOSING_PUSH_MS"))
push_ok = need(0 <= push_ms <= 2000, "window.closing push within 2 s")
arm_code_leak = text("p2p-poll.txt").count("RESULT: 0 arm codes across artifacts")
redaction_ok = need(arm_code_leak >= 1, "RESULT: 0 arm codes across artifacts")

fail = as_int(video.get("VIDEO_STARTED_ROWS"), 0) < 2 or as_int(video.get("VIDEO_STOPPED_ROWS"), 0) < 2
need(not fail, "video stream audit rows (started/stopped >= 2)")

if problems:
    print("RESULT: V1.0 GATE FAIL missing=" + ",".join(problems))
    sys.exit(1)

line = (
    "RESULT: V1.0 GATE"
    f" enroll=ok seat_fp={seat_fp}"
    " arm=ok"
    f" bind_ms={bind_ms}"
    f" first_frame_ms={first_frame_ms}"
    f" frames_10s={frames_10s}"
    f" tap_round_trip_ms={tap_rtt}"
    " end=ok"
    " ledger_chain_ok=1"
    f" leftover_processes={leftover}"
    f" canvas_non_uniform=1"
    f" window_closing_push_ms={push_ms}"
    f" diag_path={diag_path}"
    f" diag_pair={diag_pair}"
    f" diag_rtt_ms={diag_rtt}"
    f" arm_window_left_s={diag_arm}"
    f" budget_mb_per_hour={video.get('MB_PER_HOUR', 'none')}"
    f" hours_in_20gb={video.get('HOURS_IN_20GB', 'none')}"
)
print(line)
