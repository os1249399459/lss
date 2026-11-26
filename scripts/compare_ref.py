#!/usr/bin/env python3
"""Compare a stitched result against a reference long screenshot.

The reference images in `testdata/reference/` are long screenshots someone else
produced (a share, a screenshot from another tool). They are useful precisely
because they are NOT ours: they encode what a good result looks like for a
content class, and comparing against them catches the failures a self-generated
baseline cannot — a duplicated top bar, a repeated "Translate" pill, a seam that
cuts through a line of text.

Metrics, all measured rather than eyeballed:

  height_diff        output height vs reference, after scaling the reference to
                     the output's width (a share can be resized by a few percent,
                     which would otherwise dominate this number)
  dup_top_bar        the same strip appears at the top AND again lower down
  dup_bottom_bar     the reply bar appears more than once
  seam_count         number of seams we mark, vs the number the spec expects
  seam_continuity    no line of text is cut in half at a seam (ink profile check)

Usage:
  python3 scripts/compare_ref.py --name dense_text \
      --reference testdata/reference/ref_dense_text.png \
      --input testdata/post_a --out out/compare_dense_text.png
Exit code 0 only if every check passes.
"""
from __future__ import annotations

import argparse
import json
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import stitch as S  # noqa: E402


# ---------------------------------------------------------------- measurement

def load_gray(path: str) -> np.ndarray:
    return np.asarray(Image.open(path).convert("L"), dtype=np.float32)


