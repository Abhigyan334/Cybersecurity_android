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


def dump_xml(retries=5):
    """Fresh UI hierarchy. Removes the old dump file first so a failed dump can never be read
    back as a stale hierarchy (uiautomator exits without writing when the screen is busy)."""
    last = ""
    for _ in range(retries):
        path = "/sdcard/ldah_ui.xml"
        adb("shell", "rm", "-f", path, check=False)
        try:
            r = adb("shell", "uiautomator", "dump", path, check=False, timeout=15)
            out = ((r.stdout or "") + (r.stderr or "")).strip()
        except subprocess.TimeoutExpired:
            out = "dump timed out"
        xml = adb("exec-out", "cat", path, check=False, timeout=15).stdout
        if xml.lstrip().startswith("<?xml"):
            return xml
        last = out[:160] or "no xml written"
        time.sleep(0.9)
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


_SCREEN = None


def screen_size():
    global _SCREEN
    if _SCREEN is None:
        try:
            out = adb("shell", "wm", "size", check=False).stdout
            m = re.search(r"(\d+)x(\d+)", out)
            _SCREEN = (int(m.group(1)), int(m.group(2))) if m else (1080, 2400)
        except Exception:  # noqa: BLE001
            _SCREEN = (1080, 2400)
    return _SCREEN


def anr_tap(xml):
    """The CI emulator sometimes shows a "Pixel Launcher isn't responding" dialog over the app.
    Tap "Wait" so the dialog goes away and the app stays on screen."""
    ns = nodes(xml)
    if not any("isn't responding" in (n.get("text") or "") for n in ns):
        return False
    for n in ns:
        if norm(n.get("text")) == "Wait":
            c = center(n)
            if c is not None:
                adb("shell", "input", "tap", str(c[0]), str(c[1]), check=False)
                print("dismissed a system ANR dialog (Wait)")
                time.sleep(1.2)
                return True
    return False


def swipe(direction):
    # direction "up": content moves up (scrolls toward the end of the page). Slow swipe so the
    # ScrollView does not fling past the element.
    if direction == "up":
        adb("shell", "input", "swipe", "540", "1500", "540", "700", "900")
    else:
        adb("shell", "input", "swipe", "540", "700", "540", "1500", "900")
    time.sleep(0.9)


def dump_visible(limit=36):
    """Compact list of visible text/desc values with bounds, for failure diagnostics. Arm code
    text is masked; seeds and keys are not on this screen."""
    out = []
    try:
        for n in nodes(dump_xml()):
            for attr in ("content-desc", "text"):
                v = norm(n.get(attr))
                if not v:
                    continue
                if ARM_RE.match(v) or "ARM CODE" in v:
                    v = "<arm-code-masked>"
                b = (n.get("bounds") or "").replace("][", "][")
                out.append(f"{v[:40]}@{b}")
                if len(out) >= limit:
                    return " | ".join(out)
    except Exception as e:  # noqa: BLE001
        return f"<dump failed: {e}>"
    return " | ".join(out)


def locate(desc, timeout=60.0, for_tap=True):
    deadline = time.time() + timeout
    step = 0
    last_swipe = 0.0
    while time.time() < deadline:
        xml = dump_xml()
        n = find_desc(xml, desc)
        if n is None and anr_tap(xml):
            last_swipe = time.time()
            continue
        if n is not None:
            c = center(n)
            if c is not None:
                # API 35 draws the app edge to edge: content under the status bar or the
                # navigation bar is visible to a dump but a tap there goes to the system bar.
                # Keep the tap point well inside the safe area.
                _, screen_h = screen_size()
                bottom_margin = 140 if for_tap else 40
                if c[1] < 170 or c[1] > screen_h - bottom_margin:
                    if time.time() - last_swipe >= 0.5:
                        swipe("down" if c[1] < 170 else "up")
                        last_swipe = time.time()
                    continue
                # After a swipe, confirm the bounds are stable before using them (no fling).
                if time.time() - last_swipe < 1.2:
                    time.sleep(0.8)
                    n2 = find_desc(dump_xml(), desc)
                    c2 = center(n2) if n2 is not None else None
                    if n2 is None or c2 is None or abs(c2[0] - c[0]) > 8 or abs(c2[1] - c[1]) > 8:
                        continue
                    return n2
                return n
        # Scroll: go to the top once, then scan down the page (the Settings page is only a
        # little taller than one screen), then alternate.
        if step == 0:
            swipe("down")
        elif step <= 4:
            swipe("up")
        elif step <= 8:
            swipe("down")
        else:
            swipe("up")
        last_swipe = time.time()
        step += 1
    raise SystemExit(f"element not found: {desc}; visible: {dump_visible()}")


def type_text(text):
    # `input text` treats spaces as %s and some shell characters are special.
    safe = text.replace(" ", "%s")
    for ch in ["'", '"', "\\", "(", ")", "&", ";", "|", "<", ">", "$", "`", "*", "?", "[", "]", "{", "}", "!", "~"]:
        safe = safe.replace(ch, "\\" + ch)
    adb("shell", "input", "text", safe)


def ime_shown():
    try:
        out = adb("shell", "dumpsys", "input_method").stdout
        return "mInputShown=true" in out
    except Exception:  # noqa: BLE001
        return False


