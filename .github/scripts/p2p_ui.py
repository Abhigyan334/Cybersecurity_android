#!/usr/bin/env python3
"""Host-side UI driver for the Slice 18 p2p-control job (D86/D87/D89).

Drives the harness Settings screen through `uiautomator dump` and `input`. Finds elements
by content description (the Settings fields and buttons set one). Never prints field text
for the arm code: the arm code is written straight to a host temp file (mode 600), never
to an artifact and never to stdout.

Commands:
  tap <desc>                      tap the element with this content description
  set <desc> <text>               replace the field's text (select all + input text)
  wait <desc> <prefix> [timeout]  wait until the element's text starts with prefix
  get <desc>                      print the element's text (status lines only)
  armcode <latest-file> <list-file>  wait for XXXX-XXXX-XXXX on arm_code_text, write to
                                  latest-file (mode 600) and append to list-file; prints nothing
"""
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

BOUNDS = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")
ARM_RE = re.compile(r"^[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}$")
SERIAL = os.environ.get("ANDROID_SERIAL", "")


def adb(*args, check=True, timeout=30):
    cmd = ["adb"] + (["-s", SERIAL] if SERIAL else []) + list(args)
    return subprocess.run(cmd, check=check, capture_output=True, text=True, timeout=timeout)


def dump_xml(retries=4):
    last = ""
    for _ in range(retries):
        try:
            adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
            out = adb("exec-out", "cat", "/sdcard/ui.xml").stdout
            if out.lstrip().startswith("<?xml"):
                return out
            last = out[:200]
        except Exception as e:  # noqa: BLE001
            last = str(e)[:200]
        time.sleep(0.8)
    raise SystemExit(f"uiautomator dump failed: {last}")


def norm(s):
    return " ".join((s or "").split())


def nodes(xml):
    return list(ET.fromstring(xml).iter("node"))


def find_desc(xml, desc):
    for n in nodes(xml):
        if n.get("content-desc") == desc:
            return n
    return None


def center(node):
    m = BOUNDS.fullmatch(node.get("bounds") or "")
    if not m:
        return None
    x1, y1, x2, y2 = map(int, m.groups())
    return (x1 + x2) // 2, (y1 + y2) // 2


def swipe(direction):
    # direction "up": content moves up (scrolls toward the end of the page)
    if direction == "up":
        adb("shell", "input", "swipe", "540", "1700", "540", "500", "250")
    else:
        adb("shell", "input", "swipe", "540", "500", "540", "1700", "250")
    time.sleep(0.4)


def locate(desc, timeout=60.0):
    deadline = time.time() + timeout
    step = 0
    while time.time() < deadline:
        xml = dump_xml()
        n = find_desc(xml, desc)
        if n is not None:
            c = center(n)
            if c is not None:
                return n
        # Scroll: first toward the top a few steps, then down through the page, then up.
        if step < 4:
            swipe("down")
        elif step < 16:
            swipe("up")
        elif step < 22:
            swipe("down")
        else:
            swipe("up")
        step += 1
    raise SystemExit(f"element not found: {desc}")


def type_text(text):
    # `input text` treats spaces as %s and some shell characters are special.
    safe = text.replace(" ", "%s")
    for ch in ["'", '"', "\\", "(", ")", "&", ";", "|", "<", ">", "$", "`", "*", "?", "[", "]", "{", "}", "!", "~"]:
        safe = safe.replace(ch, "\\" + ch)
    adb("shell", "input", "text", safe)


def tap(desc):
    n = locate(desc)
    x, y = center(n)
    adb("shell", "input", "tap", str(x), str(y))
    time.sleep(0.5)


def set_field(desc, value):
    n = locate(desc)
    x, y = center(n)
    adb("shell", "input", "tap", str(x), str(y))
    time.sleep(0.6)
    # Select all (CTRL_LEFT + A) then replace. Falls back to many DEL presses if unsupported.
    subprocess.run(["adb"] + (["-s", SERIAL] if SERIAL else []) + ["shell", "input", "keycombination", "113", "29"],
                   capture_output=True, text=True)
    time.sleep(0.3)
    # Delete the selection (no-op when keycombination was unsupported and nothing is selected).
    adb("shell", "input", "keyevent", "67", check=False)
    time.sleep(0.2)
    type_text(value)
    time.sleep(0.4)
    # Close the soft keyboard (BACK only closes the IME while it is showing).
    adb("shell", "input", "keyevent", "4")
    time.sleep(0.5)


def text_of(desc):
    n = locate(desc, timeout=8.0)
    return norm(n.get("text"))


def wait_text(desc, prefix, timeout=45.0):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        xml = dump_xml()
        n = find_desc(xml, desc)
        if n is not None:
            value = norm(n.get("text"))
            last = value
            if value.startswith(prefix):
                print(value)
                return
        time.sleep(0.7)
    raise SystemExit(f"timeout waiting for {desc} to start with {prefix!r}; last={last!r}")


def write_arm_codes(latest_file, list_file, timeout=30.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        xml = dump_xml()
        n = find_desc(xml, "arm_code_text")
        value = norm(n.get("text")) if n is not None else ""
        if ARM_RE.match(value):
            old = os.umask(0o077)
            try:
                with open(latest_file, "w") as f:
                    f.write(value + "\n")
                os.chmod(latest_file, 0o600)
                with open(list_file, "a") as f:
                    f.write(value + "\n")
                os.chmod(list_file, 0o600)
            finally:
                os.umask(old)
            print("arm code captured (value withheld)")
            return
        time.sleep(0.5)
    raise SystemExit("timeout waiting for the arm code on the Settings screen")


def main():
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    cmd = sys.argv[1]
    args = sys.argv[2:]
    if cmd == "tap":
        tap(args[0])
    elif cmd == "set":
        set_field(args[0], args[1])
    elif cmd == "wait":
        wait_text(args[0], args[1], float(args[2]) if len(args) > 2 else 30.0)
    elif cmd == "get":
        print(text_of(args[0]))
    elif cmd == "armcode":
        write_arm_codes(args[0], args[1])
    else:
        raise SystemExit(f"unknown command: {cmd}")


if __name__ == "__main__":
    main()
