# LongShot v1.1.0

Per-frame chrome measurement, and a fix for an editor bug that could export a
broken seam. **214 tests pass, 0 fail** (183 core + 31 app), 3 skipped by design.

## What changed

**The nav bar is measured per frame, not once per session.**
X's global bottom bar hides while you scroll, so one screenshot can carry the
reply box plus the nav bar while the next carries the reply box alone. Measuring
one height for the whole session is wrong by construction: it over-crops the
short frame or under-crops the tall one, and an under-crop copies the bar into
every seam. Each frame is now measured on its own.

**The bottom bar is found by its structure, not just by "it did not move".**
Bar rows carry horizontal edge energy — icons, separator rules, a counter — while
a blank paragraph does not. Adding that signal catches the nav bar, which appears
in only one frame and is therefore invisible to a "rows identical between frames"
test.

**Fixed: a crop that removed the overlap could still export.**
The editor's seam check knew about two of the three ways a pair can lose its
overlap but not the third. When a crop left nothing usable, the matcher reported
"a screen may be missing", the check stayed quiet, and the export went ahead with
a hole in it. All three states now block.

The reported "first broken screen" was also pointing at the wrong pair; it now
names the pair that actually breaks — the one reading the cropped screen.

## Known limitation, stated plainly

**Dynamic bar height cannot be measured reliably from pixels alone.** A bar's flat
opening rows and a paragraph's blank gap are pixel-identical. Measured case: 12
blank rows directly above the reply box were absorbed into it, reporting 92 rows
where the bar was 80. Adding dither does not separate them either — the gap's edge
energy lands at 409 against a bar-interior threshold of 3349.

So `detectPerFrame` ships as `@ExperimentalChromeDetection`, the dynamic case is
kept as a skipped test that documents the boundary rather than a test that pretends
to pass, and the real fix is deferred to semantic UI data (an
`AccessibilityService` node tree that says which region is UI). No threshold was
tuned to hide the gap.

## Under the hood

- `LongComposer` accepts a `List<Chrome>`; the first frame keeps its top and cuts
  its own bottom, middle frames cut both, and the last frame of an untruncated run
  keeps its bottom.
- Matching skips the *narrower* of each pair's bottoms, so the compared band is
  bar-free on both sides instead of cutting content from the frame with the shorter
  bar.
- When edge detection finds no bar but the pinned test does, the app falls back to
  that measurement — a plain reply box with no icons is exactly that case.
- Test fixtures that existed only to force the dynamic-bar case were removed. The
  new regression test is guarded by a negative control: with the fix reverted it
  fails, and the weaker fixture it replaced did not.

## Upgrading

Nothing to do. No permissions were added, no data format changed, and the app still
runs entirely on-device.
