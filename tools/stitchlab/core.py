#!/usr/bin/env python3
"""Core long-screenshot math for a SINGLE post detail page (max 5 screens).

Pure numpy + PIL, no device access. This is the executable oracle: the Kotlin
core in `longshot/app/src/main/kotlin/dev/longshot/core/` mirrors it function
for function, and every number printed here is reproducible with
`tools/stitchlab/accept.py`.

Geometry contract (identical in both implementations):

  Frames are full screen captures of the same scroller. Status bar and nav bar
  are chrome and are excluded before matching. For a scroll of S rows:
      next[y] == prev[y + S]   wherever both exist
  so shift = S = how far the content moved up.

  O = H - S  (overlap), enforced >= O_MIN = max(96 px, 8% of H).
  Retain rule: first frame keeps all content rows; every later frame keeps only
  its bottom S rows. Output height therefore equals the sum of retained rows:
      T_out = (H - top - bottom) + sum(S_i)   for accepted pairs
  which is the invariant checked by `height_check_ok`.

  Frames n (5-screen cap):
      n = min(ceil((T - H) / S) + 1, 5)      when total height T is known
      n = 5                                   otherwise (stop earlier on failure)

Matching signal: mean absolute luma error over downscaled frames, scanned over
every plausible shift. This replaced row-gradient NCC after measurement: on a
real post detail page the NCC peaks were noise (best 0.63 at shift 2188 for a
true shift of 800), while MAE put the true shift at 10.3 against a median of
38.0. Confidence is the ratio min/median, not an absolute threshold — a video
post and a text post have different absolute floors, and only the ratio says
"this shift is special".
"""
from __future__ import annotations

from dataclasses import dataclass, asdict
import numpy as np

# Tunables. Keep in sync with dev.longshot.core.CoreConfig.
DOWNSCALE = 4
MAX_SHIFT_CONFIDENCE = 0.55   # min/median of the MAE landscape; lower is better
MIN_AMBIGUITY_GAP = 1.25      # best valley must beat the next valley by this
O_MIN_ABS = 96
O_MIN_FRACTION = 0.08
IDENTICAL_MAE = 1.5
LOW_TEXTURE_EDGE = 2.0        # mean |dLuma/dx| below this = no usable texture
MAX_SCREENS = 5


@dataclass
class Config:
    downscale: int = DOWNSCALE
    max_confidence_ratio: float = MAX_SHIFT_CONFIDENCE
    min_ambiguity_gap: float = MIN_AMBIGUITY_GAP
    o_min_abs: int = O_MIN_ABS
    o_min_fraction: float = O_MIN_FRACTION
    max_screens: int = MAX_SCREENS
    hint_tolerance: float = 0.35
    pinned_rel_threshold: float = 0.35

    def o_min(self, h: int) -> int:
        return max(self.o_min_abs, int(round(h * self.o_min_fraction)))


@dataclass
class Match:
    accepted: bool
    shift: int
    overlap: int
    mae: float
    median_mae: float
    confidence: float        # mae / median, lower = more distinctive
    reason: str
    reliable: bool = True
    ambiguous: bool = False

    def as_dict(self) -> dict:
        return asdict(self)


def detect_pinned(frames: list[np.ndarray], cfg: Config,
                  chrome_max_fraction: float = 0.25) -> tuple[int, int, dict]:
    """Rows of pinned chrome at the top and bottom, measured across the session.

    Pinned chrome is identical at the SAME row index in consecutive frames —
    it does not move, so comparing with the scroll shift applied finds nothing.
    The threshold is relative to the median row difference of that pair, not
    absolute: a real reply box has a blurred backdrop and a counter that can tick,
    so rows that "should be identical" differ by 1-3 luma levels, while content
    rows differ by 20-40. An absolute cut at 3 therefore missed the reply box
    entirely, which is how the same footer got copied into every seam.

    The cap (25% of the frame per side) exists because a screen that did not
    scroll at all would otherwise look entirely pinned, and excluding it would
    discard the frame.
    """
    if len(frames) < 2:
        return 0, 0, {}
    tops, bottoms = [], []
    for i in range(1, min(len(frames), 3)):
        a, b = frames[i - 1], frames[i]
        if a.shape != b.shape:
            continue
        diff = np.abs(a - b).mean(axis=1)
        med = float(np.median(diff))
        thr = med * cfg.pinned_rel_threshold
        limit = int(a.shape[0] * chrome_max_fraction)
        small = diff < thr
        run_t, run_b = 0, 0
        for y in range(min(limit, len(small))):
            if small[y]:
                run_t += 1
            else:
                break
        for y in range(1, min(limit, len(small)) + 1):
            if small[-y]:
                run_b += 1
            else:
                break
        tops.append(run_t)
        bottoms.append(run_b)
    if not tops:
        return 0, 0, {}
    # Session-wide value: the largest chrome seen, so no frame leaks it.
    top = max(tops) if tops else 0
    bottom = max(bottoms) if bottoms else 0
    # A run shorter than a plausible bar is noise, not chrome.
    top = top if top >= 40 else 0
    bottom = bottom if bottom >= 40 else 0
    return top, bottom, {"runs_top": tops, "runs_bottom": bottoms}


