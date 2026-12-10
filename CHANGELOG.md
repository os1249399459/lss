# Changelog

All notable changes to this project are documented here.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.1.0] — 2026-12-11

Per-frame chrome measurement, an edge-density bar detector, and the editor seam
fix. **214 tests pass, 0 fail** (183 in `core`, 31 in `app`), 3 skipped by design.

### Core — per-frame chrome

- **`ChromeDetector.detectPerFrame()`** returns one `Chrome` per frame instead of a
  session-wide consensus, because the X global nav bar hides while scrolling: one
  capture may carry reply box + nav, the next the reply box alone. A single value
  is wrong by construction — it over-crops the short frame or under-crops the tall
  one, and an under-crop duplicates the bar into every seam.
- **Edge-density bar detection.** Bar rows are found by summing horizontal luma
  gradients per row in addition to the pinned-row difference. The nav bar appears
  in only one frame, so it is not "pinned" and the old signal could not see it at
  all; its icons and separator rules do carry edge energy, while a paragraph blank
  carries none. The bar's top is the highest structured row in the static run, so
  adjacent page paper is not absorbed.
- **`LongComposer` gained a `List<Chrome>` overload.** First frame keeps its top
  and cuts its own bottom; middle frames cut their own top and bottom; the last
  frame of an untruncated run keeps its bottom. `PostSession` threads the list and
  matches on the *narrower* of each pair's bottoms, so the band being compared is
  bar-free on both sides.
- **Consensus fallback.** When the edge pass finds no bar but the pinned pass
  does, `PostSession` adopts the consensus value — a plain, structureless reply
  box is exactly that case.

### Fixed

- **Editor crop no longer silently ships a broken seam.** `RangeEditor`'s
  `cropBreaksOverlap` checked `RangesLeaveNoOverlap` and `OverlapTooSmall` but not
  `SuspectedMissingScreen`. When a crop leaves no usable overlap the matcher
  reports "a screen may be missing", so the flag stayed false and the export went
  ahead with a hole in it. All three states now block.
- `firstBrokenScreen` now points at the pair that actually breaks first (the one
  reading the cropped screen's bottom) rather than at a later pair that happened
  to classify differently.

### Known limitation — documented, not papered over

- **Dynamic nav-bar height cannot be measured from pixels.** A bar's flat opening
  rows and a paragraph's blank gap are pixel-identical: measured, 12 blank rows
  flush above the reply box were absorbed into it (92 rows reported where the bar
  was 80). Dither does not separate them either — the gap's edge energy lands at
  409 against a bar-interior threshold of 3349. `detectPerFrame` is therefore
  marked **`@ExperimentalChromeDetection`**, the dynamic case is recorded as an
  `@Ignore`d test rather than a faked pass, and the fix is deferred to semantic UI
  data (an `AccessibilityService` node tree). No further thresholds were added.

### Engineering

- **214 passing tests** (183 `core` + 31 `app`), 3 skipped, gating every CI run.
- **Negative controls on the new tests.** The edit-blocking regression test asserts
  that its fixture produces *only* `SuspectedMissingScreen`; with the fix reverted
  it fails, which a weaker fixture did not do.
- Fixture complexity added solely to force the dynamic-bar case was removed; one
  realism fix was kept (bar structure on every row, amplitude below text level).

[1.1.0]: https://github.com/os1249399459/lss/releases/tag/v1.1.0
## [1.0.0] — 2026-11-29

First production release. Stitches 2–5 consecutive screenshots of a single
X/Twitter post detail page into one long image, entirely on-device.

### Core — the matching engine (`longshot/core`, pure Kotlin)

- **2D/1D fallback matcher.** Per-row MAE over downsampled frames is the primary
  strategy; a row-variance profile comparison is the fallback when pixel matching
  cannot decide. Row-gradient NCC was measured and rejected — on real post pages
  its strongest peak was 0.63 at the wrong offset.
- **OOM protection.** Image headers are read with `inJustDecodeBounds` first, then
  one power-of-two sample factor is chosen for the *whole* session from a pixel
  budget. Power of two because `BitmapFactory` silently rounds anything else;
  session-wide because the stitcher is width-locked and per-image factors would
  give frames different widths.
- **Chrome detection and restoration.** Pinned UI (status bar, header, reply box)
  is detected by measuring rows that do not move, excluded before matching so it
  cannot outvote the real alignment, then restored in the output so the finished
  image looks like the screen it came from.
- **Duplicate and missing-seam blocking.** Byte-identical frames are refused as
  duplicates; a pair with no trustworthy overlap is refused rather than guessed
  at. A cropped bad match looks plausible and has a hole in it — a flagged,
  kept-whole screen is visibly wrong and fixable.
- **Identity gate.** Agreement is measured on ink only, so two blank regions can
  never score as a perfect match.
- **Truncation is burned into pixels**, not merely logged, so a capped result
  cannot be mistaken for the whole post after it is saved or re-shared.

### UI — Compose (`longshot/app`)

- **Native photo picker** via AndroidX `PickMultipleVisualMedia(5)`. The 2–5
  range is enforced by the picker itself, so a session cannot start in a state
  that is already unusable.
- **Strict chronological ordering.** Picks are sorted oldest-to-newest before the
  5-screen cap is applied, so selecting 3, 1, 2 renders as 1, 2, 3. Sorting
  happens *before* truncation; capping first would keep whichever five the user
  tapped first.
- **Export preview with 1–8× zoom.** Export goes through a full-screen check
  first, never straight to the system save dialog: a wrong seam saved to the
  gallery is not undoable.
- **Actionable error dialogs.** Each failure names its cause *and* its fix, and
  offers a "Reselect screenshots" action that clears the dead session and returns
  to the picker.
- **i18n** — full English and Simplified Chinese resources, kept in lockstep by a
  test that fails the build on a missing key or a placeholder mismatch.

### Engineering

- **186 passing unit tests** — 169 in `core`, 17 in `app` — gating every CI run.
- **Strict CI gating.** The pipeline runs `assembleDebug` with core *and* app unit
  tests hooked onto it, so a green build means the algorithm and the strings
  passed, not merely that the code compiled.
- **Zero permissions.** The app requests no storage, no notification and no
  network permission; it cannot upload even by accident.

### Fixed

- Chrome detection computed a top-bar run but never used it, leaving the status
  bar inside the matched content on real captures.
- A seam dialog that named the cause but offered no remedy, leaving the user in a
  loop.
- Frame timestamps were read from a non-existent cursor column, so chronological
  ordering silently fell back to file names.

[1.0.0]: https://github.com/os1249399459/lss/releases/tag/v1.0.0
