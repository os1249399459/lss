# scripts/ — WSL-side stitching tools

Runs on plain `python3` with `numpy` and `Pillow`. No Android SDK, no Gradle, no
emulator, no device required: this is the reference implementation of the
algorithm that `core/src/main/kotlin/dev/longshot/core/` mirrors.

## Why this exists

The Kotlin app cannot be built in WSL (by design), so iterating on stitching
logic through a CI build would be a ~10 minute round trip per change. Here it is
a 0.5 s run against real adb captures. The Kotlin module is ported from this file
and its unit tests encode the same numbers.

## Commands

```bash
# Stitch one post (up to 5 screens)
python3 scripts/stitch.py --input testdata/post_a --max-screens 5 --hint 760

# Machine-readable report
python3 scripts/stitch.py --input testdata/post_a --hint 760 --json | jq .

# Measure a single pair (O only)
python3 scripts/stitch.py --pair testdata/post_a/01.png testdata/post_a/02.png
```

Options: `--status-px` / `--nav-px` declare system chrome, `--hint` is the
expected scroll step in px (narrows the search), `--max-height` caps output,
`--out` sets the output path (default `out/long.png`).

Exit codes: `0` ok, `2` bad input, `3` pair rejected, `4` height invariant
broken, `5` unreliable match (kept whole, flagged), `6` write failed.

## The geometry, once

Frames are consecutive captures of the same scroller. With a scroll of `S` rows,
`next[y] == prev[y + S]` wherever both have content. So:

| symbol | meaning | rule |
|---|---|---|
| `H` | content height of one screen | `screen_h - status - nav` |
| `S` | scroll step | recovered by matching, checked against `--hint` |
| `O` | overlap | `H - S`, enforced `>= O_min = max(96, 8% of H)` |
| `n` | screens to capture | `min(ceil((T-H)/S)+1, 5)` when `T` known, else `5` |

Retain rule: screen 1 keeps every content row; each later screen keeps only its
bottom `S` rows. Output height is then exactly `sum(rows_per_screen)` — the
invariant the script asserts, and the one that catches the classic bug of
advancing the write cursor by `H - S` instead of `S`.

## Matching, and why it is MAE not NCC

`detect_overlap` compares `prev[S:]` against `next[:H-S]` by mean absolute luma
error over box-downscaled frames, scans all plausible `S`, then refines the
strongest few candidates at full resolution.

The confidence measure is `best_mae / median_mae` of that landscape — a
dimensionless "is this shift special" test. Absolute thresholds do not survive
different content: a video post and a text post have completely different MAE
floors.

Row-gradient NCC was tried first and **measured out**: on the real post used for
validation its best peak was `0.63` at a shift of 2188 for a true shift of 802,
because a few text rows dominate the profile while video frames and avatars add
broadband noise. MAE found 799 against a median of 41, a four-order-of-magnitude
margin with no tuning.

## Chrome

`detect_pinned` measures rows that are identical at the *same* row index in
consecutive frames — pinned chrome does not move, so a shift-compensated
comparison finds nothing. The threshold is relative to each pair's median row
difference, because a real reply box (blurred backdrop, ticking counter) differs
by 1-3 luma levels while content differs by 20-40. An absolute cut at 3 missed
the reply box entirely, and the same footer then got copied into every seam.

A 25%-per-side cap keeps an unscrolled frame from being classified as all-chrome.

## Reliable vs unreliable

A pair is `unreliable` when the confidence ratio is too high, or when a second,
far-away shift scores nearly as well (repetitive content: duplicated reply
blocks, a repeated card). Unreliable means **do not crop**: the screen is kept
whole and flagged. A cropped bad match looks like a plausible image with a hole
in it; a kept-whole screen is visibly duplicated and recoverable.

## The 5-screen cap

`--max-screens 5` is a hard product limit. If 5 screens were captured and the
page continued, `truncated=true` and `TRUNCATED AT 5 SCREENS` is burned into the
pixels — not just logged, because the marker has to survive being saved, shared
and re-opened.

## Validation

`python3 scripts/accept.py --sessions testdata/post_a --swipe 800` runs the
acceptance gates: capture integrity, overlap accuracy against the swipe,
height invariant, seam duplication, cap, and low-texture refusal.
