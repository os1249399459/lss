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

### LIVE DEFECT on the shipping path (not latent)

The 1D fallback accepts a shift on a genuinely zero-overlap pair: variant (e) pair 2,
`shift=902`, `overlap=298`, MAD 0.17. A text page's row-variance profile is itself
periodic, so an unrelated window finds a low-MAD shift, and nothing in the 1D
acceptance path verifies the overlap is real.

This is **reachable by every user today**, not a latent bug that only appears without
a hint. Ruling 4's audit:

| question | finding |
|---|---|
| who produces the hint in the release path? | **nobody** |
| `PostSession.stitch` → `matcher.match(...)` | passes no hint (defaults to 0 = unconstrained) |
| `TolerantStitcher` (the only hint-taking entry) | zero call sites in `app/src/main` |
| former producer | `ScrollCaptureService`, deleted in G-R |

Reproduction with the shipping path: pick two unrelated screenshots in the photo
picker. Manual screenshots carry no scroll metadata, so nothing supplies a hint, and
the fallback may compose a plausible-looking but fabricated long image. Silent
wrong output is the failure mode §0 least tolerates.

**Consequence for P4: the hintless path is the PRIMARY calibration target.**
A hint narrows the search window (speed only) and may never rescue a pair that
hintless matching rejects, nor flip a classification by tie-breaking. A permanent
gate asserts identical decisions with and without a hint across every fixture.

Pinned by `KNOWN DEFECT - zero overlap without a hint is currently accepted by 1D`,
so the fix is visible as a change of expectation rather than passing unnoticed.

### Baseline gap for P4

Variant (g) currently **matches** rather than classifying `unreliable`, and variant
(c) is handled by 2D without needing the fallback. Both are recorded here as the
state P4 must change; neither is asserted as correct.

---

# Evidence monotonicity (standing constraint)

> **No optimization may remove shifts from the evidence set that feeds a verdict.**
> `best`, `second`, rival statistics and `confidence` are computed over the **full
> admissible displacement range**, regardless of any hint. A hint may only reorder
> *evaluation*; it may never prune *evidence*.

Lawful windows **add** a veto after global adjudication (the ±R cross-validation
tree). Unlawful windows **subtract** candidates before adjudication (the hint-narrowed
scan). That is the boundary. Early termination of a scan once a good peak is found is
the same disease under another name and is forbidden by default; any exception needs
a verdict-preservation proof and a ruling.

Performance bound: the hinted path must never cost more than hintless. If a hint
cannot help legally, it degrades to a no-op. Correctness is not traded for speed.

## The three defects this constraint came from

All three are the same failure: **a verdict computed on truncated evidence looks
confident.**

| # | defect | how the evidence got truncated | severity |
|---|---|---|---|
| L8 | 1D accepted a shift on two unrelated screens (shift=1060, overlap=298, rel=0.23) | a *global* MAE threshold applied to a *local* verdict — row-rhythm correlation is periodicity, not content identity | visible: stitched unrelated screens |
| #2 | a 501-row pixel-perfect plateau accepted at an arbitrary point (shift=600, MAE 0.000 at +20) | `second < best * 1.25` degenerates to `0 < 0` at best=0, so perfect ties were never flagged | **silent: output looks perfect** |
| #3 | variant (g) accepted with hint=400 | the hint shrank the window to [340,460], one 300-row period fitted inside, so `second` was null | **silent: output looks perfect** |

#2 and #3 are worse than L8 because no user would ever report them. A defect that
produces a *visibly* wrong image gets caught by a human; a defect that produces a
*correct-looking* image on zero knowledge is invisible.

## Reachability proof that located defect #2

Ruling 9.2 turned "can I build a fixture" into an inequality on two constants:

- local branch fires ⇒ median over [s−R, s+R] ≤ ε ⇒ plateau P ≥ R+1
- global ε stays silent ⇒ all ties inside the exclusion zone ⇒ P/2 ≤ E
- together ⇒ **R+1 ≤ P ≤ 2E+1**, necessary condition **E ≥ R/2**

Read from the code: R (`crossRadius`) = 40, E (`RIVAL_GAP_DOWNSCALED` × `downscale`)
= 8 × 4 = 32. So E ≥ R/2 holds (32 ≥ 20) and a narrow-plateau band is reachable —
which is exactly where defect #2 was hiding. Had a test-only seam been granted without
this proof, the defect would have been buried under a green test.

