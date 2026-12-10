# LongShot v1.1.0

A correctness release: a seam-gating fix in the editor, plus a substantially
larger and more honest test suite. **214 tests pass, 0 failed** (183 core + 31
app), 3 skipped by design.

## What is fixed

**A crop that removed the overlap can no longer be exported.**
The editor's seam check knew two of the three ways a pair can lose its overlap,
but not the third. When a crop left nothing usable, the matcher reported "a screen
may be missing", the check stayed silent, and the export went ahead with a hole in
it. All three states now block.

The reported "first broken screen" also pointed at the wrong pair. It now names the
pair that actually breaks — the one reading the cropped screen's bottom.

Both fixes are covered by a regression test with a negative control: with the fix
reverted the test fails, which a weaker test fixture did not do.

## Under the hood

- `LongComposer` accepts a per-frame chrome list, and `PostSession` fills it with
  the session measurement. The shape is in place so a future per-frame
  measurement is a one-line change rather than a signature change.
- Matching skips the measured bottom inset per pair, so the compared band is
  bar-free on both sides.
- Test fixtures that existed only to force a dynamic-bar case were removed; the
  synthetic page is smaller and closer to what it models.

## Attempted and deliberately not shipped

**Per-frame bottom-bar detection was built, tested, and pulled before release.**
X's nav bar hides while scrolling, so a frame's bottom inset genuinely varies, and
an edge-density detector was written for it. On a physical device against a real X
post in dark mode, both the nav bar and the reply box survived into the stitched
output: the detector was calibrated on a light, high-contrast fixture, while real
dark-mode UI is near-black with low-contrast icons.

Rather than tune a threshold until the synthetic test passed, the feature is
isolated as `@ExperimentalChromeDetection`, **not wired into the app**, and the
release falls back to the session-consensus measurement that shipped in v1.0.0 and
works. Finishing it needs semantic UI data (an `AccessibilityService` node tree) or
edge detection calibrated on real dark-mode captures — not another threshold.

A bar's flat opening rows and a paragraph's blank gap remain pixel-identical, so
even with better calibration per-frame heights are not a solved problem from pixels
alone. The dynamic-bar case is recorded as a skipped test that documents the
boundary, not a test that pretends to pass.

## Upgrading

Nothing to do. No permissions added, no data format change, still entirely
on-device. The stitched output behaviour is the same as v1.0.0.
