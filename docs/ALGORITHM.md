# LongShot — Matching Algorithm & Heuristics

Describes the **current** implementation. Everything below is verified against the
source at `e8809e3` (v1.1.0).

Path root: `longshot/core/src/main/kotlin/dev/longshot/core/` — referred to below
as `core/`. Tuning values live in `core/CoreConfig.kt` unless the text names a
local constant.

---

## 1. Pipeline Overview

| Stage | Type | Where |
|---|---|---|
| Decoded screenshot → grayscale | `Frame` (one byte per pixel, row-major) | `core/Frame.kt`: `Frame.fromArgb` (BT.601, integer) |
| Per-screen crop | `KeepRange(top, bottom)` | `core/KeepRange.kt` |
| Bottom pinned chrome | `Chrome(top, bottom)` | `core/ChromeDetector.kt`: `detect()` |
| Pair alignment | `Match(accepted, shift, overlap, mae, medianMae, confidence, reason, ambiguous, strategy)` | `core/OverlapMatcher.kt`: `match(prev, next, skipTop, skipBottom, hint)` |
| Pair classification | `PairStatus` (7 values) | `core/TolerantStitcher.kt`: `pair(...)` |
| Composition | `Stitched(width, height, data, rowsPerFrame, notes, contentRows, truncated)` | `core/TolerantStitcher.kt`: `stitch(...)`, or `core/LongComposer.kt`: `compose(...)` |

Two consumers exist in `:core`, both using `OverlapMatcher`:

- **Production (editor path)**: `RangeEditor` → `TolerantStitcher` → `OverlapMatcher`. `TolerantStitcher.pair` classifies every adjacent pair on its own terms (variable shift per pair).
- **Unattended API**: `PostSession.stitch(shots, ...)` → `ChromeDetector.detect` → `OverlapMatcher` per pair → `LongComposer.compose`. `PostSession` is covered by core tests; the app currently calls `RangeEditor`, not `PostSession.stitch` (only `PostSession.MAX_SCREENS`).

All lengths are **rows** unless stated otherwise. All frames in one stitch are first normalised to the first frame's width (`TolerantStitcher.scaleToWidth`, nearest-neighbour on the width axis only).

---

## 2. 2D Matching (primary)

Source: `core/OverlapMatcher.kt` — `match`, `matchPrimary2D`, `refineCandidates`, `refineAt`, `crossValidate`; helpers in `core/MatchSignals.kt` and `core/ShiftScanner.kt`.

**Inputs after crop.** `a = prev.crop(skipTop, skipBottom)`, `b = next.crop(skipTop, skipBottom)`; `h = min(a.height, b.height)`; `oMin = cfg.overlapMin(h) = max(96, round(h * 0.08))`.

### 2.1 Early rejects (before any scan)

| Condition | `Match.reason` |
|---|---|
| `h <= oMin + 16` (`MIN_ROWS_SLACK`) | `chrome_covers_frame` |
| Mean \|luma diff\| over 4×4 stride `< cfg.identicalMae` (1.5) | `frames_identical` |
| `MatchSignals.edgeEnergy(a)` or `(b)` `< cfg.lowTextureEdge` (2.0) | `low_texture_unreliable` |

### 2.2 Coarse scan

- Downsample both frames by `cfg.downscale = 4` with **box average** (`MatchSignals.downsample`), not point sampling — averaging suppresses dither noise in the MAE landscape.
- Range: `SearchRange.of(frameRows = hd, overlapFloor = max(4, oMin / 4), hint = 0, ...)`. **The gesture hint is deliberately not passed here** — a narrowed range truncates the evidence set and an ambiguous alignment then looks unique.
- `ShiftScanner.scan(range, step = 1, rivalGap = 8)` scores each candidate shift `s` with `MatchSignals.mae(ad, s, bd, 0, hd - s, subsample = 1)` (mean absolute luma difference between `a[s:]` and `b[:-s]`).
- `ScanResult` keeps `best` (min score), `median` (wrong-shift baseline), and `rival` (best candidate at least `rivalGap` rows away — computed in a **second pass** so the runner-up is not compared against a provisional best).

### 2.3 Full-resolution refinement

- `scan.topDistinct(3, gap = 2·d)` picks up to `MAX_REFINED_CANDIDATES = 3` coarse valleys.
- Each is re-scored at full resolution over `[centre − d, centre + d]` with `subsample = 2`; `h − s` must be `>= oMin`.
- Reason: the coarse grid is quantised to multiples of 4, so a true shift of 806 lands on 804 and scores ~5 instead of ~0.01; comparing that quantisation floor with a genuine repeat 900 rows away would make every real pair look ambiguous.

