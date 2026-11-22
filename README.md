# lss — LineageOS scroll capture fixes

Fixes for the "Capture more" long-screenshot feature in LineageOS 23.2 SystemUI
(Xiaomi Redmi K30S Ultra / apollon, Android 16), plus a validated 1D stitcher for
cases where the app never registers `ScrollCaptureCallback`.

Work here was developed against `LineageOS/android_frameworks_base`, branch
`lineage-23.2`. No upstream Stitch code is included; the original checkout was
removed, only the analysis and the new module remain.

## Layout

```
lss-xposed/        LSPosed module — raises the two hard limits (no rebuild needed)
  PATCHES.md       the three source patches hooks cannot cover, with exact diffs
  README.md        build / install / verify
tools/stitchsim/   Python reference implementation + selftest for the stitcher math
.github/workflows/ CI that builds the module and runs the stitcher selftest
```

## The short version

| problem | fix | needs rebuild? |
|---|---|---|
| long screenshots stop after 3 screens | `settings put secure screenshot.scroll_max_pages 20` | no |
| feature hidden on low-RAM devices | hook `allowLongScreenshots()` | no |
| only 30 tiles before it gives up | hook `getMaxTiles()` | no |
| 2 tiles per screen → many round-trips | patch `TILES_PER_PAGE` | yes |
| no per-tile timeout → stale frames | patch `requestTile()` | yes |
| discards the whole upward pass on a boundary | patch `onCaptureResult()` | yes |
| no long screenshot in Canvas/Flutter/game apps | inject-swipe fallback | yes |

The first three are installable today with `lss-xposed`. Details in
[`lss-xposed/PATCHES.md`](lss-xposed/PATCHES.md).

## Quick start

```bash
# 1. page cap (no code change)
adb shell settings put secure screenshot.scroll_max_pages 20

# 2. build the module (GitHub Actions: Actions -> build-lss-xposed -> Run workflow)
cd lss-xposed && gradle assembleDebug

# 3. install, enable in LSPosed, scope = System UI, then confirm
adb logcat -s LSS        # expect: getMaxTiles -> 120
```

## Stitcher math

`tools/stitchsim/` is the ground-truth harness for `FrameStitcher.java`. Selftest:

```bash
cd tools/stitchsim
python3 -m pip install numpy pillow
python3 stitchcheck.py --selftest     # 5/5
```

Two acceptance gates are required, not one: on synthetic frames with **no** real
overlap the correlation peak still reaches 0.864, so correlation alone produces
confident garbage. A pixel-level MAE inside the claimed overlap is the
discriminator (22.09 vs 0.00 for a true match). See
[`tools/stitchsim/README.md`](tools/stitchsim/README.md).

## Status

- `lss-xposed` **builds green on CI** (run 45084412408, all steps passed) and the
  artifact is a real 18 KB APK: `classes2.dex` contains `Config`,
  `FrameStitcher`, `LssModule`; the Xposed API classes are referenced but **not
  bundled** (`compileOnly` worked), which is what LSPosed requires.
- Not yet tested on a device: no `adb logcat -s LSS` confirmation of the hooks
  firing, and `FrameStitcher` has never been run against real frames.
- `FrameStitcher` is validated against synthetic ground truth (mean abs error 0.0
  over a 7-frame 1080×9600 stitch), but is **not yet wired into SystemUI**; that
  is a source patch, not a hook.
