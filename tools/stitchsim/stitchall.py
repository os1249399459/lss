#!/usr/bin/env python3
"""Stitch a directory of consecutive scrolling screenshots into one tall PNG.

Only vertical translation is assumed (no rotation/scale). Each frame's overlap
with the previous one is measured by 1D row-profile correlation; the redundant
band is discarded and the seam is alpha-blended over a short ramp.

Coordinate convention (important):
  A frame's rows [0, sticky) are a frozen header and are excluded from both
  matching and compositing. Row `sticky` of frame N is anchored at
  `offset[N] + shift` in output space, where `shift` is the measured scroll
  between frame N-1 and N. Only the first frame's header is drawn.

Usage:
  ./stitchall.py frames/ -o long.png --sticky 180 [--blend 48]
"""
import argparse
import glob
import os
import sys

import numpy as np
from PIL import Image

from stitchcheck import check

ALPHA_RAMP = 48


def stitch(paths, sticky=0, blend=ALPHA_RAMP, verbose=True):
    """Return (rgba float canvas, anchors[], report[])."""
    report = []
    anchors = []
    _heights = []   # source height of each kept frame
    canvas = None

    for i, path in enumerate(paths):
        img = Image.open(path).convert("RGB")
        arr = np.asarray(img.convert("RGBA"), dtype=np.float32)

        if canvas is None:
            canvas = arr.copy()
            anchors.append(0)
            _heights.append(arr.shape[0])
            report.append({"frame": os.path.basename(path), "kept": True, "shift": 0})
            continue

        res = check(paths[i - 1], path, sticky)
        if not res["ok"]:
            report.append({"frame": os.path.basename(path), "kept": False,
                           "reason": res["reason"]})
            if verbose:
                print(f"  skip {os.path.basename(path)}: {res['reason']}", file=sys.stderr)
            continue

        shift = res["shift"]
        if sticky >= arr.shape[0]:
            report.append({"frame": os.path.basename(path), "kept": False,
                           "reason": "frame shorter than sticky header"})
            continue

        # p_i: frame i source row r maps to output row p_i + r
        p = anchors[-1] + shift
        h = arr.shape[0]
        need = p + h
        if need > canvas.shape[0]:
            pad = np.zeros((need - canvas.shape[0], canvas.shape[1], 4), dtype=np.float32)
            canvas = np.concatenate([canvas, pad], axis=0)

        # source rows [sticky, h) map to output [p+sticky, p+h); earlier content
        # already covers up to p_prev + h_prev, so blend the overlapping head.
        dst_top = p + sticky
        overlap = (anchors[-1] + _heights[-1]) - dst_top
        overlap = max(0, min(overlap, h - sticky))
        ramp = min(overlap, blend)
        if ramp > 0:
            a = np.linspace(1.0, 0.0, ramp, dtype=np.float32)[:, None, None]
            dst = canvas[dst_top:dst_top + ramp, :, :]
            src = arr[sticky:sticky + ramp, :, :]
            canvas[dst_top:dst_top + ramp, :, :] = dst * a + src * (1 - a)
        if overlap > ramp:
            canvas[dst_top + ramp:dst_top + overlap, :, :] = \
                arr[sticky + ramp:sticky + overlap, :, :]
        rest = dst_top + overlap
        if rest < need:
            canvas[rest:need, :, :] = arr[sticky + overlap:, :, :]

        anchors.append(p)
        _heights.append(h)
        report.append({"frame": os.path.basename(path), "kept": True,
                       "shift": shift, "corr": res["corr"], "mae": res["mae"]})
        if verbose:
            print(f"  + {os.path.basename(path)}: shift={shift} overlap={res['overlap']} "
                  f"corr={res['corr']}", file=sys.stderr)

    if canvas is None:
        raise SystemExit("no frames")
    height = anchors[-1] + _heights[-1]
    return canvas[:height], anchors, report


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("frames", help="directory of screenshots, sorted by name")
    ap.add_argument("-o", "--out", default="long.png")
    ap.add_argument("--sticky", type=int, default=0,
                    help="px of fixed header to ignore when matching and compositing")
    ap.add_argument("--blend", type=int, default=ALPHA_RAMP)
    args = ap.parse_args()

    paths = sorted(p for p in glob.glob(os.path.join(args.frames, "*"))
                   if p.lower().endswith((".png", ".jpg", ".jpeg", ".webp")))
    if len(paths) < 2:
        raise SystemExit(f"need >=2 images in {args.frames}, found {len(paths)}")

    print(f"stitching {len(paths)} frames", file=sys.stderr)
    canvas, _, report = stitch(paths, args.sticky, args.blend)
    Image.fromarray(np.clip(canvas, 0, 255).astype(np.uint8)).save(args.out)
    kept = sum(1 for r in report if r["kept"])
    print(f"wrote {args.out}: {canvas.shape[1]}x{canvas.shape[0]} "
          f"from {kept}/{len(paths)} frames", file=sys.stderr)
    for r in (x for x in report if not x["kept"]):
        print(f"  skipped {r['frame']}: {r['reason']}", file=sys.stderr)
    return 0 if kept >= 2 else 2


if __name__ == "__main__":
    sys.exit(main())