### 2.4 Ambiguity & confidence gates

| Gate | Rule | Meaning |
|---|---|---|
| Confidence | `scan.confidence = best.score / median <= cfg.maxConfidenceRatio` (0.55) | winner must be special vs. a wrong shift |
| Ambiguity | `second != null && (second.score < best.score * cfg.minAmbiguityGap (1.25) || second.score - best.score <= ambiguityEpsilon (0.02))` | a far-away position scores about as well; the epsilon form covers ties at 0 |
| Upper-bound | `hint <= 0 && best.shift >= coarse.hi · d − d` | winner sits at the budget's top edge → true shift is probably past the legal range |

Any gate failing returns the 2D path with a null match and a reason string (`weak_match`, `ambiguous`, `shift_exceeds_overlap_budget`, `no_candidate_shift`), and the 1D fallback runs.

### 2.5 Local cross-validation (`crossValidate`, Ruling 10.2 / 6)

A global ratio can be blind to a narrow plateau inside the exclusion zone, so the accepted 2D shift is re-checked in a local window of `crossRadius = 40` rows around it (`s ∈ [best − 40, best + 40]`, using `mae(..., subsample = 2)`, only shifts keeping `>= oMin` rows):

| Local outcome | Condition | Verdict |
|---|---|---|
| Prominent peak and pixel-similar | `ratio = best/median < 0.55` **and** `best <= cfg.maxMae` (6.0) | `Accepted` |
| Prominent but not similar | `ratio < 0.55`, `best > 6.0` | `NoContent` (reject: `no pixel-similar content in local window`) |
| No prominent peak but exact | `best <= ambiguityEpsilon` (0.02) | `Ambiguous` (reject: `cross-ambiguous …`) |
| Otherwise | — | `NoContent` |

`Accepted` → `Match(accepted=true, shift=best.shift, overlap=h−shift, strategy=Primary2D, ambiguous=false, reason="accepted")`.

---

## 3. 1D Fallback (row-variance profile)

Source: `core/OverlapMatcher.kt` — `matchFallback1D`, `crossValidateProfile`, `reject1D`; `core/MatchSignals.kt` — `rowVarianceProfile`, `normaliseToUnitMean`, `profileStd`, `profileMad`.

Runs only when the 2D path returned no match.

### 3.1 Profile construction

