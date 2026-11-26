#!/usr/bin/env python3
"""Stitch a single X post detail page from adb captures. Max 5 screens.

This is the WSL-side oracle. It never guesses: when the overlap cannot be
established it reports the rejection and keeps that screen whole instead of
cropping on a bad match, and when the content continues past screen 5 it burns a
truncation marker into the output instead of silently dropping the rest.

Usage:
  ./stitch.py --in /tmp/post1 --out /tmp/post1/post-long.png
  ./stitch.py --in /tmp/post1 --pair 0 1           # measure one pair only
  ./stitch.py --in /tmp/post1 --json               # machine-readable report
Exit codes: 0 ok, 2 bad input, 3 pair rejected, 4 height invariant broken,
            5 some pair rejected / unreliable (frames kept whole and flagged).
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


def load(path: str) -> np.ndarray:
    return core.gray(Image.open(path).convert("L"))


def _to_uint8(image: np.ndarray) -> np.ndarray:
    """Frames are float32 for matching; PNG needs 8-bit."""
    if image.dtype == np.uint8:
        return image
    return np.clip(image, 0, 255).astype(np.uint8)


def load_frames(folder: str) -> tuple[list[str], list[np.ndarray]]:
    # Only capture frames: a previous run's output living in the same folder
    # would otherwise be treated as one more screen and break every number.
    paths = sorted(glob.glob(os.path.join(folder, "f*.png")))
    return paths, [load(p) for p in paths]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="indir", required=True)
    ap.add_argument("--out", dest="out", default=None)
    ap.add_argument("--pair", nargs=2, type=int, default=None)
    ap.add_argument("--shift", type=int, default=0, help="expected shift from the swipe")
    ap.add_argument("--json", action="store_true")
    ap.add_argument("--max-height", type=int, default=32000)
    ap.add_argument("--status-px", type=int,
                    default=int(os.environ.get("STITCH_STATUS_PX", "0")),
                    help="status bar height in px (chrome, excluded)")
    ap.add_argument("--nav-px", type=int,
                    default=int(os.environ.get("STITCH_NAV_PX", "0")),
                    help="navigation bar height in px (chrome, excluded)")
    ap.add_argument("--force-marker", action="store_true",
                    help="burn the truncation marker even if the cap was not hit")
    args = ap.parse_args()

    paths, frames = load_frames(args.indir)
    if len(frames) < 2:
        print(f"need >= 2 frames in {args.indir}, found {len(frames)}", file=sys.stderr)
        return 2

    cfg = core.Config()
    h, w = frames[0].shape

    if args.pair:
        i, j = args.pair
        m = core.match(frames[i], frames[j], cfg, hint=args.shift)
        print(json.dumps({"pair": [i, j], **m.as_dict()}, indent=2))
        return 0 if m.accepted else 3

    # Chrome: whatever the caller declares as system insets, united with what
    # the frames themselves show as pinned. Measuring beats guessing — the reply
    # box height is not any documented inset.
    det_top, det_bottom, chrome_evidence = core.detect_pinned(frames, cfg)
    skip_top = max(args.status_px, det_top)
    skip_bottom = max(args.nav_px, det_bottom)
    print(f"chrome: pinned_top={det_top} pinned_bottom={det_bottom} "
          f"(declared {args.status_px}/{args.nav_px}) -> skip {skip_top}/{skip_bottom}")

    matches: list[core.Match] = []
    for i in range(1, len(frames)):
        m = core.match(frames[i - 1], frames[i], cfg,
                       skip_top=skip_top, skip_bottom=skip_bottom, hint=args.shift)
        matches.append(m)
        tag = "OK " if m.accepted else ("AMB" if m.ambiguous else "REJ")
        print(f"pair {i-1}->{i}: S={m.shift:4d} O={m.overlap:4d} "
              f"mae={m.mae:6.2f} med={m.median_mae:6.2f} conf={m.confidence:.3f} "
              f"{tag} {m.reason}")

    # Hard cap: at most 5 screens including the first. Extra frames are dropped
    # by design, and the drop is reported — never silent.
    capped = frames[:cfg.max_screens]
    matches = matches[:cfg.max_screens - 1]
    stopped_early = any(not m.accepted for m in matches)
    truncated = len(frames) > cfg.max_screens or args.force_marker

    image, notes, rows_per_frame = core.compose(
        capped, matches, skip_top, skip_bottom, args.max_height
    )
    content_rows = sum(rows_per_frame)
    if truncated:
        image = core.add_truncation_marker(
            image, f"TRUNCATED AT {cfg.max_screens} SCREENS"
        )

    # Independent recomputation of the expected height, straight from the retain
    # rule: first frame keeps all content rows; an accepted frame keeps S; a
    # rejected frame is kept whole (that is the point of keeping it whole).
    expected_rows = capped[0].shape[0] - skip_top - skip_bottom
    for idx, m in enumerate(matches, start=1):
        usable = capped[idx].shape[0] - skip_top - skip_bottom
        expected_rows += m.shift if m.accepted else usable
    rows_retained = expected_rows
    report = {
        "mode": "post_detail",
        "frames_seen": len(frames),
        "frames_used": len(capped),
        "frames_dropped_by_cap": max(0, len(frames) - cfg.max_screens),
        "max_screens": cfg.max_screens,
        "frame_size": {"w": int(w), "h": int(h)},
        "skip_top": skip_top,
        "skip_bottom": skip_bottom,
        "pinned_detected": {"top": det_top, "bottom": det_bottom, **chrome_evidence},
        "matches": [m.as_dict() for m in matches],
        "notes": notes,
        "rows_per_frame": rows_per_frame,
        "content_height": int(content_rows),
        "rows_retained": int(rows_retained),
        # Invariant: the composed content equals the rows actually retained.
        # Catches the classic wrong-cursor bug (cropping H-S instead of S).
        "height_check_ok": bool(rows_per_frame) and content_rows == min(
            int(rows_retained), args.max_height
        ),
        "expected_height": int(min(rows_retained, args.max_height)),
        "all_pairs_accepted": all(m.accepted for m in matches),
        "all_pairs_reliable": all(m.reliable for m in matches),
        "stopped_early": stopped_early,
        "truncated_at_cap": bool(truncated),
        "out_height": int(image.shape[0]),
        "marker_px": int(image.shape[0] - content_rows),
        "out": args.out,
    }

    if args.out:
        os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
        image = _to_uint8(image)
        Image.fromarray(image).save(args.out)

    if args.json:
        print(json.dumps(report, indent=2))
    else:
        print(f"\ncreated {image.shape[1]}x{image.shape[0]} "
              f"(content {content_rows}, marker {report['marker_px']}) "
              f"height_check={'OK' if report['height_check_ok'] else 'MISMATCH'} "
              f"truncated={report['truncated_at_cap']}")
        for n in notes:
            print(f"  note: {n}")

    if not report["height_check_ok"]:
        return 4
    if not report["all_pairs_accepted"]:
        return 5
    return 0


if __name__ == "__main__":
    sys.exit(main())
