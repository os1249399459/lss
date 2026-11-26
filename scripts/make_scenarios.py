#!/usr/bin/env python3
"""Generate deterministic scenario fixtures that a real device cannot produce on
demand: a near-blank screen, a page with fixed bars on both sides, and a card
whose content repeats (the ambiguity trap).

Everything else in testdata/scenarios/ is a real adb capture. These are
synthetic ON PURPOSE, and each meta.txt says `source=synthetic`.

  python3 scripts/make_scenarios.py
"""
from __future__ import annotations

import os
import sys

import numpy as np
from PIL import Image

ROOT = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                    "testdata", "scenarios")
W, H = 1080, 2400


def save(folder: str, idx: int, a: np.ndarray) -> None:
    os.makedirs(folder, exist_ok=True)
    Image.fromarray(np.clip(a, 0, 255).astype(np.uint8)).save(
        os.path.join(folder, f"{idx:02d}.png")
    )


def meta(folder: str, scenario: str, expect: str, reliable: bool, desc: str) -> None:
    os.makedirs(folder, exist_ok=True)
    with open(os.path.join(folder, "meta.txt"), "w", encoding="utf-8") as fh:
        fh.write(f"scenario={scenario}\n")
        fh.write(f"expect={expect}\n")
        fh.write(f"expect_reliable={'true' if reliable else 'false'}\n")
        fh.write(f"desc={desc}\n")
        fh.write("source=synthetic\n")


def text_page(total: int = 9000, seed: int = 11) -> np.ndarray:
    """A tall page of text-like rows on a dark background (#000-ish, like X)."""
    rnd = np.random.RandomState(seed)
    page = np.full((total, W), 12, dtype=np.float32)
    y = 60
    while y < total - 40:
        line_h = 26
        x = 40 + rnd.randint(0, 40)
        while x < W - 60:
            # Glyph-scale strokes, not paragraph-scale blocks: real rendered text
            # alternates light and dark every few pixels, and that edge density is
            # what the texture gate is calibrated against (a real X screen measures
            # ~3.2 mean |dLuma/dx|). Long flat runs would make the fixture look
            # like a blank screen and test the wrong path.
            word_end = min(x + 40 + rnd.randint(0, 90), W - 60)
            while x < word_end:
                stroke = 3 + rnd.randint(0, 9)
                v = 150 + rnd.randint(0, 100)
                page[y:y + line_h, x:min(x + stroke, word_end)] = v
                x += stroke + 2 + rnd.randint(0, 6)
            x += 10 + rnd.randint(0, 14)   # space between words
        y += line_h + 26
    return page


def fixed_bars(page: np.ndarray, offset: int, top: int = 120, bottom: int = 180) -> np.ndarray:
    """Crop a window and stamp identical bars on both sides of it."""
    win = page[offset:offset + H].copy()
    win[:top] = 26
    win[top:top + 8] = 90
    win[H - bottom:] = 24
    win[H - bottom:H - bottom + 10] = 70
    win[H - 8:] = 40
    return win


def main() -> int:
    page = text_page()

    # low_texture: a near-blank screen with one small block. Must be refused.
    folder = os.path.join(ROOT, "low_texture")
    for i in range(3):
        y = np.linspace(18, 30, H, dtype=np.float32)[:, None]
        a = np.repeat(y, W, axis=1)
        a[600 + i * 5:660 + i * 5, 300:380] = 41
        save(folder, i + 1, a)
    meta(folder, "low_texture", "unreliable", False,
         "near-uniform screen: no texture to align on, must refuse rather than guess")

    # fixed_bars: pinned bars top AND bottom on every screen.
    folder = os.path.join(ROOT, "fixed_bars")
    for i, off in enumerate([0, 760, 1520, 2280]):
        save(folder, i + 1, fixed_bars(page, off))
    meta(folder, "fixed_bars", "cropped_each_screen", True,
         "identical top and bottom bars on every screen: both must be excluded, "
         "so the bars appear once each, not once per screen")

    # poll / card_kept: a tall card (chart) at a fixed place in the page, scrolled
    # past normally. The card must survive in the output.
    folder = os.path.join(ROOT, "poll")
    card_page = page.copy()
    for y in range(2400, 3000):
        card_page[y, 60:1020] = 30
        if (y - 2400) % 90 < 4:
            card_page[y, 60:1020] = 120
    for i, off in enumerate([0, 700, 1400]):
        save(folder, i + 1, fixed_bars(card_page, off, top=0, bottom=0))
    meta(folder, "poll", "card_kept", True,
         "a tall card inside the page: stitched normally, card rows present once")

    # quoted: a quoted-post block that must not be split by a seam.
    folder = os.path.join(ROOT, "quoted")
    q_page = page.copy()
    q_page[1000:1900, 70:1010] = 20          # quote card background
    q_page[1000:1006, 70:1010] = 110         # card border
    q_page[1894:1900, 70:1010] = 110
    for i, off in enumerate([0, 700, 1400, 2100]):
        save(folder, i + 1, fixed_bars(q_page, off, top=0, bottom=0))
    meta(folder, "quoted", "quote_boundary_kept", True,
         "quote card sits inside the page; seams must not cut through it")

    # image_post: a full-bleed photo block. Must stitch, and the fixed bars must
    # not be duplicated (the classic "footer repeated per screen" defect).
    folder = os.path.join(ROOT, "image_post")
    img_page = page.copy()
    rnd = np.random.RandomState(5)
    block = rnd.randint(20, 235, size=(1500, 940)).astype(np.float32)
    img_page[1800:3300, 70:1010] = block
    for i, off in enumerate([0, 700, 1400]):
        save(folder, i + 1, fixed_bars(img_page, off, top=120, bottom=180))
    meta(folder, "image_post", "stitched_no_dup_chrome", True,
         "post with a large photo block: stitched, and the pinned bars appear once "
         "each rather than once per screen")

    # ad: a promoted CARD that animates between captures -- which is what real
    # promoted slots do (autoplaying video/creative). A STATIC banner, by
    # contrast, stitches perfectly well and is not a defect case; that is why this
    # fixture animates. The banner occupies a third of the screen, so the overlap
    # that matters for alignment is mostly unstable content.
    folder = os.path.join(ROOT, "ad")
    rnd2 = np.random.RandomState(21)
    for i, off in enumerate([0, 700, 1400]):
        frame = fixed_bars(page, off, top=0, bottom=0)
        banner = rnd2.randint(0, 255, size=(800, 1000)).astype(np.float32)
        frame[900:1700, 40:1040] = banner
        save(folder, i + 1, frame)
    meta(folder, "ad", "rejected_or_marked", False,
         "promoted card whose creative changes between captures: refused or "
         "explicitly marked, never silently stitched as if it were post content")

    # reply_context: main post at the top, reply thread below it.
    folder = os.path.join(ROOT, "reply_context")
    ctx_page = page.copy()
    ctx_page[0:1200] = text_page(1200, seed=99)          # main post body
    ctx_page[1200:1240] = 90                             # divider
    ctx_page[1240:4000] = text_page(2760, seed=123)      # replies
    for i, off in enumerate([0, 760, 1520, 2280]):
        save(folder, i + 1, fixed_bars(ctx_page, off, top=0, bottom=0))
    meta(folder, "reply_context", "main_post_priority", True,
         "main post at the top with replies below: the main post must be the head "
         "of the output, in reading order")

    print(f"wrote low_texture, fixed_bars, poll, quoted, image_post, ad, "
          f"reply_context under {ROOT}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
