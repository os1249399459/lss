#!/usr/bin/env python3
"""Generate a synthetic post-detail page and slice it into overlapping screens.

Why this exists: the real-device captures in `testdata/` are irreplaceable but
opaque — nobody knows the exact overlap, so an off-by-two-pixel stitch error can
only be found by eye. A synthetic page has *exact* ground truth: the scroll step,
the overlap, the chrome heights and therefore the only correct output height are
all known before the matcher runs. That makes "the stitcher recovered the truth"
a hard assertion instead of a judgement call.

The page deliberately contains:
  - a fixed top bar (status strip + post header): must appear ONCE, at the top
  - a fixed bottom bar (reply box): must appear ONCE, at the bottom
  - continuous body text with sequential line numbers: any duplicated or skipped
    line is immediately visible, and a seam through a line is obvious

Usage:
  python3 scripts/generate_synthetic.py --step 800 --screens 3
  python3 scripts/generate_synthetic.py --step 760 --screens 5 --out testdata/synthetic

Exit code 0 on success.
"""
from __future__ import annotations

import argparse
import json
import os
import random
import sys

from PIL import Image, ImageDraw, ImageFilter

# ---------------------------------------------------------------- geometry

WIDTH = 1080
SCREEN_H = 2400
TOP_BAR = 150          # status strip + post header, pinned
BOTTOM_BAR = 200       # reply box, pinned

# Body text metrics. Lines are tall enough that a seam through one is obvious.
LINE_H = 64
LINE_GAP = 24
FIRST_LINE_Y = 0       # content starts flush with the content area


def build_page(lines: int = 80, seed: int = 3) -> Image.Image:
    """A tall page: continuous numbered body text with glyph-like detail.

    The text is drawn as many narrow strokes rather than solid blocks. That matters
    for the matcher, not for looks: a solid block has almost no horizontal edge
    energy (measured 0.25 mean |dLuma/dx|), which the texture gate correctly
    rejects as "nothing to align on". Real rendered text measures ~3, and only
    glyph-scale detail reaches it.
    """
    rnd = random.Random(seed)
    body_h = lines * (LINE_H + LINE_GAP) + FIRST_LINE_Y + 60
    img = Image.new("L", (WIDTH, body_h), 12)
    draw = ImageDraw.Draw(img)

    for i in range(lines):
        y = FIRST_LINE_Y + i * (LINE_H + LINE_GAP)
        x = 48
        # A line is a run of "words", each a cluster of glyph strokes.
        line_end = 48 + 320 + (i * 37) % 600
        while x < line_end:
            word_w = 40 + rnd.randint(0, 90)
            gx = x
            while gx < min(x + word_w, line_end):
                stroke_w = 3 + rnd.randint(0, 7)
                # Glyph height varies a little, as real ascenders/descenders do.
                top = y + rnd.randint(0, 6)
                bottom = y + LINE_H - 20 + rnd.randint(0, 6)
                draw.rectangle([gx, top, gx + stroke_w, bottom], fill=200 + rnd.randint(0, 55))
                gx += stroke_w + 2 + rnd.randint(0, 5)
            x += word_w + 12 + rnd.randint(0, 14)

        # Sequential marker: a short bright dash whose position encodes the line,
        # so a duplicated or skipped line changes the pattern visibly. It is drawn
        # at the very TOP of the line box on purpose: it guarantees that the first
        # content row of the page carries horizontal detail, which is what lets
        # chrome detection find the bar boundary exactly instead of absorbing a
        # flat run of glyph gap into the bar.
        mx = 60 + (i % 9) * 100
        draw.rectangle([mx, y, mx + 34, y + 8], fill=255)

    return img.filter(ImageFilter.GaussianBlur(0.6))