def gray(img) -> np.ndarray:
    """Single-channel float32 view — the matcher is monochrome by design."""
    return np.asarray(img, dtype=np.float32)


def downscale(a: np.ndarray, k: int = DOWNSCALE) -> np.ndarray:
    """Box-average downscale. Averaging (not sampling) kills video dither noise."""
    h, w = a.shape
    hh, ww = h // k, w // k
    if hh < 4 or ww < 4:
        return a
    return a[:hh * k, :ww * k].reshape(hh, k, ww, k).mean(axis=(1, 3))


def edge_energy(a: np.ndarray) -> float:
    """Mean |dLuma/dx| — used to refuse matching on blank/near-blank frames."""
    if a.shape[1] < 4:
        return 0.0
    return float(np.abs(np.diff(a[::4], axis=1)).mean())


def identical(a: np.ndarray, b: np.ndarray) -> bool:
    if a.shape != b.shape:
        return False
    if a.shape[0] < 8:
        return False
    return float(np.abs(a[::4, ::4] - b[::4, ::4]).mean()) < IDENTICAL_MAE


def mae_at(a: np.ndarray, b: np.ndarray, shift: int) -> float:
    """MAE between a[shift:] and b[:h-shift] on already-downscaled frames."""
    h = min(a.shape[0], b.shape[0])
    n = h - shift
    if n <= 0:
        return float("inf")
    return float(np.abs(a[shift:shift + n] - b[:n]).mean())


def landscape(a: np.ndarray, b: np.ndarray, lo: int, hi: int) -> list[tuple[float, int]]:
    return [(mae_at(a, b, s), s) for s in range(lo, hi + 1)]


