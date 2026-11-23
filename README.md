# lss — long screenshots on LineageOS

Two approaches live here, one retired and one current.

## Current: `longshot/` — AccessibilityService-based app (recommended)

A MIT-licensed port of [garregusev/android-scroll-capture](https://github.com/garregusev/android-scroll-capture).
It screenshots via `AccessibilityService.takeScreenshot()`, scrolls with a
two-stroke gesture that cancels fling, and stitches by row-luma template matching.
**No SystemUI tiles, no `contentArea` from a remote app** — which is why it cannot
reproduce the duplicate-tile corruption seen with AOSP/LineageOS scroll capture.

Trade: no Power+Volume screenshot key integration; triggered from the app only.

## Retired: `lss-xposed/` — hooks on SystemUI scroll capture

Diagnosed as a dead end: the duplicate rows in real captures (20–25% of each
image, period exactly equal to tile height) came from SystemUI tile placement,
not from the matching thresholds. Hooks that raise `getMaxTiles()` /
`allowLongScreenshots()` cannot fix that. Kept for the analysis in
[PATCHES.md](lss-xposed/PATCHES.md), do not use as a solution.

## Why not another ROM's algorithm

AOSP/Pixel "Capture more" *is* this same SystemUI code (byte-identical
`ImageTileSet.java`, same `TILES_PER_PAGE = 2`). MIUI/ColorOS/OnePlus long
screenshots are closed-source system APKs — no algorithm to obtain legally.
The MIT project is the only verified, reusable implementation found.

## Verification already done

- Two failed real screenshots: duplicate period 871/845 px = viewport/2 exactly
  (ratio 1.000/0.999), duplicated rows 24.7%/19.6%. Root cause localized to tile
  placement, not correlation.
- Python reference (`tools/stitchsim/`) passed 5/5 acceptance cases; it also
  demonstrated that correlation alone accepts non-overlapping frames (peak
  0.864) — both a MAE gate and an ambiguity gate are required.
- Old CI run 45084412408 proved the LSPosed module builds and is correctly
  `compileOnly`; new CI pipeline `build-longshot.yml` builds the replacement app.

## Layout

```
longshot/          current: long screenshot app (MIT-derived)
lss-xposed/        retired: LSPosed hooks + source-patch analysis
tools/stitchsim/   Python harness used to diagnose the correlation failure mode
.github/workflows/ CI for both modules
```