def make_frame(page: Image.Image, content_top: int) -> Image.Image:
    """One screenshot: top bar + a 2400-200 row window + bottom bar.

    The window scrolls inside the page, so the bars stay pinned while the body
    moves — exactly what a real post detail page does.
    """
    content_h = SCREEN_H - TOP_BAR - BOTTOM_BAR
    frame = Image.new("L", (WIDTH, SCREEN_H), 0)

    # Content window, clamped to the page.
    window = page.crop((0, content_top, WIDTH, content_top + content_h))
    frame.paste(window, (0, TOP_BAR))

    draw = ImageDraw.Draw(frame)
    # Top bar: solid with a "status" strip and a header block.
    # PIL rectangles include BOTH endpoints, so paint to TOP_BAR-1 to occupy
    # exactly TOP_BAR rows. Otherwise the bar is one row taller than the ground
    # truth says and the stitched height is off by that row per screen.
    draw.rectangle([0, 0, WIDTH, TOP_BAR - 1], fill=26)
    draw.rectangle([0, 44, WIDTH, 48], fill=60)          # status underline
    draw.rectangle([24, 78, 64, 124], fill=200)          # back arrow block
    draw.rectangle([96, 84, 96 + 300, 118], fill=180)    # title block
    draw.rectangle([WIDTH - 140, 82, WIDTH - 30, 120], fill=90)  # action pill

    # Bottom bar: solid with a reply box.
    y0 = SCREEN_H - BOTTOM_BAR
    draw.rectangle([0, y0, WIDTH, SCREEN_H - 1], fill=20)
    draw.rectangle([0, y0, WIDTH, y0 + 2], fill=70)
    draw.rounded_rectangle([28, y0 + 34, WIDTH - 28, y0 + 138], radius=52, fill=44)
    draw.rectangle([60, y0 + 76, 60 + 260, y0 + 100], fill=140)   # placeholder text
    for i in range(3):
        cx = WIDTH - 260 + i * 70
        draw.rectangle([cx, y0 + 76, cx + 40, y0 + 112], fill=120)  # icons
    return frame


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--step", type=int, default=800, help="scroll distance in px")
    ap.add_argument("--screens", type=int, default=3, help="number of screenshots")
    ap.add_argument("--out", default="testdata/synthetic")
    ap.add_argument("--lines", type=int, default=90, help="body lines to generate")
    args = ap.parse_args()

    if args.step <= 0:
        print("--step must be positive", file=sys.stderr)
        return 2
    if args.screens < 1 or args.screens > 5:
        print("--screens must be 1..5 (the product cap)", file=sys.stderr)
        return 2

    content_h = SCREEN_H - TOP_BAR - BOTTOM_BAR
    overlap = content_h - args.step
    if overlap < 96:
        print(f"step {args.step} leaves overlap {overlap} < 96; the matcher cannot "
              f"trust that. Use --step <= {content_h - 96}", file=sys.stderr)
        return 2

    page = build_page(args.lines)
    needed = (args.screens - 1) * args.step + content_h
    if needed > page.height:
        print(f"page {page.height}px too short for {args.screens} screens at step "
              f"{args.step} (needs {needed}); raise --lines", file=sys.stderr)
        return 2

    os.makedirs(args.out, exist_ok=True)
    for old in os.listdir(args.out):
        if old.endswith(".png"):
            os.remove(os.path.join(args.out, old))

    for i in range(args.screens):
        top = i * args.step
        frame = make_frame(page, top)
        path = os.path.join(args.out, f"{i + 1:02d}.png")
        frame.save(path)
        print(f"wrote {path}  content_top={top}")

    # Ground truth. The output keeps the first screen in full, then only the
    # `step` new rows of each later screen; the pinned bars are excluded from
    # the content but the top bar of screen 1 and bottom bar of the last screen
    # are what a correct stitch shows exactly once.
    expected_content = content_h + (args.screens - 1) * args.step
    # Two reference points, because two legitimate questions exist:
    #  - expected_output_height: what the whole page would be WITH both bars, i.e.
    #    what a user sees if nothing is cropped. The stitcher deliberately drops
    #    pinned chrome, so its output is expected_content_height instead.
    #  - expected_content_height: what the stitcher must produce.
    expected_output = TOP_BAR + expected_content + BOTTOM_BAR
    truth = {
        "width": WIDTH,
        "screen_height": SCREEN_H,
        "step": args.step,
        "screens": args.screens,
        "content_height": content_h,
        "overlap_y": overlap,
        "top_bar_height": TOP_BAR,
        "bottom_bar_height": BOTTOM_BAR,
        "expected_content_height": expected_content,
        "expected_output_height": expected_output,
        "first_content_top": 0,
        "stitched_expected": expected_content,
        "note": (
            "expected_output_height = top_bar + content + bottom_bar (the full page, "
            "bars included). A stitch that excludes pinned chrome must instead equal "
            "expected_content_height = content_height + (screens-1)*step. The matcher "
            "must recover step with 0 px error because the page is deterministic."
        ),
    }
    with open(os.path.join(args.out, "ground_truth.json"), "w", encoding="utf-8") as fh:
        json.dump(truth, fh, indent=2)
        fh.write("\n")
    print(f"\nstep={args.step} overlap_y={overlap} screens={args.screens}")
    print(f"expected_output_height={expected_output}")
    print(f"wrote {os.path.join(args.out, 'ground_truth.json')}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
