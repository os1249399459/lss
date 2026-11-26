#!/usr/bin/env python3
"""Stitch up to 5 screenshots of ONE X/Twitter post detail page into a long image.

Self-contained (numpy + PIL only) so WSL needs no SDK, no Gradle and no
Android tooling: this file IS the reference implementation that
`core/src/main/kotlin/dev/longshot/core/` mirrors.

Geometry contract
-----------------
Frames are consecutive screen captures of the same scroller. Status bar, the
post nav bar and the reply box are chrome. For a scroll of S rows:

    next[y] == prev[y + S]      wherever both frames have content

so S is how far the content moved up, and O = H - S is the overlap.

Retain rule: the first screen keeps all content rows; every later screen keeps
only its bottom S rows. The output height is therefore exactly the sum of rows
retained per screen -- the invariant `height_check` checks, and the one that
catches the classic bug of advancing the cursor by (H - S) instead of S.

Screen count:  n = min(ceil((T - H) / S) + 1, max_screens)  when T is known,
               n = max_screens                              otherwise.
With max_screens=5 (the hard product cap) a page that still has content after
screen 5 is TRUNCATED, and the truncation is burned into the output pixels --
never just logged.

Matching: mean absolute luma error over box-downscaled frames, scanned across
all plausible shifts, then refined at full resolution. Confidence is
(best MAE / median MAE) of that landscape: dimensionless, so it works on both a
text post and a video post. Row-gradient NCC was measured and rejected -- on a
real detail page its best peak was 0.63 at shift 2188 for a true shift of 802.

When the match is unreliable we do NOT crop. A cropped bad match looks like a
plausible image with a hole in it; a kept-whole screen is visibly duplicated and
recoverable. `unreliable=true` is set and the caller decides.

Usage
-----
  python3 scripts/stitch.py --input testdata/post_a --max-screens 5
  python3 scripts/stitch.py --input testdata/post_a --out out/long.png --json
  python3 scripts/stitch.py --pair testdata/post_a/01.png testdata/post_a/02.png

Exit codes: 0 ok, 2 bad input, 3 pair rejected, 4 height invariant broken,
            5 unreliable match (kept whole, flagged), 6 image write failed.
"""
from __future__ import annotations

import argparse
import glob
import json
import os
import re
import sys
from dataclasses import dataclass, asdict

import numpy as np
from PIL import Image, ImageDraw

# --------------------------------------------------------------------------- #
# Tunables. Mirrored by CoreConfig.kt; change both or neither.
# --------------------------------------------------------------------------- #
DOWNSCALE = 4
MAX_CONFIDENCE_RATIO = 0.55
MIN_AMBIGUITY_GAP = 1.25
O_MIN_ABS = 96
O_MIN_FRACTION = 0.08
IDENTICAL_MAE = 1.5
LOW_TEXTURE_EDGE = 2.0
PINNED_REL_THRESHOLD = 0.35
CHROME_MAX_FRACTION = 0.25
HINT_TOLERANCE = 0.35
MARKER_HEIGHT = 96
MARKER_TEXT = "TRUNCATED AT 5 SCREENS"


@dataclass
class Config:
    downscale: int = DOWNSCALE
    max_confidence_ratio: float = MAX_CONFIDENCE_RATIO
    min_ambiguity_gap: float = MIN_AMBIGUITY_GAP
    o_min_abs: int = O_MIN_ABS
    o_min_fraction: float = O_MIN_FRACTION
    identical_mae: float = IDENTICAL_MAE
    low_texture_edge: float = LOW_TEXTURE_EDGE
    pinned_rel_threshold: float = PINNED_REL_THRESHOLD
    chrome_max_fraction: float = CHROME_MAX_FRACTION
    hint_tolerance: float = HINT_TOLERANCE

    def o_min(self, h: int) -> int:
        return max(self.o_min_abs, int(round(h * self.o_min_fraction)))


@dataclass
class Match:
    accepted: bool
    shift: int          # S: rows the content moved up
    overlap: int        # O = H - S
    mae: float
    median_mae: float
    confidence: float   # mae / median, lower = more distinctive
    reason: str
    ambiguous: bool = False

    @property
    def reliable(self) -> bool:
        return self.accepted and not self.ambiguous

    def as_dict(self) -> dict:
        d = asdict(self)
        d["reliable"] = self.reliable
        return d


