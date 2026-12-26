#!/usr/bin/env python3
"""D59: read tap coordinates from a uiautomator XML dump and diff two dumps.

Usage:
  ui.py pick <dump.xml> [label,label,...]  first node whose text or content-desc matches -> {"text","x","y","bounds"}
  ui.py diff <before.xml> <after.xml>      -> {"changed": bool, "added": [...], "removed": [...]}
"""
import json
import re
import sys
import xml.etree.ElementTree as ET

# Known rows on the Android Settings main list. Coordinates are never hard-coded:
# they are read from the dump; only the row labels are known.
CANDIDATES = [
    "Battery",
    "Network & internet",
    "Apps",
    "Notifications",
    "Display",
    "Sound & vibration",
    "About phone",
]
CLOCK = re.compile(r"^\d{1,2}:\d{2}$")


def bounds(node):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
    if not m:
        return None
    x1, y1, x2, y2 = (int(v) for v in m.groups())
    if x2 <= x1 or y2 <= y1:
        return None
    return (x1, y1, x2, y2)


def pick(path, labels=None):
    root = ET.parse(path).getroot()
    for label in (labels or CANDIDATES):
        for node in root.iter("node"):
            text = (node.get("text") or "").strip()
            desc = (node.get("content-desc") or "").strip()
            if text != label and desc != label:
                continue
            b = bounds(node)
            if not b:
                continue
            return {
                "text": text or desc,
                "x": (b[0] + b[2]) // 2,
                "y": (b[1] + b[3]) // 2,
                "bounds": list(b),
            }
    return None


def texts(path):
    root = ET.parse(path).getroot()
    out = []
    for node in root.iter("node"):
        text = (node.get("text") or "").strip()
        if text and not CLOCK.match(text):
            out.append(text)
    return out


def main():
    if len(sys.argv) < 2:
        print("usage: ui.py pick <dump.xml> | ui.py diff <before.xml> <after.xml>")
        return 2
    command = sys.argv[1]
    if command == "pick":
        labels = sys.argv[3].split(",") if len(sys.argv) > 3 and sys.argv[3] else None
        target = pick(sys.argv[2], labels)
        print(json.dumps(target or {}))
        return 0 if target else 1
    if command == "diff":
        before, after = set(texts(sys.argv[2])), set(texts(sys.argv[3]))
        added = sorted(after - before)
        removed = sorted(before - after)
        changed = bool(added or removed)
        print(json.dumps({"changed": changed, "added": added[:8], "removed": removed[:8]}))
        return 0 if changed else 1
    print("unknown command: " + command)
    return 2


if __name__ == "__main__":
    sys.exit(main())
