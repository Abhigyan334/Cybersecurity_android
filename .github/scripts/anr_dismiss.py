#!/usr/bin/env python3
"""D102 (Slice 20): dismiss a system "isn't responding" dialog on the CI emulator.

The slow CI emulator sometimes shows a "Pixel Launcher isn't responding" dialog over the
app. This helper dumps the UI hierarchy, and when the dialog is present taps its "Wait"
button so the app stays on screen. It prints "dismissed" when it tapped, exits 0 either way
(best effort: never fails the caller). Optional argument: adb serial (defaults to
ANDROID_SERIAL).
"""
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

SERIAL = sys.argv[1] if len(sys.argv) > 1 else os.environ.get("ANDROID_SERIAL", "")
BOUNDS = re.compile(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]")


def adb(*args, timeout=20):
    cmd = ["adb"] + (["-s", SERIAL] if SERIAL else []) + list(args)
    try:
        return subprocess.run(cmd, check=False, capture_output=True, text=True, timeout=timeout).stdout or ""
    except Exception:
        return ""


def main():
    for _ in range(3):
        adb("shell", "rm", "-f", "/sdcard/ldah_anr.xml")
        adb("shell", "uiautomator", "dump", "/sdcard/ldah_anr.xml", timeout=15)
        xml = adb("exec-out", "cat", "/sdcard/ldah_anr.xml", timeout=15)
        if not xml.lstrip().startswith("<?xml"):
            time.sleep(0.6)
            continue
        try:
            root = ET.fromstring(xml)
        except Exception:
            time.sleep(0.6)
            continue
        nodes = list(root.iter("node"))
        if not any("isn't responding" in (n.get("text") or "") for n in nodes):
            return 0
        for n in nodes:
            if " ".join((n.get("text") or "").split()) == "Wait":
                m = BOUNDS.fullmatch(n.get("bounds") or "")
                if m:
                    x1, y1, x2, y2 = map(int, m.groups())
                    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                    print("dismissed")
                    time.sleep(1.0)
                    return 0
        return 0
    return 0


if __name__ == "__main__":
    sys.exit(main())