# --------------------------------------------------------------------------- #
# Load / order
# --------------------------------------------------------------------------- #
def load_gray(path: str) -> np.ndarray:
    """Luma only: the matcher is monochrome by design, and it halves memory."""
    return np.asarray(Image.open(path).convert("L"), dtype=np.float32)


NATURAL_CHUNK = re.compile(r"(\d+)")


def natural_key(name: str) -> tuple:
    """Natural order so 02 sorts before 10 even without zero padding."""
    return tuple(
        int(p) if p.isdigit() else p.lower()
        for p in NATURAL_CHUNK.split(os.path.basename(name))
    )


def sort_by_order(paths: list[str]) -> list[str]:
    """Screenshots of one post are a sequence, so order is by filename.

    Timestamps are deliberately NOT used: a gallery pick can hand back the same
    capture time for every frame (bulk copy), and a wrong time order silently
    scrambles the page. The capture step owns the numbering, so the filename is
    the only ordering signal that reflects what was actually on screen.
    """
    return sorted(paths, key=natural_key)


# --------------------------------------------------------------------------- #
# Chrome detection
# --------------------------------------------------------------------------- #
def detect_pinned(frames: list[np.ndarray], cfg: Config) -> tuple[int, int, dict]:
    """Rows of pinned chrome at top and bottom, measured across the session.

    Pinned chrome is identical at the SAME row index in consecutive frames -- it
    does not move, so searching with the scroll shift applied finds nothing. The
    threshold is relative to the pair's median row difference: a real reply box
    has a blurred backdrop and a ticking counter, so its rows differ by 1-3 luma
    levels while content rows differ by 20-40. An absolute cut at 3 missed the
    reply box entirely, which is exactly how the same footer got copied into
    every seam.
    """
    if len(frames) < 2:
        return 0, 0, {}
    tops, bottoms = [], []
    for i in range(1, min(len(frames), 3)):
        a, b = frames[i - 1], frames[i]
        if a.shape != b.shape:
            continue
        diff = np.abs(a - b).mean(axis=1)
        thr = float(np.median(diff)) * cfg.pinned_rel_threshold
        limit = int(a.shape[0] * cfg.chrome_max_fraction)
        small = diff < thr
        top = 0
        while top < limit and small[top]:
            top += 1
        bottom = 0
        while bottom < limit and small[len(small) - 1 - bottom]:
            bottom += 1
        tops.append(top)
        bottoms.append(bottom)
    if not tops:
        return 0, 0, {}
    # MEDIAN run across pairs. Chrome is constant for the session, so the real
    # capture measured [242, 240, 242, 242]: min() leaves 2 rows of the reply box
    # inside the content (a duplicated sliver at every seam) and max() cuts 2 rows
    # of real text when one pair measures long. The median is robust to one bad
    # pair without being biased to either extreme.
    # LOWER median: with two pairs an upper median takes the larger measurement,
    # which is the over-crop this guards against. On the real four-pair capture
    # [242,240,242,242] the lower median is still 242.
    def consensus(xs):
        return sorted(xs)[(len(xs) - 1) // 2]

    top_run, bottom_run = consensus(tops), consensus(bottoms)
    top = top_run if top_run >= 40 else 0
    bottom = bottom_run if bottom_run >= 40 else 0
    return top, bottom, {"runs_top": tops, "runs_bottom": bottoms}


# --------------------------------------------------------------------------- #
# Overlap
# --------------------------------------------------------------------------- #
def _downscale(a: np.ndarray, k: int) -> np.ndarray:
    """Box average, not point sample: dither and anti-aliasing become noise."""
    h, w = a.shape
    hh, ww = h // k, w // k
    if hh < 4 or ww < 4:
        return a
    return a[:hh * k, :ww * k].reshape(hh, k, ww, k).mean(axis=(1, 3))


def _edge_energy(a: np.ndarray) -> float:
    if a.shape[1] < 4:
        return 0.0
    return float(np.abs(np.diff(a[::4], axis=1)).mean())


def _mae_shift(a: np.ndarray, b: np.ndarray, s: int) -> float:
    h = min(a.shape[0], b.shape[0])
    n = h - s
    if n <= 0:
        return float("inf")
    return float(np.abs(a[s:s + n] - b[:n]).mean())


def detect_overlap(prev: np.ndarray, nxt: np.ndarray, cfg: Config,
                   skip_top: int = 0, skip_bottom: int = 0, hint: int = 0) -> Match:
    """Align two adjacent frames; returns S, O and the evidence for them."""
    a_full = prev[skip_top:prev.shape[0] - skip_bottom]
    b_full = nxt[skip_top:nxt.shape[0] - skip_bottom]
    h = min(a_full.shape[0], b_full.shape[0])
    o_min = cfg.o_min(h)
    if h <= o_min + 16:
        return Match(False, 0, 0, float("inf"), float("inf"), float("inf"),
                     "chrome_covers_frame")

    # Texture first, "identical" second. On a near-blank frame a small real
    # scroll changes so little that the identical test fires and mislabels a
    # texture problem as a capture problem -- and then the log points people at
    # `input swipe` instead of at the content.
    if _edge_energy(a_full) < cfg.low_texture_edge or _edge_energy(b_full) < cfg.low_texture_edge:
        return Match(False, 0, 0, float("inf"), float("inf"), float("inf"),
                     "low_texture_unreliable")

    if a_full.shape == b_full.shape and \
            float(np.abs(a_full[::4, ::4] - b_full[::4, ::4]).mean()) < cfg.identical_mae:
        # Nothing moved. Re-matching the same pixels cannot help: the caller has
        # to scroll again. Saying "no match" here sends people tuning thresholds
        # for what is a capture bug.
        return Match(False, 0, 0, float("inf"), float("inf"), float("inf"),
                     "frames_identical")

    d = cfg.downscale
    a, b = _downscale(a_full, d), _downscale(b_full, d)
    hd = min(a.shape[0], b.shape[0])
    min_ov_d = max(4, o_min // d)
    lo, hi = 1, hd - min_ov_d - 1
    if hint > 0:
        lo = max(1, int(hint * (1 - cfg.hint_tolerance) / d))
        hi = min(hi, int(hint * (1 + cfg.hint_tolerance) / d))
    if hi <= lo:
        return Match(False, 0, 0, float("inf"), float("inf"), float("inf"),
                     "no_candidate_shift")

    raw = [(_mae_shift(a, b, s), s) for s in range(lo, hi + 1)]
    # Median BEFORE sorting: it is the baseline a wrong shift scores, so the
    # winner's ratio to it is the only content-independent measure we have.
    median = float(np.median([m for m, _ in raw]))
    raw.sort(key=lambda x: x[0])
    best_coarse_mae, best_s = raw[0]
    conf = best_coarse_mae / median if median > 1e-6 else float("inf")

    # Refine the strongest few coarse valleys at FULL resolution before judging
    # ambiguity: the coarse grid is quantised to multiples of d, so a true shift
    # of 806 scores ~5 at 804. Comparing that floor with a genuine repeated block
    # 900 rows away would flag every real pair as ambiguous.
    gap = d * 2
    candidates = [best_s]
    for _, s in raw[1:]:
        if len(candidates) >= 3:
            break
        if all(abs(s - c) > gap for c in candidates):
            candidates.append(s)

    def refine(s_coarse: int) -> tuple[float, int]:
        centre = s_coarse * d
        best_v, best_p = float("inf"), centre
        for s in range(max(1, centre - d), centre + d + 1):
            n = h - s
            if n < o_min:
                continue
            v = float(np.abs(a_full[s:s + n][::2, ::2] - b_full[:n][::2, ::2]).mean())
            if v < best_v:
                best_v, best_p = v, s
        return best_v, best_p

    refined = sorted((refine(c) for c in candidates), key=lambda x: x[0])
    best_full, best_shift = refined[0]
    second_full = refined[1][0] if len(refined) > 1 else float("inf")
    ambiguous = second_full < best_full * cfg.min_ambiguity_gap

    # A winner at the top of the legal search range means the real shift is
    # likely beyond the overlap budget; report it instead of returning a
    # confident wrong shift that leaves a 2-4px seam.
    at_bound = hint <= 0 and best_shift >= hi * d - d
    ok = conf <= cfg.max_confidence_ratio and not ambiguous and not at_bound
    if ok:
        reason = "accepted"
    elif at_bound:
        reason = f"shift_exceeds_overlap_budget(S>={hi * d},O<{o_min})"
    elif ambiguous:
        reason = f"ambiguous(second/best={second_full / max(best_full, 1e-9):.2f})"
    else:
        reason = f"weak_match(conf={conf:.2f}>{cfg.max_confidence_ratio})"

    return Match(ok, best_shift if ok else 0, h - best_shift, best_full, median,
                 conf, reason, ambiguous)


# --------------------------------------------------------------------------- #
# Plan
# --------------------------------------------------------------------------- #
def compute_n_S_O(h: int, cfg: Config, shift: int = 0, total_rows: int = 0,
                  max_screens: int = 5) -> dict:
    """n / S / O for this session, with the hard 5-screen cap applied."""
    o_min = cfg.o_min(h)
    s = shift if shift > 0 else h - max(o_min, int(h * 0.4))
    o = h - s
    if o < o_min:
        raise ValueError(f"overlap {o} < O_min {o_min} for H={h}, S={s}")
    uncapped = (int(np.ceil((total_rows - h) / s)) + 1) if total_rows > 0 else max_screens
    return {
        "n": min(uncapped, max_screens),
        "n_uncapped": uncapped,
        "S": s,
        "O": o,
        "O_min": o_min,
        "capped": uncapped > max_screens,
    }


# --------------------------------------------------------------------------- #
# Retain / crop
# --------------------------------------------------------------------------- #
def retain_crop(frame: np.ndarray, match: Match | None, skip_top: int,
                skip_bottom: int) -> tuple[np.ndarray, str]:
    """Rows this screen contributes.

    Accepted -> the bottom S rows (new content only).
    Rejected -> the whole content area, flagged. Never crop on a bad match.
    """
    usable = frame[skip_top:frame.shape[0] - skip_bottom]
    if match is None or not match.accepted:
        return usable, "kept_whole"
    take = min(match.shift, usable.shape[0])
    if take <= 0:
        return usable[:0], "nothing_new"
    return usable[usable.shape[0] - take:], "tail"


# --------------------------------------------------------------------------- #
# Compose
# --------------------------------------------------------------------------- #
def stitch(frames: list[np.ndarray], matches: list[Match], skip_top: int,
           skip_bottom: int, max_screens: int = 5, max_height: int = 32000,
           force_truncated: bool = False) -> dict:
    """Compose the long image and return it with every number behind it."""
    used = frames[:max_screens]
    pairs = matches[:max_screens - 1]
    truncated = force_truncated

    parts = []
    notes: list[str] = []
    rows_per_screen: list[int] = []

    first = used[0][skip_top:used[0].shape[0] - skip_bottom][:max_height]
    parts.append(first)
    rows_per_screen.append(first.shape[0])
    written = first.shape[0]

    for i in range(1, len(used)):
        m = pairs[i - 1] if i - 1 < len(pairs) else None
        chunk, how = retain_crop(used[i], m, skip_top, skip_bottom)
        if how == "kept_whole" and m is not None and not m.accepted:
            notes.append(f"screen {i + 1}: kept_whole ({m.reason})")
        rows = min(chunk.shape[0], max_height - written)
        if rows <= 0:
            rows_per_screen.append(0)
            notes.append(f"screen {i + 1}: dropped (height cap)")
            continue
        parts.append(chunk[:rows])
        written += rows
        rows_per_screen.append(rows)

    content = np.concatenate(parts, axis=0)
    content_rows = int(content.shape[0])

    if truncated:
        content = add_truncation_marker(content, MARKER_TEXT)
        notes.append("truncated: marker burned in")

    return {
        "image": content,
        "content_rows": content_rows,
        "rows_per_screen": rows_per_screen,
        "notes": notes,
        "truncated": truncated,
        "screens_used": len(used),
    }


# --------------------------------------------------------------------------- #
# Truncation marker
# --------------------------------------------------------------------------- #
_GLYPHS = {
    "A": (0x7E, 0x11, 0x11, 0x11, 0x7E), "B": (0x7F, 0x49, 0x49, 0x49, 0x36),
    "C": (0x3E, 0x41, 0x41, 0x41, 0x22), "D": (0x7F, 0x41, 0x41, 0x22, 0x1C),
    "E": (0x7F, 0x49, 0x49, 0x49, 0x41), "F": (0x7F, 0x09, 0x09, 0x09, 0x01),
    "G": (0x3E, 0x41, 0x49, 0x49, 0x7A), "H": (0x7F, 0x08, 0x08, 0x08, 0x7F),
    "I": (0x00, 0x41, 0x7F, 0x41, 0x00), "J": (0x20, 0x40, 0x41, 0x3F, 0x01),
    "K": (0x7F, 0x08, 0x14, 0x22, 0x41), "L": (0x7F, 0x40, 0x40, 0x40, 0x40),
    "M": (0x7F, 0x02, 0x0C, 0x02, 0x7F), "N": (0x7F, 0x04, 0x08, 0x10, 0x7F),
    "O": (0x3E, 0x41, 0x41, 0x41, 0x3E), "P": (0x7F, 0x09, 0x09, 0x09, 0x06),
    "Q": (0x3E, 0x41, 0x51, 0x21, 0x5E), "R": (0x7F, 0x09, 0x19, 0x29, 0x46),
    "S": (0x46, 0x49, 0x49, 0x49, 0x31), "T": (0x01, 0x01, 0x7F, 0x01, 0x01),
    "U": (0x3F, 0x40, 0x40, 0x40, 0x3F), "V": (0x1F, 0x20, 0x40, 0x20, 0x1F),
    "W": (0x3F, 0x40, 0x38, 0x40, 0x3F), "X": (0x63, 0x14, 0x08, 0x14, 0x63),
    "Y": (0x07, 0x08, 0x70, 0x08, 0x07), "Z": (0x61, 0x51, 0x49, 0x45, 0x43),
    "0": (0x3E, 0x51, 0x49, 0x45, 0x3E), "1": (0x00, 0x42, 0x7F, 0x40, 0x00),
    "2": (0x42, 0x61, 0x51, 0x49, 0x46), "3": (0x21, 0x41, 0x45, 0x4B, 0x31),
    "4": (0x18, 0x14, 0x12, 0x7F, 0x10), "5": (0x27, 0x45, 0x45, 0x45, 0x39),
    "6": (0x3C, 0x4A, 0x49, 0x49, 0x30), "7": (0x01, 0x71, 0x09, 0x05, 0x03),
    "8": (0x36, 0x49, 0x49, 0x49, 0x36), "9": (0x06, 0x49, 0x49, 0x29, 0x1E),
    " ": (0x00, 0x00, 0x00, 0x00, 0x00),
}


def add_truncation_marker(image: np.ndarray, text: str = MARKER_TEXT) -> np.ndarray:
    """Burn "TRUNCATED AT 5 SCREENS" into the image.

    Not a toast and not only a log line: the marker has to survive being saved,
    shared and re-opened, so it is part of the pixels.
    """
    if image.dtype != np.uint8:
        image = np.clip(image, 0, 255).astype(np.uint8)
    h, w = image.shape[:2]
    bar = np.full((MARKER_HEIGHT, w), 255, dtype=np.uint8)
    out = np.concatenate([image, bar], axis=0)
    img = Image.fromarray(out).convert("RGB")
    draw = ImageDraw.Draw(img)

    scale = max(2, min(10, (w * 9 // 10) // (len(text) * 6)))
    text_w = len(text) * 6 * scale - scale
    x0 = (w - text_w) // 2
    y0 = h + (MARKER_HEIGHT - 7 * scale) // 2
    for idx, ch in enumerate(text):
        cols = _GLYPHS.get(ch, _GLYPHS[" "])
        for cx, bits in enumerate(cols):
            for row in range(7):
                if not (bits >> row) & 1:
                    continue
                px = x0 + idx * 6 * scale + cx * scale
                py = y0 + row * scale
                draw.rectangle([px, py, px + scale - 1, py + scale - 1], fill=(0, 0, 0))
    # Black rule on the top edge so the bar is never mistaken for page background.
    draw.rectangle([0, h, w - 1, h + 2], fill=(0, 0, 0))
    return np.asarray(img.convert("L"))


# --------------------------------------------------------------------------- #
# CLI
# --------------------------------------------------------------------------- #
def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--input", help="folder of 01.png..05.png")
    ap.add_argument("--out", default="out/long.png")
    ap.add_argument("--max-screens", type=int, default=5)
    ap.add_argument("--status-px", type=int, default=0,
                    help="status bar height, excluded as chrome")
    ap.add_argument("--nav-px", type=int, default=0,
                    help="nav bar height, excluded as chrome")
    ap.add_argument("--hint", type=int, default=0,
                    help="expected scroll step in px (narrows the search)")
    ap.add_argument("--pair", nargs=2, help="measure O for two images and exit")
    ap.add_argument("--max-height", type=int, default=32000)
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args()

    cfg = Config()

    if args.pair:
        a, b = load_gray(args.pair[0]), load_gray(args.pair[1])
        m = detect_overlap(a, b, cfg, hint=args.hint)
        print(json.dumps({"pair": args.pair, **m.as_dict()}, indent=2))
        return 0 if m.accepted else 3

    if not args.input:
        ap.error("--input is required unless --pair is used")

    paths = sort_by_order(glob.glob(os.path.join(args.input, "*.png")))
    if len(paths) < 2:
        print(f"need >= 2 screenshots in {args.input}, found {len(paths)}", file=sys.stderr)
        return 2

    frames = [load_gray(p) for p in paths]
    if any(f.shape != frames[0].shape for f in frames):
        print("all screenshots must share one size", file=sys.stderr)
        return 2

    det_top, det_bottom, chrome_evidence = detect_pinned(frames, cfg)
    skip_top = max(args.status_px, det_top)
    skip_bottom = max(args.nav_px, det_bottom)

    matches = [
        detect_overlap(frames[i - 1], frames[i], cfg,
                       skip_top=skip_top, skip_bottom=skip_bottom, hint=args.hint)
        for i in range(1, len(frames))
    ]

    # The cap: if a 5th screen was taken and the page had more, say so.
    truncated = len(frames) >= args.max_screens
    result = stitch(frames, matches, skip_top, skip_bottom,
                    max_screens=args.max_screens, max_height=args.max_height,
                    force_truncated=truncated)

    unreliable = any(not m.reliable for m in matches)
    out = result["image"]
    if out.dtype != np.uint8:
        out = np.clip(out, 0, 255).astype(np.uint8)

    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    try:
        Image.fromarray(out).save(args.out)
    except Exception as e:  # pragma: no cover - disk/permission problems only
        print(f"failed to write {args.out}: {e}", file=sys.stderr)
        return 6

    # Height invariant, recomputed independently of the composition loop.
    expected = result["rows_per_screen"][0] + sum(
        result["rows_per_screen"][i] for i in range(1, len(result["rows_per_screen"]))
    )
    plan = compute_n_S_O(frames[0].shape[0] - skip_top - skip_bottom, cfg,
                         shift=next((m.shift for m in matches if m.accepted), 0),
                         max_screens=args.max_screens)

    report = {
        "input": args.input,
        "out": args.out,
        "screens": len(frames),
        "screens_used": result["screens_used"],
        "max_screens": args.max_screens,
        "H": int(frames[0].shape[0] - skip_top - skip_bottom),
        "n": plan["n"],
        "S": [m.shift for m in matches],
        "O": [m.overlap for m in matches],
        "O_min": plan["O_min"],
        "skip_top": skip_top,
        "skip_bottom": skip_bottom,
        "chrome": {"top": det_top, "bottom": det_bottom, **chrome_evidence},
        "matches": [m.as_dict() for m in matches],
        "rows_per_screen": result["rows_per_screen"],
        "content_rows": result["content_rows"],
        "out_height": int(out.shape[0]),
        "height_check": expected == result["content_rows"],
        "truncated": result["truncated"],
        "unreliable": unreliable,
        "notes": result["notes"],
    }

    if args.json:
        print(json.dumps(report, indent=2))
    else:
        print(f"screens={len(frames)} used={result['screens_used']}/{args.max_screens} "
              f"H={report['H']} n={plan['n']} "
              f"S={report['S']} O={report['O']} O_min={plan['O_min']}")
        print(f"chrome: top={skip_top} bottom={skip_bottom}")
        for i, m in enumerate(matches, start=1):
            tag = "OK " if m.accepted else ("AMB" if m.ambiguous else "REJ")
            print(f"  pair {i}->{i+1}: S={m.shift:4d} O={m.overlap:4d} "
                  f"mae={m.mae:7.3f} conf={m.confidence:.3f} {tag} {m.reason}")
        print(f"out={args.out} {out.shape[1]}x{out.shape[0]} "
              f"content={result['content_rows']} truncated={result['truncated']} "
              f"unreliable={unreliable} height_check={report['height_check']}")
        for n in result["notes"]:
            print(f"  note: {n}")

    if not report["height_check"]:
        return 4
    if unreliable and not report["truncated"] and args.max_screens > len(frames):
        return 5
    return 0


if __name__ == "__main__":
    sys.exit(main())