# Calibration table

Every constant tuned against fixtures, with the fixture set it was calibrated on
(seed 20251128, step 400). Changing one requires an explicit ruling.

| constant | value | what it decides | calibrated on | role |
|---|---|---|---|---|
| `MAE_FAIL_THRESHOLD` (`CoreConfig.maxMae`) | 6.0 | 2D "cannot match at all" | real capture + (a),(f) | also the cross-validation (a) branch |
| `ambiguityEpsilon` | 0.02 | MAE differences below this are not meaningful | (g) tie 0.0/0.0, (i) plateau | **three roles**: 1D peak tie, 2D peak tie (#2 fix), pixel-exactness (`best ≤ ε`) |
| `maxConfidenceRatio` | 0.55 | best/median below which a peak is "prominent" | (a),(f)=0.000 vs (e)=0.803 | 2D accept gate and cross-validation tree |
| `projectionMinGap` | 1.12 | 1D rival must be this much worse | (c),(g) | multiplicative, paired with ε |
| `projectionMaxRelativeMad` | 0.35 | profile MAD relative to spread | (c) | 1D profile gate |
| `projectionMinSpread` | 0.05 | least profile structure that can decide | flat synthetic band | 1D flat-screen guard |
| `crossRadius` (R) | 40 | rows around a candidate re-checked in pixels | (i-narrow) band [41,65] | geometric; see reachability proof |
| `RIVAL_GAP_DOWNSCALED` (→E) | 8 | rows a rival must be away to count | refinement jitter | geometric; E = 32 rows |

## Known limitation: the exactness test assumes lossless PNG

`best2d ≤ ε` as "pixel-identical content exists" holds for PNG screenshots. A lossy
re-encode raises the noise floor and could push a genuinely blank overlap into
`no_overlap`. Revisit only on real-device evidence, not pre-emptively.

# Audit: zero-degeneracy of every ratio comparison (Ruling 10.4 / 11.5)

Report-only. Fixes beyond Rulings 10.2 and 11.3 need a ruling.

| comparison | where | degenerates at zero? | guarded |
|---|---|---|---|
| `second < best * minAmbiguityGap` | 2D ambiguity | **yes** — at best=0, `0 < 0` is false, perfect ties never flagged | **fixed** (#2): OR-ed with `second - best ≤ ε` |
| `rival.score < best * projectionMinGap` | 1D ambiguity | **yes**, same shape | guarded by `rival - best ≤ ambiguityEpsilon` |
| `best / median` (`ScanResult.confidence`) | 2D accept gate | **yes** — at median=0 this is inf/NaN | **no**; `median > 1e-6` guard only prevents division by zero, it does not detect a tie |
| `median ≤ ε ⇒ ratio := 1` | cross-validation | intentional | yes, this IS the guard |
| `best.score / spread` (1D `relative`) | 1D profile gate | spread is guarded by `projectionMinSpread` | yes |
| `cross.ratio` reported as `confidence` on 1D accept | 1D result | same shape as `best/median` | yes via the `median ≤ ε` branch |

## Finding on `confidence` (must be read before using it as a trust signal)

`confidence` is ratio-derived everywhere, i.e. `best / median`. It measures **how
much the winner stands out from its neighbours**, not how good the match is. Three
consequences:

1. **`confidence = 0.0000` is the BEST possible value, not a failure** — which is why
   both silent defects (#2, #3) reported it on a wrong acceptance. The field is
   correctly named for what it is (standout), and incorrectly suggestive for what
   people read it as (trust).
2. It is **inherited from truncated evidence**: a flat plateau or a hint-narrowed
   window yields median ≈ best, and before the fixes that produced a *perfect* score.
   Ruling 11.3 now guarantees the set is full-range, so the blindness is removed at
   the source rather than at the reading.
3. **Do not consume it as a trust signal.** The accept/reject verdict already encodes
   every guard; `confidence` is diagnostic output for logs. If a UI ever wants to show
   "how sure", it must use the verdict, not this number.

No fix proposed: making `confidence` absolute would require a new calibrated constant
and it would still not capture ambiguity. Its current role (log diagnostic) is
correct; only its interpretation needed pinning.
