# Synthetic harness (P1 / G1)

`core/src/test/kotlin/dev/longshot/core/SyntheticTweets.kt` renders deterministic
tweet-detail pages; `SyntheticHarnessTest` drives them through the real matcher.

## Why generated, not committed PNGs

The harness is the calibration authority for every threshold the matcher freezes, so
ground truth must be *constructed*, not eyeballed. A page is rendered, then sliced
into screens at a known step, so `trueOffsetPx` is correct by definition.

Determinism: integer arithmetic on a per-variant `java.util.Random` seed. Same seed
produces byte-identical frames; a test asserts this, and a second test asserts a
different seed produces different bytes (otherwise the first test is vacuous).

## Variants

| tag | variant | what it must prove |
|---|---|---|
| a | clean text | both strategies nail the offset |
| b | image-heavy | low row structure inside photos |
| c | nested quote | 2D fails, 1D recovers (sub-pixel re-render) |
| d | near-duplicate | classified duplicate, never a seam |
| e | zero overlap | a skipped screen is refused |
| f | jitter | ±2 px survives on both paths |
| g | ambiguous | competing peaks of similar score → `unreliable` |
| h | insufficient | non-zero overlap below the floor → `insufficient_overlap` |

(g) is built from a card repeated at a 300-row pitch, so the true shift and
truth±300 are *indistinguishable*. It is deliberately NOT pushed above the texture
gate by stacking glyph passes: that overdrew earlier strokes and **lowered** edge
energy. Within-row texture raises the gate without touching vertical repetition.

(h) ignores the caller's step and uses `SCREEN_ROWS - 60`, because a 400-row step is
a perfectly healthy overlap — without this the key would have no fixture that can
produce it.

## Theme pairs

Variants that exercise cropping (a, b) ship in light and dark; a test asserts the two
renderings differ, so the theme cannot be silently ignored.

## Manifests

Each fixture exposes `manifestLines()`: `pair=N offset=PX variant=TAG`. Assertions
read offsets from here, never from a literal.

## Baseline (P1 exit state, current matcher, seed 20251128, step 400)

| variant | pair | truth | accepted | shift | strategy |
|---|---|---|---|---|---|
| a | 1,2 | 400 | yes | 400 | 2D |
| b | 1,2 | 400 | yes | 400 | 2D |
| c | 1,2 | 400 | yes | 400 | 2D |
| d | 1 | 0 | no (`frames_identical`) | — | 2D |
| d | 2 | 400 | yes | 400 | 2D |
| e | 1,2 | 2400 | no | — | 1D |
| f | 1,2 | 400 | yes | 400 | 2D |
| g | 1,2 | 400 | yes | 400 | 2D |
| h | 1,2 | 1140 | no | — | — |

### Known defect found by the harness

With **no hint**, the 1D fallback accepts a shift on a genuinely zero-overlap pair
(measured: variant e pair 2, `shift=902`, `overlap=298`, MAD 0.17). A text page's
row-variance profile is itself periodic, so an unrelated window can find a low-MAD
shift; nothing in the 1D path checks that the overlap is real. With a plausible hint
the same pair is correctly refused, which is why the device never showed it —
capture always supplies a hint.

Pinned by `KNOWN DEFECT - zero overlap without a hint is currently accepted by 1D`,
so P4 flips it explicitly rather than the fix passing unnoticed.

### Baseline gap for P4

Variant (g) currently **matches** rather than classifying `unreliable`, and variant
(c) is handled by 2D without needing the fallback. Both are recorded here as the
state P4 must change; neither is asserted as correct.