def hide_ime():
    if ime_shown():
        adb("shell", "input", "keyevent", "4")
        time.sleep(0.6)


def tap(desc):
    hide_ime()
    n = locate(desc)
    x, y = center(n)
    adb("shell", "input", "tap", str(x), str(y))
    print(f"tap {desc} at {x},{y}")
    time.sleep(0.6)


def node_state(desc):
    """(focused, text) of the element right now; focused is None when it is not on screen."""
    try:
        n = find_desc(dump_xml(), desc)
    except SystemExit:
        return None, ""
    if n is None:
        return None, ""
    return n.get("focused") == "true", norm(n.get("text"))


def ime_state():
    try:
        out = adb("shell", "dumpsys", "input_method", check=False, timeout=15).stdout
        shown = "true" if "mInputShown=true" in out else "false"
        m = re.search(r"mServedView=([^\n]+)", out)
        served = m.group(1).strip()[:70] if m else "?"
        return f"ime_shown={shown} served={served}"
    except Exception as e:  # noqa: BLE001
        return f"ime_err={e}"


def dismiss_anrs(max_rounds=4):
    """Tap Wait on any system "isn't responding" dialog covering the app (slow CI emulator)."""
    for _ in range(max_rounds):
        try:
            xml = dump_xml()
        except SystemExit:
            time.sleep(1.0)
            continue
        if not anr_tap(xml):
            return
        time.sleep(0.6)


def set_field(desc, value):
    hide_ime()
    last = None
    for attempt in range(10):
        dismiss_anrs()
        n = locate(desc)
        x, y = center(n)
        b = n.get("bounds") or "?"
        m = BOUNDS.fullmatch(b)
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            y = (y1 + y2) // 2
            # Alternate between the field centre and a point near its left edge.
            x = (x1 + 60) if attempt % 2 == 0 else x
        adb("shell", "input", "tap", str(x), str(y))
        time.sleep(1.2)
        dismiss_anrs()
        foc, cur = node_state(desc)
        ime1 = ime_state()
        if foc is not True:
            # Tap once more; an ANR dialog or the soft keyboard may have taken the first tap.
            dismiss_anrs()
            adb("shell", "input", "tap", str(x), str(y))
            time.sleep(1.2)
            dismiss_anrs()
            foc, cur = node_state(desc)
        if foc is not True:
            print(f"set {desc} not focused attempt {attempt + 1} at {x},{y}; retrying")
            time.sleep(1.5)
            continue
        # Clear the field reliably: move to the end, then send enough DEL key events in one
        # `input keyevent` call (longest Settings field is 57 characters).
        adb("shell", "input", "keyevent", "123", check=False)
        adb("shell", "input", "keyevent", *(["67"] * 90), check=False)
        time.sleep(0.4)
        after_clear = norm(node_state(desc)[1])
        if value:
            type_text(value)
        time.sleep(0.8)
        # Close the soft keyboard only when it is actually showing: BACK on a hardware-keyboard
        # AVD would otherwise leave the Settings screen.
        hide_ime()
        dismiss_anrs()
        actual = norm(locate(desc, timeout=20.0).get("text"))
        if actual == value:
            print(f"set {desc} at {x},{y}")
            return
        last = actual
        print(
            f"set {desc} mismatch attempt {attempt + 1} at {x},{y} bounds={b}: focused={foc} "
            f"len_after_clear={len(after_clear)} len_now={len(actual)} want={len(value)} {ime1}"
        )
    raise SystemExit(f"set {desc} failed: field text does not match; got {last!r}, want {value!r}; visible: {dump_visible()}")


def text_of(desc):
    n = locate(desc, timeout=40.0, for_tap=False)
    return norm(n.get("text"))


def wait_text(desc, prefix, timeout=45.0):
    start = time.time()
    # Bring the element into view first; this may take a few slow swipes on the emulator.
    try:
        locate(desc, timeout=min(timeout, 30.0), for_tap=False)
    except SystemExit:
        raise SystemExit(f"{desc} not found on the Settings screen; visible: {dump_visible()}")
    # Then poll its text (the result appears shortly after the tap).
    deadline = start + timeout + 15.0
    last = None
    while time.time() < deadline:
        n = None
        try:
            xml = dump_xml()
            if anr_tap(xml):
                time.sleep(0.6)
                continue
            n = find_desc(xml, desc)
        except SystemExit:
            n = None
        if n is not None:
            value = norm(n.get("text"))
            last = value
            if value.startswith(prefix):
                print(value)
                return
        time.sleep(0.7)
    raise SystemExit(f"timeout waiting for {desc} to start with {prefix!r}; last={last!r}; visible: {dump_visible()}")


def write_arm_codes(latest_file, list_file, timeout=30.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        n = None
        try:
            xml = dump_xml()
            if anr_tap(xml):
                time.sleep(0.6)
                continue
            n = find_desc(xml, "arm_code_text")
        except SystemExit:
            n = None
        if n is None:
            try:
                n = locate("arm_code_text", timeout=min(20.0, max(3.0, deadline - time.time())), for_tap=False)
            except SystemExit:
                n = None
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
    elif cmd == "dismiss":
        try:
            anr_tap(dump_xml())
        except SystemExit:
            pass
    else:
        raise SystemExit(f"unknown command: {cmd}")


if __name__ == "__main__":
    main()
