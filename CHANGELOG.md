# Changelog

All notable changes to this project are documented here.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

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
