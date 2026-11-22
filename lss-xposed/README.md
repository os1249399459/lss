# lss-xposed — LSPosed module for LineageOS scroll capture

Raises the two hard limits that make "Capture more" behave badly on LineageOS 23.2.
Both are compile-time constants in SystemUI, so this module hooks the *methods* that
return them rather than editing fields (javac inlines `static final int`).

| what | SystemUI default | after module |
|---|---|---|
| `ScrollCaptureExecutor.allowLongScreenshots()` | `!isLowRamDevice` | always `true` |
| `ScrollCaptureClient$SessionWrapper.getMaxTiles()` | 30 | 120 |

Not covered by hooks, needs a source patch — see [PATCHES.md](PATCHES.md):
`TILES_PER_PAGE` (inlined into constructor arithmetic), per-tile timeout, the
discard-on-direction-flip behaviour, and the inject-swipe fallback.

## Build

### On GitHub Actions (no local SDK needed, recommended)

The workflow lives at [`.github/workflows/build-lss-xposed.yml`](../.github/workflows/build-lss-xposed.yml).
Push the repo, then: **Actions → build-lss-xposed → Run workflow →** open the finished
run and download the `lss-xposed-debug` artifact. It runs the stitcher selftest first,
so a broken `FrameStitcher` fails the build before the APK is produced.

Why it works without a wrapper: the workflow uses `gradle/actions/setup-gradle@v3`,
which installs Gradle 8.7 itself, so `lss-xposed/` needs no `gradlew` and no wrapper
JAR checked in. The stitcher Python test is a separate step because `gradle` cannot
run it.

If the job fails at dependency resolution on
`de.robv.android.xposed:api:82`, the `api.xposed.info` Maven repo is down (it is a
single hobby server); retry later rather than editing the coordinates.

**Confirmed green** on run 45084412408: all steps passed, artifact is 18 605 bytes.
`classes2.dex` holds `Config`, `FrameStitcher`, `LssModule`; `de/robv/android/xposed/*`
appears only as referenced class names, never as definitions — i.e. `compileOnly`
behaved correctly and LSPosed will not hit a duplicate-class error.

One trap already paid for: do **not** add `android-actions/setup-android@v3`. It runs
`sdkmanager tools`, a package that has been removed from the SDK repository, so the
job dies inside the action before compiling anything (run 45084298709). The workflow
now locates the runner's own `sdkmanager` and installs just platform 34 + build-tools.

### Locally

```bash
cd lss-xposed
gradle assembleDebug      # requires Gradle 8.x + JDK 17 + Android SDK 34
```

The Xposed API is `compileOnly` from `https://api.xposed.info/`; it must never be
bundled or SystemUI's classloader will reject the duplicate `de.robv.android.xposed`
classes.

## Install

1. LSPosed → Modules → install the APK.
2. Enable it, then tick **System UI** in its scope (the manifest already declares
   `com.android.systemui` in `xposed_scope`, so this should be preselected).
3. Reboot, or `adb shell su -c 'killall com.android.systemui'` (SystemUI restarts
   itself; a `killall -9` also works but the screen flashes).

## Verify

```bash
adb logcat -s LSS
# expect, once SystemUI restarts:
#   I LSS: attached to com.android.systemui (com.android.systemui)
#   I LSS: allowLongScreenshots -> true        (on each screenshot)
#   I LSS: getMaxTiles -> 120                  (on each capture session)
```

Then also set the page cap, which is not a constant and needs no hook:

```bash
adb shell settings put secure screenshot.scroll_max_pages 20
```

## Tuning

Everything lives in `Config.java`. `MAX_TILES = 120` is safe for memory: each tile is
at most `TILE_SIZE_PX_MAX = 4 MiB` and `ImageReader.newInstance(..., MAX_TILES, ...)`
only allocates buffers lazily, so 120 is a budget, not a preallocation.

## If a hook silently does nothing

`XposedBridge.hookAllMethods` never throws for a missing method — check logcat for the
`hook ... failed` line this module emits. Most likely cause is a renamed class on a
newer branch: `getMaxTiles` lives on an inner class
(`ScrollCaptureClient$SessionWrapper`), so a refactor that extracts `Session` into a
separate file changes the class name without changing the behaviour.

## What this module does NOT do

It cannot make long screenshots work in apps that never register
`ScrollCaptureCallback` (Canvas/Flutter/game/DRM surfaces). `ScrollCaptureClient`
captures by *content offset*, so with no callback there is nothing to ask. That
requires the synthetic-swipe path in PATCHES.md §6.
