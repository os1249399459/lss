#!/usr/bin/env python3
"""Validate the 1D row-profile stitcher used by Stitch's non-homography path.

Usage:
  ./stitchcheck.py a.png b.png --sticky 180          # report shift + confidence
  ./stitchcheck.py --selftest                        # synthetic ground truth

Exit code 0 = shift accepted, 2 = rejected (no reliable overlap), 1 = usage error.
"""
import argparse
import sys

import numpy as np
from PIL import Image

# --- tunables (mirror the Kotlin implementation) -----------------------------
DOWNSCALE = 4          # work at 1/4 resolution, then refine at full res
MIN_OVERLAP = 50       # px of overlap required to trust a match (downscaled)
MIN_CORR = 0.85        # peak normalized correlation
MAX_MAE = 6.0          # mean abs gray error inside the overlap, after alignment


def gray(img):
    a = np.asarray(img.convert("RGB"), dtype=np.float32)
    return 0.299 * a[..., 0] + 0.587 * a[..., 1] + 0.114 * a[..., 2]


def row_profile(g, skip_top, scale=DOWNSCALE):
    """Row-wise gradient energy: robust to uniform-filled text blocks, ignores
    horizontal color changes. Skipping the top N rows discards a sticky header."""
    sub = g[skip_top:][::scale, ::scale]
    if sub.shape[0] < MIN_OVERLAP or sub.shape[1] < 2:
        return None
    return np.abs(np.diff(sub, axis=1)).mean(axis=1)


def _ncc(x, y):
    x = x - x.mean()
    y = y - y.mean()
    den = x.std() * y.std() * len(x)
    return float(np.dot(x, y) / den) if den > 1e-9 else 0.0


def search_shift(ra, rb, min_overlap=MIN_OVERLAP):
    """Return (best_shift, best_corr, second_corr) in downscaled px.

    b is assumed to be a later frame, scrolled DOWN by `shift` rows relative to a,
    so a[shift:] must line up with b[:len-shift]."""
    h = len(ra)
    best = (-2.0, 0, 0.0)
    second = -2.0
    for s in range(1, h - min_overlap):
        corr = _ncc(ra[s:], rb[: h - s])
        if corr > best[0]:
            second = max(second, best[0])
            best = (corr, s, 0.0)
        elif corr > second:
            second = corr
    return best[1], best[0], max(second, 0.0)


def refine(g0, g1, shift, skip_top, radius=DOWNSCALE * 2):
    """Full-resolution +/-radius search around the downscaled estimate."""
    best = (1e9, shift)
    for s in range(max(1, shift - radius), shift + radius + 1):
        a = g0[skip_top + s:]
        b = g1[skip_top:]
        n = min(len(a), len(b))
        if n < MIN_OVERLAP * DOWNSCALE:
            continue
        mae = float(np.abs(a[:n] - b[:n]).mean())
        if mae < best[0]:
            best = (mae, s)
    return best[1], best[0], n


def check(path0, path1, sticky=0):
    g0, g1 = gray(Image.open(path0)), gray(Image.open(path1))
    r0, r1 = row_profile(g0, sticky), row_profile(g1, sticky)
    if r0 is None or r1 is None:
        return {"ok": False, "reason": "frame too small after masking sticky region"}

    shift_ds, corr, second = search_shift(r0, r1)
    shift, mae, overlap = refine(g0, g1, shift_ds * DOWNSCALE, sticky)
    ratio = second / corr if corr > 0 else 0.0

    ok = corr >= MIN_CORR and mae <= MAX_MAE and overlap >= MIN_OVERLAP * DOWNSCALE
    reason = "accepted"
    if corr < MIN_CORR:
        reason = f"peak correlation {corr:.3f} < {MIN_CORR} (weak texture or no overlap)"
    elif mae > MAX_MAE:
        reason = f"pixel MAE {mae:.2f} > {MAX_MAE} (wrong alignment, or content moved)"
    elif overlap < MIN_OVERLAP * DOWNSCALE:
        reason = "insufficient overlap"
    return {
        "ok": ok,
        "shift": shift,
        "overlap": overlap,
        "corr": round(corr, 4),
        "second_peak": round(second, 4),
        "peak_ratio": round(ratio, 3),
        "mae": round(mae, 2),
        "reason": reason,
    }


# --- synthetic ground truth -------------------------------------------------
def _page(w=1080, h=9000, seed=1):
    from PIL import ImageDraw

    rng = np.random.default_rng(seed)
    img = Image.new("RGB", (w, h), "white")
    d = ImageDraw.Draw(img)
    y = 60
    while y < h - 80:
        for _ in range(int(rng.integers(1, 4))):
            lw = int(rng.integers(120, 900))
            d.rectangle([60, y, 60 + lw, y + 30],
                        fill=tuple(int(v) for v in rng.integers(0, 200, 3)))
            y += 52
        y += int(rng.integers(20, 90))
    return img


def _capture(page, scroll, vh=2400, sticky=180):
    frame = page.crop((0, scroll, page.width, scroll + vh))
    if sticky:
        frame.paste(page.crop((0, 0, page.width, sticky)), (0, 0))
    return frame


def selftest():
    import os
    import tempfile

    page = _page()
    # usable overlap = frame_height - scroll - sticky_header; MIN_OVERLAP*DOWNSCALE = 200px
    cases = [("overlap ~1220px", 1000, True),
             ("overlap ~2070px", 150, True),
             ("usable 400px", 2000, True),
             ("usable 120px", 2220, False),   # too little once the sticky header is masked
             ("no overlap", 2389, False)]
    tmp = tempfile.mkdtemp()
    failures = 0
    for name, scroll, expect_ok in cases:
        a = os.path.join(tmp, "a.png")
        b = os.path.join(tmp, "b.png")
        _capture(page, 0).save(a)
        _capture(page, scroll).save(b)
        r = check(a, b, sticky=180)
        good = r["ok"] == expect_ok
        failures += 0 if good else 1
        err = abs(r.get("shift", -1) - scroll) if r["ok"] else "-"
        print(f"{'PASS' if good else 'FAIL'} {name:16s} ok={r['ok']!s:5s} "
              f"shift={r.get('shift'):>5} err={err} corr={r.get('corr')} mae={r.get('mae')} "
              f"-> {r.get('reason')}")
    print(f"\n{len(cases) - failures}/{len(cases)} cases behaved as expected")
    return 1 if failures else 0


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("a", nargs="?")
    ap.add_argument("b", nargs="?")
    ap.add_argument("--sticky", type=int, default=0,
                    help="px of fixed header at the top of each frame to ignore")
    ap.add_argument("--selftest", action="store_true")
    args = ap.parse_args()
    if args.selftest:
        sys.exit(selftest())
    if not (args.a and args.b):
        ap.error("need two images, or --selftest")
    res = check(args.a, args.b, args.sticky)
    for k, v in res.items():
        print(f"{k:12s} {v}")
    sys.exit(0 if res["ok"] else 2)
