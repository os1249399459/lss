# Changelog

All notable changes to this project are documented here.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [1.1.0] — 2026-12-11

An editor seam fix and a substantially larger test suite. **214 tests pass, 0 fail**
(183 in `core`, 31 in `app`), 3 skipped by design.

### Fixed

- **Editor crop no longer silently ships a broken seam.** `RangeEditor`'s
  `cropBreaksOverlap` checked `RangesLeaveNoOverlap` and `OverlapTooSmall` but not
  `SuspectedMissingScreen`. When a crop leaves no usable overlap the matcher
  reports "a screen may be missing", so the flag stayed false and the export went
  ahead with a hole in it. All three states now block.
- `firstBrokenScreen` now points at the pair that actually breaks first (the one
  reading the cropped screen's bottom) rather than at a later pair that happened
  to classify differently.

### Attempted and deliberately not shipped

- **Per-frame bottom-bar detection was built, tested, and pulled before release.**
  X hides its nav bar while scrolling, so a frame's bottom inset genuinely varies,
  and an edge-density detector (`ChromeDetector.detectPerFrame`) was written for
  it. On a physical device against a real X post in **dark mode**, both the nav bar
  and the reply box survived into the stitched output: the detector had been
  calibrated on a light, high-contrast fixture, while real dark-mode UI is
  near-black with low-contrast icons. The feature is isolated as
  `@ExperimentalChromeDetection`, **not wired into `PostSession`**, and production
  keeps the session-consensus measurement that shipped in v1.0.0 and works.
- A bar's flat opening rows and a paragraph's blank gap are pixel-identical, so
  per-frame heights are not solvable from pixels alone: 12 blank rows flush above
  the reply box read as part of it (92 rows for an 80-row bar), and dithering the
  gap raises its edge energy only to 409 against a threshold of 3349. Finishing
  this needs semantic UI data (an `AccessibilityService` node tree) or thresholds
  calibrated on real dark-mode captures. The dynamic-bar case is recorded as a
  skipped test documenting the boundary, not a test that pretends to pass.

### Infrastructure

- `LongComposer` gained a `List<Chrome>` overload and `PostSession` fills it with
  the session measurement, so a future per-frame measurement is a one-line change
  rather than a signature change.
- APK artifacts are named `LongShot-v<version>-<type>.apk`; CI resolves the exact
  filename from Gradle instead of globbing, and resolves the release-notes file per
  version instead of the hardcoded `RELEASE_NOTES_v1.0.0.md`.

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
