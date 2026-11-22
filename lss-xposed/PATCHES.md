# Fixing LineageOS 23.2 scroll capture: 2 hooks, 3 source patches, 1 new feature

All line references are from `LineageOS/android_frameworks_base`, branch `lineage-23.2`:
`packages/SystemUI/src/com/android/systemui/screenshot/scroll/`.
`ImageTileSet.java` on 23.2 is byte-identical to AOSP 16; the other files differ only in nullability.

| # | change | mechanism | code written here |
|---|---|---|---|
| 1 | page cap 3 → 20 | `settings put secure` | n/a |
| 2 | allow on low-RAM | **hook** `allowLongScreenshots` | `LssModule` |
| 3 | tile budget 30 → 120 | **hook** `getMaxTiles` | `LssModule` |
| 4 | `TILES_PER_PAGE` 2 → 6, tile timeout | source patch (inlined constant, unhookable) | diff below |
| 5 | stop discarding the upward pass | source patch | diff below |
| 6 | inject-swipe fallback | new feature | `FrameStitcher` (validated, not yet wired) |

Only 1–3 are installable today with the module in this directory; 4–5 need a
SystemUI rebuild; 6 needs the rebuild plus the wiring described in §6.

---

## 1. Raise the page cap — no code change

`ScrollCaptureController.java:54` reads `Settings.Secure` key `screenshot.scroll_max_pages`,
defaulting to `MAX_PAGES_DEFAULT = 3f` (`:52`). The loop stops when
`mImageTileSet.getHeight() >= getTargetHeight()` (`:396`).

```bash
adb shell settings put secure screenshot.scroll_max_pages 20
```

This is the single change that fixes "it stopped after 3 screens". Nothing in the
source blocks a larger value. `MAX_HEIGHT = 12000` (`:66`) is **declared and never
referenced** — there is no pixel ceiling to fight.

---

## 2. Allow long screenshots on low-RAM devices — hook, not patch

`ScrollCaptureExecutor.kt:179`:

```kotlin
private fun allowLongScreenshots(): Boolean {
    return !isLowRamDevice
}
```

`requestScrollCapture()` (`:51`) returns immediately when this is false, so the
"Capture more" chip never appears. `LssModule.hookAllowLongScreenshots()` forces
`true`. A hook works here because the method is not inlined.

---

## 3. Raise the tile budget — hook required

`ScrollCaptureClient.java:63` `private static final int MAX_TILES = 30;`
returned by `SessionWrapper.getMaxTiles()` (`:462-464`).

A `static final int` is **inlined by javac into every use site**, so editing the
field via reflection changes nothing; `onCaptureResult()` compares against the
literal. Hooking the method does work — see `LssModule.hookMaxTiles()`.

---

## 4. `TILES_PER_PAGE` — source patch required, cannot hook

`ScrollCaptureClient.java:62,270`:

```java
private static final int TILES_PER_PAGE = 2; // increase once b/174571735 is addressed
...
int pxPerTile = min(TILE_SIZE_PX_MAX, (pxPerPage / TILES_PER_PAGE));
```

Used inside the `SessionWrapper` constructor. It is a compile-time constant, so
there is no method to hook. Patch the source and rebuild:

```diff
-    private static final int TILES_PER_PAGE = 2; // increase once b/174571735 is addressed
+    private static final int TILES_PER_PAGE = 6;
```

Result: 6 tiles per screen height instead of 2, cutting app round-trips 3×. Budget
check at 1080×2400: `pxPerPage` = 2,592,000, so `min(TILE_SIZE_PX_MAX, pxPerPage/6)`
= 432,000 px per tile (400 px tall, ~1.7 MB RGBA) — far below the 4,194,304 px cap.
Doubling to 12 would still fit (216,000 px), so there is headroom.

Per-tile timeout: **there is none in 23.2.** `requestTile()` (`:329-340`) registers a
completer and waits for an `ImageReader` frame. Add a delayed watchdog after arming it
(the executor runs immediately, so a bare `execute` would fire before the frame has any
chance to arrive):

```diff
 mTileRequestCompleter = completer;
 mCancellationSignal = mConnection.requestImage(mRequestRect);
+ final android.os.Handler h = new android.os.Handler(mBgExecutor);
+ // scheduling on a normal Handler/executor would need a Looper; simplest is
+ // a static ScheduledExecutorService field:
+ TILE_TIMEOUT.schedule(() -> {
+     if (!completer.isDone()) {
+         completer.setException(new java.util.concurrent.TimeoutException("tile timeout"));
+     }
+ }, 250, TimeUnit.MILLISECONDS);
```

with `private static final ScheduledExecutorService TILE_TIMEOUT =
Executors.newSingleThreadScheduledExecutor();`. Complete with an exception only — the
controller already catches `ExecutionException` and propagates failure. Placing this
before `requestImage` would race a healthy slow frame, so keep it after.

---

## 5. Direction flip throws away the first pass

`ScrollCaptureController.java:326-335`: on an empty tile it does

```java
mImageTileSet.clear();
mFinishOnBoundary = true;
mScrollingUp = !mScrollingUp;
```

so reaching the top discards every tile captured so far and starts downward.
Near the top of a page you pay for the upward pass twice. Optional patch: keep the
tiles and only clear when `mScrollingUp && !mFinishOnBoundary && mImageTileSet.size() > 1`.

---

## 6. The fallback for apps with no `ScrollCaptureCallback`

`ScrollCaptureExecutor.onScrollCaptureResponseReady()` returns null when
`!captureResponse.isConnected()`, and `ScreenshotController.kt:403-415` then never
calls `onScrollChipReady`. Target discovery only covers
`ScrollView`, `ListView`, and `RecyclerView` (`ScrollCaptureInternal.java:181-194`);
Canvas-rendered, game, Flutter/Skia and DRM surfaces get nothing.

The genuine fix is a synthetic-swipe loop in SystemUI, which is legal because
SystemUI holds `INJECT_EVENTS` (`packages/SystemUI/AndroidManifest.xml:37`) and
runs as `android.uid.systemui`, `coreApp="true"`.

Design, ready to implement with `FrameStitcher`:

```
on chip tap (or long-press fallback gesture):
  prev = screenshot()
  canvas = tall bitmap, anchor = 0
  repeat up to Config.MAX_FALLBACK_STEPS:
     inject swipe up by SWIPE_FRACTION * screenHeight
     sleep SWIPE_SETTLE_MS
     next = screenshot()
     m = FrameStitcher.align(prev, next, stickyRows)
     if (!m.ok) break                      # reached bottom, or content moved
     anchor += m.shift
     FrameStitcher.composite(canvas, next, anchor, stickyRows, covered, blend)
     prev = next
  save canvas cropped to the written height
```

Two details that decide whether this is usable: stop on `!m.ok` rather than trying to
"fix" the alignment (a rejected match near a page boundary is the correct signal), and
mask the sticky header on both frames before matching — otherwise the frozen header
is the tallest textural feature and every match locks onto it.

Status of this piece: `FrameStitcher` is written and validated (see
`tools/stitchsim/README.md`), but **it is not yet wired into SystemUI** — that part
is a source patch, not a hook, because `ScrollCaptureExecutor` has no seam where a
bitmap-level compositor can be swapped in.
