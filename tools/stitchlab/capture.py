#!/usr/bin/env python3
"""Capture a scrolling session from the connected device with a fixed swipe step.

Why a script and not five adb commands by hand: `input swipe` returns as soon as
the gesture is injected, and X (and most feed apps) keep flinging for another
0.3-1.5 s. A screencap taken inside that window is a motion frame — mid-fling —
and every stitcher fails on it. This script settles the frame before capturing,
and refuses to emit duplicate frames.

Usage:
  ./capture.py --out /tmp/sess1 --count 6 [--swipe 800] [--delay 1.2]
  ./capture.py --out /tmp/sess1 --count 6 --app com.twitter.android
"""
from __future__ import annotations

import argparse
import hashlib
import os
import subprocess
import sys
import time

ADB = os.environ.get("ADB", "adb")


def adb(*args: str, binary: bool = False, timeout: int = 60):
    cmd = [ADB, *args]
    res = subprocess.run(cmd, capture_output=True, timeout=timeout)
    if binary:
        if res.returncode != 0:
            raise RuntimeError(f"{' '.join(cmd)} failed: {res.stderr.decode(errors='replace')}")
        return res.stdout
    if res.returncode != 0:
        raise RuntimeError(f"{' '.join(cmd)} failed: {res.stderr.decode(errors='replace')}")
    return res.stdout.decode(errors="replace")


def screencap() -> bytes:
    # exec-out, never `shell screencap -p /sdcard/x` + pull: the pull path
    # returns a black frame on several Lineage builds (CRLF mangling of the PNG).
    return adb("exec-out", "screencap", "-p", binary=True)


def wake() -> None:
    state = adb("shell", "dumpsys power")
    if "mWakefulness=Awake" not in state:
        adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        time.sleep(0.8)


def focus() -> str:
    out = adb("shell", "dumpsys window")
    for line in out.splitlines():
        if "mCurrentFocus" in line:
            return line.strip()
    return "<unknown>"


def settle(delay: float, max_wait: float = 4.0) -> bytes:
    """Capture once the screen stops changing.

    Polls until two consecutive captures hash equal, then returns the last one.
    A fixed sleep is not enough after a fast swipe: the fling tail makes the
    first capture a motion frame, and a stitcher cannot align motion frames.
    """
    deadline = time.time() + max_wait
    prev = screencap()
    time.sleep(delay)
    cur = screencap()
    while hashlib.md5(prev).hexdigest() != hashlib.md5(cur).hexdigest() and time.time() < deadline:
        prev = cur
        time.sleep(max(0.25, delay / 2))
        cur = screencap()
    return cur


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument("--count", type=int, default=6)
    ap.add_argument("--swipe", type=int, default=800, help="pixels to scroll per step")
    ap.add_argument("--duration", type=int, default=900, help="swipe duration (ms)")
    ap.add_argument("--delay", type=float, default=1.2)
    ap.add_argument("--seq", default=None, help="adb -s serial (default: only device)")
    ap.add_argument("--no-swipe-first", action="store_true",
                    help="capture frame 0 without scrolling first")
    args = ap.parse_args()

    global ADB
    if args.seq:
        ADB = f"{ADB} -s {args.seq}"

    os.makedirs(args.out, exist_ok=True)
    wake()
    print(f"focus: {focus()}")

    size = adb("shell", "wm", "size").strip()
    print(f"display: {size}")

    frames: list[str] = []
    hashes: list[str] = []
    for i in range(args.count):
        if i > 0 or not args.no_swipe_first:
            if i > 0:
                # 55% -> 20% of screen height: stays clear of the status bar and
                # of a bottom reply box, and is long enough to avoid the "drag
                # resistance" a short swipe hits inside a nested scroller.
                h = _screen_height(size)
                y0 = int(h * 0.55)
                y1 = y0 - args.swipe
                if y1 < int(h * 0.15):
                    y1 = int(h * 0.15)
                adb("shell", "input", "swipe", "540", str(y0), "540", str(y1), str(args.duration))
        png = settle(args.delay)
        digest = hashlib.md5(png).hexdigest()
        path = os.path.join(args.out, f"f{i:02d}.png")
        with open(path, "wb") as fh:
            fh.write(png)
        dup = " DUPLICATE" if hashes and digest == hashes[-1] else ""
        print(f"f{i:02d} {len(png):7d} B  md5={digest[:10]}{dup}")
        frames.append(path)
        hashes.append(digest)

    unique = len(set(hashes))
    print(f"\ncaptured {len(frames)} frames, {unique} unique")
    if unique < len(frames):
        print("WARNING: duplicate frames — the page did not scroll between captures.")
        print("  check that the foreground app is scrollable and that the swipe")
        print("  coordinates are inside the list, not on a fixed header.")
        return 2
    return 0


def _screen_height(wm_size: str) -> int:
    for token in wm_size.replace(":", " ").split():
        if "x" in token and token.replace("x", "").isdigit():
            return int(token.split("x")[1])
    return 2400


if __name__ == "__main__":
    sys.exit(main())