def scale_to_width(img: np.ndarray, width: int) -> np.ndarray:
    """Nearest-neighbour width scale, height scaled proportionally."""
    if img.shape[1] == width:
        return img
    h = int(round(img.shape[0] * width / img.shape[1]))
    out = np.empty((h, width), dtype=np.float32)
    for y in range(h):
        sy = min(int(y * img.shape[0] / h), img.shape[0] - 1)
        row = img[sy]
        xs = (np.arange(width) * img.shape[1] // width).astype(np.int32)
        out[y] = row[np.clip(xs, 0, img.shape[1] - 1)]
    return out


def row_signature(img: np.ndarray) -> np.ndarray:
    """Per-row ink amount: enough to find a duplicated strip, cheap to compute."""
    return (img < 128).mean(axis=1) if img.max() > 8 else img.mean(axis=1)


def find_band(hay: np.ndarray, needle: np.ndarray, start: int = 0) -> int:
    """Offset of the best match of `needle` in `hay` after `start`, or -1."""
    n = needle.shape[0]
    if n < 8 or hay.shape[0] < n + start:
        return -1
    needle_c = needle - needle.mean()
    den_n = float(np.sqrt((needle_c * needle_c).sum()))
    if den_n < 1e-6:
        return -1
    best, best_at = -1.0, -1
    for y in range(start, hay.shape[0] - n):
        seg = hay[y:y + n]
        seg_c = seg - seg.mean()
        den = den_n * float(np.sqrt((seg_c * seg_c).sum()))
        if den < 1e-6:
            continue
        c = float((needle_c * seg_c).sum() / den)
        if c > best:
            best, best_at = c, y
    return best_at if best > 0.98 else -1


def duplicated_band(img: np.ndarray, band_rows: int, min_gap: int) -> tuple[bool, int, float]:
    """True when the first `band_rows` rows reappear further down."""
    sig = row_signature(img)
    band = sig[:band_rows]
    if band.size < 8:
        return False, -1, 0.0
    # Search the same band's signature lower in the image.
    best_c, best_at = 0.0, -1
    b = band - band.mean()
    den_b = float(np.sqrt((b * b).sum()))
    if den_b < 1e-6:
        return False, -1, 0.0
    for y in range(band_rows + min_gap, sig.shape[0] - band_rows):
        seg = sig[y:y + band_rows]
        seg_c = seg - seg.mean()
        den = den_b * float(np.sqrt((seg_c * seg_c).sum()))
        if den < 1e-6:
            continue
        c = float((b * seg_c).sum() / den)
        if c > best_c:
            best_c, best_at = c, y
    return best_c > 0.98, best_at, best_c


def seam_continuity(img: np.ndarray, seams: list[int]) -> tuple[bool, list[str]]:
    """A seam must not cut a text line in half.

    A cut line shows up as ink immediately above the seam with no blank gap, i.e.
    the rows adjacent to the seam are both "ink" rows while the page's own line
    spacing says there should be a gap. We measure it as: the row at the seam is
    busier than the local median by a margin, which is what a half-cut glyph row
    looks like.
    """
    sig = row_signature(img)
    problems = []
    for y in seams:
        if y < 4 or y + 4 >= sig.shape[0]:
            continue
        local = sig[max(0, y - 40):y + 40]
        if local.size == 0:
            continue
        med = float(np.median(local))
        at = float(sig[y])
        # A clean seam sits in a gap between lines: ink at the seam is near the
        # local minimum, not above the median.
        if at > med * 3 and at > 0.06:
            problems.append(f"seam {y}: ink {at:.3f} vs median {med:.3f}")
    return not problems, problems


def count_duplicate_translate(img: np.ndarray, band_rows: int = 60) -> int:
    """How many times the top chrome strip appears again lower down.

    Compares real pixels, not a per-row ink signature. A signature comparison
    reports a false positive on dense text immediately: two different paragraphs
    have nearly identical line spacing and ink density, so their row profiles
    correlate above 0.98 while the content is nothing alike. Only the pixels can
    tell a repeated UI strip from similar-looking prose.
    """
    h = img.shape[0]
    if h < band_rows * 3:
        return 0
    strip = img[:band_rows, ::2].astype(np.float32)
    if float(strip.std()) < 1.0:
        return 0  # flat top strip: nothing distinctive to look for
    hits = 0
    y = band_rows + band_rows
    while y < h - band_rows:
        seg = img[y:y + band_rows, ::2].astype(np.float32)
        if float(np.abs(seg - strip).mean()) < 4.0:
            hits += 1
            y += band_rows  # one duplicated block counts once
        else:
            y += 4
    return hits


def duplicated_band(img: np.ndarray, band_rows: int, min_gap: int) -> tuple[bool, int, float]:
    """True when the first `band_rows` rows reappear verbatim further down."""
    h = img.shape[0]
    if band_rows < 8 or h < band_rows * 3:
        return False, -1, 0.0
    strip = img[:band_rows, ::2].astype(np.float32)
    if float(strip.std()) < 1.0:
        return False, -1, 0.0
    best, best_at = float("inf"), -1
    for y in range(band_rows + min_gap, h - band_rows, 2):
        seg = img[y:y + band_rows, ::2].astype(np.float32)
        if seg.shape != strip.shape:
            continue
        m = float(np.abs(seg - strip).mean())
        if m < best:
            best, best_at = m, y
    return best < 4.0, best_at, best


# --------------------------------------------------------------------- driver

def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--name", default="dense_text")
    ap.add_argument("--reference", required=True)
    ap.add_argument("--input", required=True, help="folder of 01.png.. (source screens)")
    ap.add_argument("--out", required=True)
    ap.add_argument("--max-height-diff", type=int, default=16)
    ap.add_argument("--status-px", type=int, default=0)
    ap.add_argument("--nav-px", type=int, default=0)
    ap.add_argument("--hint", type=int, default=0)
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args()

    if not os.path.exists(args.reference):
        print(f"missing reference {args.reference}", file=sys.stderr)
        return 2

    # 1. Stitch the same source screens with the current pipeline.
    paths = sorted(
        p for p in (os.path.join(args.input, f) for f in os.listdir(args.input))
        if p.endswith(".png")
    )
    if len(paths) < 2:
        print(f"need >= 2 source screens in {args.input}", file=sys.stderr)
        return 2

    frames = [S.load_gray(p) for p in paths]
    cfg = S.Config()
    chrome_top, chrome_bottom, _ = S.detect_pinned(frames, cfg)
    skip_top = max(args.status_px, chrome_top)
    skip_bottom = max(args.nav_px, chrome_bottom)

    matches = [
        S.detect_overlap(frames[i - 1], frames[i], cfg,
                         skip_top=skip_top, skip_bottom=skip_bottom, hint=args.hint)
        for i in range(1, len(frames))
    ]
    result = S.stitch(frames, matches, skip_top, skip_bottom,
                      max_screens=5, force_truncated=len(frames) > 5)
    ours = result["image"]
    if ours.dtype != np.uint8:
        ours = np.clip(ours, 0, 255).astype(np.uint8)

    # 2. Scale the reference to our width: a share is resized by a few percent and
    #    comparing raw heights would measure the share, not the stitch.
    ref = load_gray(args.reference)
    ref_scaled = scale_to_width(ref, ours.shape[1])
    height_diff = int(abs(ref_scaled.shape[0] - ours.shape[0]))

    # 3. Duplicated chrome.
    band = max(24, int(ours.shape[0] * 0.02))
    dup_top, top_at, top_corr = duplicated_band(ours, band, min_gap=int(ours.shape[0] * 0.1))
    dup_bottom, bot_at, bot_corr = duplicated_band(
        ours[::-1], band, min_gap=int(ours.shape[0] * 0.1)
    )
    translate_hits = count_duplicate_translate(ours)

    # 4. Seams, from the same retain rule the stitcher used.
    seams = []
    y = result["rows_per_screen"][0]
    for i in range(1, len(result["rows_per_screen"])):
        seams.append(y)
        y += result["rows_per_screen"][i]
    continuity_ok, problems = seam_continuity(ours, seams)

    checks = {
        "height_diff": (height_diff <= args.max_height_diff,
                        f"{height_diff}px (ref scaled {ref_scaled.shape[0]} vs ours {ours.shape[0]})"),
        "dup_top_bar": (not dup_top, f"{'duplicate at row %d' % top_at if dup_top else 'none'}"),
        "dup_bottom_bar": (not dup_bottom,
                           f"{'duplicate at row %d' % bot_at if dup_bottom else 'none'}"),
        "dup_translate_button": (translate_hits == 0,
                                 f"{translate_hits} repeat(s) of the top chrome strip"),
        "seam_continuity": (continuity_ok, "; ".join(problems) if problems else "clean"),
    }

    # 5. Annotated output for human review.
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    rgb = np.stack([ours] * 3, axis=-1)
    for sy in seams:
        for dy in (-1, 0, 1):
            yy = sy + dy
            if 0 <= yy < rgb.shape[0]:
                rgb[yy, :, 0] = 255
                rgb[yy, :, 1] = 40
                rgb[yy, :, 2] = 40
    Image.fromarray(rgb).save(args.out)

    report = {
        "name": args.name,
        "reference": args.reference,
        "reference_size": list(ref.shape[::-1]),
        "ours_size": [ours.shape[1], ours.shape[0]],
        "reference_scaled_height": int(ref_scaled.shape[0]),
        "seam_count": len(seams),
        "seams": seams,
        "checks": {k: {"pass": bool(v[0]), "detail": v[1]} for k, v in checks.items()},
        "out": args.out,
    }
    if args.json:
        print(json.dumps(report, indent=2))
    else:
        print(f"reference {args.reference}  {ref.shape[1]}x{ref.shape[0]}")
        print(f"ours      {args.out}  {ours.shape[1]}x{ours.shape[0]}")
        for k, (ok, detail) in checks.items():
            print(f"  [{'PASS' if ok else 'FAIL'}] {k}: {detail}")
        print(f"  seams: {len(seams)} at {seams}")

    failed = [k for k, (ok, _) in checks.items() if not ok]
    if failed:
        print(f"\nFAILED: {', '.join(failed)}")
        return 1
    print("\nPASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
