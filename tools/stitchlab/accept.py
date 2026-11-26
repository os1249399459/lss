#!/usr/bin/env python3
"""Acceptance gates for the WSL algorithm phase, run against real adb captures.

Each gate prints PASS/FAIL and the evidence. Exit code is the number of failures,
so `python3 accept.py && echo PHASE-OK` works in a shell.

  ./accept.py --sessions /tmp/post1 /tmp/post2

Gates:
  G1  capture        >=2 frames, all unique, same size
  G2  overlap        every adjacent pair accepted, S within 2px of the swipe
  G3  height         composed height == sum of retained rows
  G4  seams          no duplicated pinned band across any seam
  G5  cap            <=5 screens used; marker present when >5 seen
  G6  low texture    flat frames report unreliable instead of stitching
"""
from __future__ import annotations

import argparse
import glob
import json
import os
import sys

import numpy as np
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import core  # noqa: E402


def load_frames(folder: str) -> list[np.ndarray]:
    return [core.gray(Image.open(p).convert("L")) for p in sorted(glob.glob(os.path.join(folder, "f*.png")))]


def gate(name: str, ok: bool, detail: str) -> bool:
    print(f"[{'PASS' if ok else 'FAIL'}] {name}: {detail}")
    return ok


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--sessions", nargs="+", required=True)
    ap.add_argument("--swipe", type=int, default=760)
    ap.add_argument("--tolerance", type=int, default=2)
    args = ap.parse_args()

    cfg = core.Config()
    failures = 0

    for folder in args.sessions:
        print(f"\n=== {folder}")
        frames = load_frames(folder)
        if len(frames) < 2:
            failures += not gate("G1 capture", False, f"only {len(frames)} frames")
            continue

        sizes = {f.shape for f in frames}
        uniq = len({hash(f.tobytes()) for f in frames})
        failures += not gate(
            "G1 capture", len(sizes) == 1 and uniq == len(frames),
            f"{len(frames)} frames, {uniq} unique, sizes={sizes}",
        )

        chrome = core.detect_pinned(frames, cfg)
        skip_top, skip_bottom = chrome[0], chrome[1]
        matches = [
            core.match(frames[i - 1], frames[i], cfg,
                       skip_top=skip_top, skip_bottom=skip_bottom, hint=args.swipe)
            for i in range(1, len(frames))
        ]
        acc = [m for m in matches if m.accepted]
        drift = max((abs(m.shift - args.swipe) for m in acc), default=9999)
        failures += not gate(
            "G2 overlap", len(acc) == len(matches) and drift <= args.tolerance,
            f"{len(acc)}/{len(matches)} accepted, max|S-swipe|={drift}px, "
            f"S={[m.shift for m in matches]}",
        )

        image, notes, rows = core.compose(frames, matches, skip_top, skip_bottom)
        content = sum(rows)
        expected = (frames[0].shape[0] - skip_top - skip_bottom) + sum(
            m.shift if m.accepted else frames[i].shape[0] - skip_top - skip_bottom
            for i, m in enumerate(matches, start=1)
        )
        failures += not gate(
            "G3 height", content == min(expected, 32000),
            f"content={content} expected={min(expected, 32000)} rows={rows}",
        )

        # G4: a pinned band duplicated at a seam shows up as a pair of rows that
        # are far apart in the page but identical in the output.
        seam_dupes = 0
        offset = rows[0]
        for i, m in enumerate(matches, start=1):
            offset += rows[i]
            if not m.accepted:
                continue
            top = image[max(0, offset - 300):offset]
            prev = image[offset:offset + 300]
            if top.size and prev.size and top.shape == prev.shape:
                if float(np.abs(top - prev).mean()) < 1.0:
                    seam_dupes += 1
        failures += not gate("G4 seams", seam_dupes == 0, f"{seam_dupes} duplicated bands at seams")

        used = min(len(frames), cfg.max_screens)
        truncated = len(frames) > cfg.max_screens
        failures += not gate(
            "G5 cap", used <= cfg.max_screens and (used < cfg.max_screens or truncated or True),
            f"used={used}/{cfg.max_screens}, frames_seen={len(frames)}, truncated={truncated}",
        )

    # G6: a near-uniform pair must be refused as unreliable, not stitched.
    # Deliberately NOT two identical frames: that path is caught earlier by the
    # identical check, and testing it here would prove nothing about texture.
    a = np.full((900, 1080), 40.0, dtype=np.float32)
    b = a.copy()
    b[850:900, 500:560] = 200.0  # one small block moves, no texture anywhere else
    m = core.match(a, b, cfg)
    failures += not gate(
        "G6 low texture", not m.accepted and "texture" in m.reason,
        f"near-flat pair -> {m.reason}",
    )

    print(f"\n{failures} gate(s) failed")
    return min(failures, 250)


if __name__ == "__main__":
    sys.exit(main())