- Horizontal variance of each row over the **central 70%** of the width (`centerMargin = 0.15`; the outer 15% each side is dropped because it holds the app's own chrome, identical on every screen, which dilutes the signal). Sampling stride 2 in x.
- `variance(x)` is `E[x²] − E[x]²` per row; negative values clamped to 0.
- Normalised to **unit mean** (`normaliseToUnitMean`): two renders of the same content differ in variance scale, and an unnormalised MAD would favour whichever shift has a closer overall scale.
- If either profile is null (width too small: central band `< 8` px), the fallback returns null.

### 3.2 Search and gates

- Search floor is stricter than 2D: `floor = oMin + min(FALLBACK_MARGIN_MAX (48), oMin / 4)`; range `SearchRange.of(h, floor, 0, ...)`, `step = 1`, `rivalGap = 8`. Score is `MatchSignals.profileMad(pa, pb, s, h − s)` (mean absolute difference of the two normalised profiles over the overlapping rows).
- Flat-profile guard: `profileStd(pa) < projectionMinSpread (0.05)` → reject `flat profile std=…` (a flat screen matches every shift equally well).
- Rival ambiguity: `rival.score < best.score * projectionMinGap (1.12)` **or** `rival.score − best.score <= ambiguityEpsilon (0.02)` → reject `ambiguous mad=… rival=…`.
- Relative MAD: `best.score / profileStd(pa) > projectionMaxRelativeMad (0.35)` → reject `mad=… rel=…`.
- Local prominence (`crossValidateProfile`): scores every shift in `[best − 40, best + 40]`; if the window median `<= 0.02` accept; else require `best.score / median < cfg.maxConfidenceRatio (0.55)`, otherwise reject `no prominent 1D peak (flat profile landscape)`.
- ±1 row refinement on the profile around the winner; if the refined shift leaves fewer than `floor` rows → reject `overlap … < … rows`.
- **Identity adjudication** (§5): `IdentityScore.at(a, b, refined)`; if defined, require `g1 <= 0.30 && g2 >= 0.60`, else reject with `no_overlap(1D content does not coincide …)` (`noContent = true`).

### 3.3 Why it exists, and why it is corroborated in its own metric

- A mostly-photographic screen has little row-level pixel structure, but its rows still differ in how busy they are — the variance profile survives what MAE cannot.
- A *profile-only* match can be coincidental: two unrelated text pages share a line RHYTHM (measured: accepted at rel 0.23, row-mean correlation 0.883, pixel MAE 3.35). Hence the identity gate.
- Corroborating a 1D decision by pixel MAE would be the wrong metric: on real drifted pairs the pixel MAE at the TRUE shift is ~26, so only a same-metric prominence check is used (`crossValidateProfile`), while pixel-space checks are reserved for the 2D path.

---

## 4. Verdict States

### 4.1 Matcher-level (`Match`)

| Field | Meaning |
|---|---|
| `accepted` | the winning shift passed the gates of its strategy |
| `ambiguous` | a rival shift was indistinguishable (field is informational; 2D rejects on it, 1D encodes it in `reason`) |
| `reliable` | `accepted && !ambiguous` |
| `shift`, `overlap` | rows the content moved, and `h − shift` (only valid when accepted) |
| `reason` | contract-ish string; the UI distinguishes cases by prefix |

### 4.2 Pair classification (`TolerantStitcher.pair`, `PairStatus`)

Evaluated in this order (first match wins):

| # | Condition | `PairStatus` |
|---|---|---|
| 0 | cropped height `< 8` on either side | `RangesLeaveNoOverlap` |
| 0b | `isDuplicate` (4×4 stride mean diff `< 1.5`) | `DuplicateFrame` |
| 1 | `match.accepted && match.reliable && match.overlap ∈ [oMin, oMax]` (and the match didn't return `frames_identical`) | `Ok` |
| 2 | `match.reason == "frames_identical"` | `DuplicateFrame` |
| 3 | `match.reason == "low_texture_unreliable"` | `LowTexture` |
| 4 | `probe.bestRows >= 1 && probe.bestMae <= cfg.maxMae` | `OverlapTooSmall` |
| 5 | `match.accepted && !match.reliable && probe.bestMae <= cfg.maxMae` | `Unreliable` |
| 6 | `probe.bestMae > cfg.maxMae` | `SuspectedMissingScreen` |
| 7 | else | `Unreliable` |

Notes:

- `oMax = (h × 0.98).toInt()` (`overlapMaxFraction` in `TolerantStitcher`).
- `probeSharedRows(a, b, oMin)` is the evidence the classifier really uses on a rejected match: scan `s` from `h−8` down to 1, stride 2 rows / 4 columns; the **deepest** shift whose MAE `<= cfg.maxMae` wins and the scan stops; otherwise the minimum MAE seen. `Match.shift`/`Match.overlap` are meaningless on a rejection (they hold search bounds), which is why classification is done from the probe.
- `TolerantStitcher.stitch` requires `frames.size >= 2` (`"Need at least 2 frames to stitch"`) and `ranges.size == frames.size`.
- `PairResult.contributes == (status == Ok && newRows > 0)`. (`core/ContractKeys.kt` holds the canonical vocabulary and image limits; it is not mapped onto `PairStatus` in the shipping path.)

### 4.3 Session flags and truncation

`StitchFlags.of(statuses, truncated)` (`core/KeepRange.kt`) builds one boolean per non-Ok status (`unreliable`, `overlapTooSmall`, `suspectedMissingScreen`, `duplicateFrame`, `lowTexture`, `rangesLeaveNoOverlap`) plus `truncated`; `activeKeys()` returns stable snake_case keys.

`TolerantStitcher.stitch` computes `truncated = used.size < frames.size || forceTruncated || (used.size == maxScreens && statuses.isNotEmpty() && statuses.all { it == Ok })`. `LongComposer.compose` computes `truncated = frames.size > maxScreens || (frames.size == maxScreens && contentContinues) || forceMarker`.

Composition rules in `TolerantStitcher.compose`:
- first screen: whole keep range;
- `Ok` middle screen: contributes exactly its new bottom rows (`p.newRows`, capped at the kept height);
- `DuplicateFrame`: contributes 0 rows;
- every other status: emits a `Separator.bar` (`Separator.HEIGHT = 24`) then the screen **whole** — never cropped on an untrusted match.

---

## 5. Identity Gate

Source: `core/IdentityScore.kt`, background in `core/AlignmentProposer.kt` (`backgroundOf`, `INK_DELTA = 12`, `BLOCK = 8`).

Purpose: decide whether two frames show the **same content** at a proposed alignment, independently of how well a profile matches. Used only at the 1D exit (`OverlapMatcher.matchFallback1D`), where `g1 <= 0.30 && g2 >= 0.60` is required.

Domain rules (both statistics share them):

- Background of a frame = the modal luma value (histogram mode, `AlignmentProposer.backgroundOf`).
- A pixel is **ink** when `|luma − background| > 12`.
- The comparison domain is the **union** of ink in either image; blank–blank blocks/columns are skipped so a blank region can never score a vacuous perfect match.
- If no occupied blocks/columns exist, the scores are undefined (`defined == false`, `NaN` values) and the gate is skipped.

| Statistic | Granularity | Definition |
|---|---|---|
| `G2` | 8×8 blocks (`BLOCK_SIZE = 8`) | fraction of **occupied-union blocks** whose ink mask agrees (a block agrees iff every pixel has the same ink boolean in both frames) |
| `G1` | 64 column bins (`COLUMNS = 64`) per row | mean over rows-with-ink of the Hamming fraction over occupied columns; a bin is "inked" when at least half its pixels are ink |

Measured separation the bounds sit in: exact match `G1 = 0.0000, G2 = 1.0000`; unrelated content `G1 ≈ 0.78–0.83, G2 ≈ 0.000–0.003`; same content with 4 px drift `G1 = 0.5094, G2 = 0.0347` (deliberately refused).

---

## 6. Chrome Handling — and the Honest Boundary

Source: `core/ChromeDetector.kt` (`Chrome`, `detect`), `core/RangeEditor.kt` (`seed`, `setTopCrop`, `setBottomCrop`), `core/PostSession.kt`.

### 6.1 What `detect()` measures (consensus)

- Only the **bottom** is measured from pixels. The top inset is **declared** by the caller from window insets (`declaredTop`; on device, `StitchActivity.statusBarHeightPx()`), because a status bar contains a ticking clock and header icons, so "rows unchanged between frames" cannot find it.
- For each adjacent pair (at most the first two: `i in 1 until min(frames.size, 3)`): per-row mean absolute difference; `median = median(diff)`; `thr = median * pinnedRelativeThreshold (0.35)`; the bottom run is the number of trailing rows with `diff < thr`, capped at `height * chromeMaxFraction (0.25)`, and confirmed by `confirmRun` (at least half of the run's rows must have `diff <= thr * 2`).
- Cross-pair consensus: keep non-zero pair measurements `seen`; if `max(seen) > min(seen) * 3/2` the bars genuinely differed → take the **max**; otherwise take the **min** (noise-level spread on a constant bar; a raw max would over-crop, measured `[120, 131]`).
- If the agreed run is `< MIN_BAR_ROWS (40)` the result is **0**. A **zero means "not measured"**, never "there is no bar".
- `Chrome` also carries `distinctBottoms`, `maxBottom`, `minBottom` and derives `unevenBottom`; `Chrome.NONE = Chrome(0, 0)`.
- `detect()` requires `frames.size >= 2`, else returns `Chrome.NONE`.

### 6.2 The known physical limitation (why an automatic answer is not attempted)

- The X **floating composer** (reply box) is pinned to the **screen** bottom, not to the page. Between two captures it is redrawn (typing cursor, counter, icons), so "identical rows" fails, and when its content differs per frame `detect()` returns **0** (measured on a real device pair: `runs_bottom = [0]`).
- **Per-frame detection via horizontal edge density** (a `detectPerFrame` API) was implemented, tested, and then **removed** — it is not present in the codebase. It was calibrated on a light, high-contrast synthetic fixture; on a real dark-mode capture (near-black bar, low-contrast icons) the bottom bar and reply box survived into the output.
- A flat synthetic claim ("a floating bar is flat") was tested and falsified: replacing the composer band with noise or a solid fill changed nothing; the true signal was that the floating UI lands at **different overlap positions** in the two frames. No threshold was tuned to hide this.
- Only comments referring to the removed experiment remain (in `PostSession.kt`, `ChromeDetector.kt`, `SyntheticPage.kt`). There is no `detectPerFrame`, no `@ExperimentalChromeDetection`, and no `@Ignore` in the tree.

**Consequence: the engine refuses to guess.** `bottom = 0` leaves the chrome in the image, and the product UX (below) hands control back to the user. A wrong crop silently deletes real content; a missing crop costs a manual step.

### 6.3 Product crop UX (the final fallback)

Exposed through `RangeEditor`:

| API | Behaviour |
|---|---|
| `topCrop` / `setTopCrop(rows)` | sets the TOP crop of the **first live frame only**; clamped to `0 .. height − bottom − 1`. Other frames keep their seeded `top` (initially the declared top inset from `seed(topInset)`; `seed` writes `top = declaredTop`, `bottom = chrome.bottom` to every frame whose range is still `KeepRange.FULL`). |
| `bottomCrop` / `setBottomCrop(rows)` | sets the BOTTOM crop on **every live frame** (one value). Clamped against the worst frame: `min(height − top − 1)`. |
| `cropBreaksOverlap` (`EditResult`) | true when any pair is `RangesLeaveNoOverlap`, `OverlapTooSmall`, or `SuspectedMissingScreen`. |
| `bottomUnmeasured` (`EditResult`) | `chrome.bottom == 0 && liveFrames.size >= 2` → advisory UI hint. |
| `restoreChromeInOutput` | when true, `recompute` calls `restoreChrome` to re-attach the first frame's `top` rows and the last frame's `bottom` rows after stitching (these were excluded from matching); default `false`. |

Why one bottom value for all frames: the floating composer is redrawn at the same screen rows on every capture, so cropping only the last frame left the middle frames' UI in the output (measured: 8 composer hairline rows on a 3-frame case with `consensus = 0`; propagating the value removed them all).

---

## 7. OOM / Downsampling

Source: `core/DecodeBudget.kt`; app usage in `longshot/app/src/main/kotlin/dev/longshot/ui/StitchActivity.kt` (`stitchPicked`, `readMeta`, `decodeSampled`).

- Budget is expressed in **pixels**, not bytes: `MAX_TOTAL_PIXELS = 30_000_000` (≈ 120 MB as ARGB_8888), and `MAX_OUTPUT_WIDTH = 1080`.
- `DecodeBudget.plan(sizes)` takes `Size(width, height)` per picked image from **headers only** (`inJustDecodeBounds` in `readMeta`), then:
  - start `sample = 1`; while `total / sample² > budget` or `widest / sample > 1080`, double `sample`; stop when both fit or `sample >= 16`;
  - **one** sample factor for the whole session (the stitcher is width-locked; per-image factors would produce different frame widths);
  - `sample` is always a power of two because `BitmapFactory` silently rounds other values down;
  - `reason` is `"as-is"`, `"budget"` or `"width"`; `Plan.estimatedPixels = total / sample²`.
- `StitchActivity.decodeSampled` decodes with `inSampleSize = plan.sampleSize`, `ARGB_8888`; on `OutOfMemoryError` logs `decode_oom` and drops the image. `Frame.fromArgb` converts with integer BT.601 (`77/151/28 >> 8`).
- `LongComposer`/`TolerantStitcher` cap the canvas at `cfg.maxOutputHeight = 32_000` rows and truncate a chunk when the height cap is reached ("height cap" note).

---

## 8. Truncation Marker (pixel burn-in)

Source: `core/TruncationMarker.kt` (`HEIGHT = 96`, `paint(width, contentRows, text)`), applied in `core/LongComposer.kt` (`compose`, both overloads) and `core/TolerantStitcher.kt` (`compose`).

- The marker is part of the image bytes, not UI state or a toast, so it survives saving and re-opening.
- Geometry: a white bar of exactly `HEIGHT = 96` rows appended below `contentRows`; `Stitched.height = contentRows + 96` when truncated, else `contentRows`; `Stitched.contentRows` excludes the bar.
- Content: a built-in 5×7 bitmap font (A–Z, 0–9, space; one `IntArray` of 5 column bytes per glyph) drawn black. Glyph scale starts at 10 and shrinks while `text.length * 6 * scale − scale > width * 0.9`, so the text fits in 90% of the width and is centred horizontally; vertically centred in the 96-row bar.
- A 3-row black rule along the bar's top edge separates it from page content.
- Text defaults: `"TRUNCATED AT 5 SCREENS"` (LongComposer / PostSession), `"TRUNCATED AT $maxScreens SCREENS"` (TolerantStitcher). No font resources, no Android types.
