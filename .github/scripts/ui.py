#!/usr/bin/env python3
"""Host-side uiautomator helper for the CI emulator scripts.

Reads the UI hierarchy with `uiautomator dump` and finds elements by text,
content description or resource id. Used by the D44/D46 emulator scripts as the
host-side stand-in for the Accessibility service.
"""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

BOUNDS = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


def adb(*args, check=True):
    # Slice 21: every adb call is bounded so a wedged emulator fails fast.
    try:
        return subprocess.run(["adb", *args], check=check, capture_output=True, text=True, timeout=30)
    except subprocess.TimeoutExpired:
        raise SystemExit("adb timed out: " + " ".join(args))


def dump_xml(retries=5):
    last = ""
    for _ in range(retries):
        try:
            adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
            out = adb("exec-out", "cat", "/sdcard/ui.xml").stdout
            if out.lstrip().startswith("<?xml"):
                return out
            last = out[:200]
        except subprocess.CalledProcessError as e:
            last = (e.stderr or e.stdout or "")[:200]
        time.sleep(1)
    raise SystemExit(f"uiautomator dump failed: {last}")


def nodes(xml):
    return list(ET.fromstring(xml).iter("node"))


def norm(s):
    return " ".join((s or "").split())


def center(bounds):
    m = BOUNDS.fullmatch(bounds or "")
    if not m:
        return None
    x1, y1, x2, y2 = map(int, m.groups())
    return (x1 + x2) // 2, (y1 + y2) // 2


def find_text(xml, text, exact):
    for n in nodes(xml):
        for attr in ("text", "content-desc"):
            value = norm(n.get(attr))
            if not value:
                continue
            if (value == text) if exact else (text in value):
                return n
    return None


def tap(node):
    c = center(node.get("bounds"))
    if c is None:
        raise SystemExit(f"element has no usable bounds: {node.get('bounds')}")
    adb("shell", "input", "tap", str(c[0]), str(c[1]))
    print(f"tapped {c[0]},{c[1]}")


def cmd_texts(xml):
    for n in nodes(xml):
        text = norm(n.get("text"))
        desc = norm(n.get("content-desc"))
        rid = n.get("resource-id") or ""
        if text or desc or rid:
            print(f'text="{text}" desc="{desc}" id="{rid}" bounds="{n.get("bounds")}"')


def cmd_tap_text(args):
    exact = args[0] == "--exact"
    rest = args[1:] if exact else args
    text = norm(rest[0])
    timeout = float(rest[1]) if len(rest) > 1 else 15.0
    deadline = time.time() + timeout
    while True:
        xml = dump_xml()
        n = find_text(xml, text, exact)
        if n is not None:
            tap(n)
            return
        if time.time() >= deadline:
            raise SystemExit(f"text not found: {text!r}")
        time.sleep(1.5)


def cmd_wait_text(args):
    text = norm(args[0])
    timeout = float(args[1]) if len(args) > 1 else 30.0
    deadline = time.time() + timeout
    while time.time() < deadline:
        if find_text(dump_xml(), text, exact=False) is not None:
            print(f"found: {text}")
            return
        time.sleep(1.5)
    raise SystemExit(f"text not found: {text!r}")


def cmd_text_resource(args):
    rid = args[0]
    timeout = float(args[1]) if len(args) > 1 else 15.0
    deadline = time.time() + timeout
    while True:
        for n in nodes(dump_xml()):
            if n.get("resource-id") == rid:
                value = norm(n.get("text"))
                if value:
                    print(value)
                    return
        if time.time() >= deadline:
            raise SystemExit(f"resource has no text: {rid}")
        time.sleep(1.5)


def cmd_tap_resource(args):
    rid = args[0]
    for n in nodes(dump_xml()):
        if n.get("resource-id") == rid:
            tap(n)
            return
    raise SystemExit(f"resource not found: {rid}")


def cmd_listen_ports():
    """Lists LISTEN sockets from /proc/net/tcp and /proc/net/tcp6 (hex ports)."""
    for path in ("/proc/net/tcp", "/proc/net/tcp6"):
        try:
            out = adb("shell", "cat", path).stdout
        except subprocess.CalledProcessError:
            continue
        for line in out.splitlines()[1:]:
            parts = line.split()
            if len(parts) < 4 or parts[3] != "0A":
                continue
            local = parts[1]
            if ":" not in local:
                continue
            port = int(local.rsplit(":", 1)[1], 16)
            print(f"LISTEN {path} port {port} local={local}")


def main():
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    cmd = sys.argv[1]
    args = sys.argv[2:]
    if cmd == "dump":
        print(dump_xml())
    elif cmd == "texts":
        cmd_texts(dump_xml())
    elif cmd == "tap-text":
        cmd_tap_text(args)
    elif cmd == "wait-text":
        cmd_wait_text(args)
    elif cmd == "text-resource":
        cmd_text_resource(args)
    elif cmd == "tap-resource":
        cmd_tap_resource(args)
    elif cmd == "listen-ports":
        cmd_listen_ports()
    else:
        raise SystemExit(f"unknown command: {cmd}")


if __name__ == "__main__":
    main()