def match(prev: np.ndarray, nxt: np.ndarray, cfg: Config,
          skip_top: int = 0, skip_bottom: int = 0, hint: int = 0) -> Match:
    """Align two adjacent frames. Returns shift S and the evidence for it."""
    def crop(f):
        return f[skip_top:f.shape[0] - skip_bottom]

    a_full, b_full = crop(prev), crop(nxt)
    h = min(a_full.shape[0], b_full.shape[0])
    o_min = cfg.o_min(h)
    if h <= o_min + 16:
        return Match(False, 0, 0, float("inf"), float("inf"), float("inf"),
                     "chrome_covers_frame", False)

    if identical(a_full, b_full):
        # The screen did not move: re-matching the same pixels cannot help, the
        # caller must scroll again. Reporting "no match" here sends people
        # tuning thresholds for a capture bug.
        return Match(False, 0, 0, float("inf"), float("inf"), float("inf"),
                     "frames_identical", False)

    if edge_energy(a_full) < LOW_TEXTURE_EDGE or edge_energy(b_full) < LOW_TEXTURE_EDGE:
        return Match(False, 0, 0, float("inf"), float("inf"), float("inf"),
                     "low_texture_unreliable", False)

    d = cfg.downscale
    a, b = downscale(a_full, d), downscale(b_full, d)
    hd = min(a.shape[0], b.shape[0])
    min_ov_d = max(4, o_min // d)

    lo, hi = 1, hd - min_ov_d - 1
    if hint > 0:
        lo = max(1, int(hint * (1 - cfg.hint_tolerance) / d))
        hi = min(hi, int(hint * (1 + cfg.hint_tolerance) / d))
    if hi <= lo:
        return Match(False, 0, 0, float("inf"), float("inf"), float("inf"),
                     "no_candidate_shift", False)

    raw = landscape(a, b, lo, hi)
    # Median of the MAE landscape, taken BEFORE sorting: it is the baseline a
    # wrong shift scores, so the winner's ratio to it is the only absolute-free
    # measure of "this shift is special" we can trust across different content.
    median = float(np.median([m for m, _ in raw]))
    raw.sort(key=lambda x: x[0])
    best_coarse_mae, best_s = raw[0]
    conf = best_coarse_mae / median if median > 1e-6 else float("inf")

    # Refine the strongest few coarse valleys at FULL resolution before judging
    # ambiguity. The coarse pass is quantised to multiples of `d`, so a true
    # shift of 806 lands at 804 and scores ~5 instead of ~0.01; comparing that
    # quantisation floor against a genuine repeated block 900 rows away makes
    # every real pair look ambiguous.
    gap_s = d * 2
    candidates = [best_s]
    for m, s in raw[1:]:
        if len(candidates) >= 3:
            break
        if all(abs(s - c) > gap_s for c in candidates):
            candidates.append(s)

    def refine(s_ds: int) -> tuple[float, int]:
        centre = s_ds * d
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

    ok = (conf <= cfg.max_confidence_ratio) and not ambiguous
    if ok:
        reason = "accepted"
    elif ambiguous:
        reason = f"ambiguous(second/best={second_full / max(best_full, 1e-9):.2f})"
    else:
        reason = f"weak_match(conf={conf:.2f}>{cfg.max_confidence_ratio})"

    return Match(ok, best_shift if ok else 0, h - best_shift, best_full,
                 float(median), conf, reason, reliable=ok, ambiguous=ambiguous)


def plan(h: int, cfg: Config, shift: int = 0, total_height: int = 0) -> dict:
    """Return n / S / O for the capture plan, with the 5-screen cap applied."""
    o_min = cfg.o_min(h)
    s = shift if shift > 0 else h - max(o_min, int(h * 0.4))
    o = h - s
    if o < o_min:
        raise ValueError(f"overlap {o} < O_MIN {o_min} for H={h}, S={s}")
    n_uncapped = (int(np.ceil((total_height - h) / s)) + 1) if total_height > 0 else cfg.max_screens
    return {
        "H": h, "S": s, "O": o, "O_min": o_min,
        "n": min(n_uncapped, cfg.max_screens),
        "n_uncapped": n_uncapped,
        "truncated_by_cap": n_uncapped > cfg.max_screens,
        "T_known": total_height,
    }


def compose(frames: list[np.ndarray], matches: list[Match], skip_top: int,
            skip_bottom: int, max_height: int = 32000
            ) -> tuple[np.ndarray, list[str], list[int]]:
    """Stitch with the retain rule. Returns (image, notes, rows_per_frame).

    nextFree is a cursor past written content, not the top of the last frame:
    a frame contributes exactly S new rows taken from its bottom.
    """
    notes: list[str] = []
    if not frames:
        return np.zeros((0, 0), dtype=np.uint8), ["no_frames"], []

    first = frames[0][skip_top:frames[0].shape[0] - skip_bottom][:max_height]
    canvas = [first]
    written = first.shape[0]
    rows_per_frame = [written]

    for i, m in enumerate(matches, start=1):
        frame = frames[i]
        usable = frame[skip_top:frame.shape[0] - skip_bottom]
        if not m.accepted:
            # Never crop what cannot be aligned: a cropped bad match looks like
            # a plausible image with a hole in it. Keep the whole screen, flag it.
            rows = min(usable.shape[0], max_height - written)
            if rows > 0:
                canvas.append(usable[:rows])
                written += rows
                rows_per_frame.append(rows)
                notes.append(f"frame {i}: kept_whole ({m.reason})")
            else:
                rows_per_frame.append(0)
                notes.append(f"frame {i}: dropped (height cap)")
            continue

        take = min(m.shift, usable.shape[0])
        rows = min(take, max_height - written)
        if rows <= 0:
            rows_per_frame.append(0)
            notes.append(f"frame {i}: nothing_new")
            continue
        canvas.append(usable[usable.shape[0] - take:][:rows])
        written += rows
        rows_per_frame.append(rows)

    return np.concatenate(canvas, axis=0), notes, rows_per_frame


def add_truncation_marker(image: np.ndarray, text: str = "TRUNCATED AT 5 SCREENS"
                          ) -> np.ndarray:
    """Paint a hard, unmistakable bar at the bottom of a truncated result.

    Deliberately not a toast or a log line: the marker must survive being shared,
    so it is burned into the pixels.
    """
    from PIL import Image, ImageDraw

    h, w = image.shape[:2]
    bar = 96
    out = np.zeros((h + bar, w), dtype=np.uint8)
    out[:h] = image
    out[h:] = 255
    img = Image.fromarray(out, mode="L").convert("RGB")
    draw = ImageDraw.Draw(img)
    size = 34
    bbox = draw.textbbox((0, 0), text)
    while size > 12 and bbox[2] - bbox[0] > w * 0.9:
        size -= 2
        bbox = draw.textbbox((0, 0), text)
    tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
    draw.text(((w - tw) // 2, h + (bar - th) // 2), text, fill=(0, 0, 0))
    # dark separator so the bar is never mistaken for page background
    draw.rectangle([0, h, w - 1, h + bar - 1], outline=(0, 0, 0), width=2)
    return np.asarray(img)
