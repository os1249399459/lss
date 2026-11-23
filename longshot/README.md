# LongShot — long screenshots via AccessibilityService

MIT-derived port of [garregusev/android-scroll-capture](https://github.com/garregusev/android-scroll-capture):
`AccessibilityService.takeScreenshot()` + a two-stroke `dispatchGesture()` swipe,
stitched by per-row luma matching. No MediaProjection consent dialog and **no
SystemUI screenshot tiles** — which is exactly why it cannot produce the
duplicated-tile corruption that broke the stock screenshot flow. (It does post
its own progress/result notification; a Quick Settings *trigger* tile was added
later. Neither is a SystemUI capture tile.)

Upstream: Copyright (c) 2026 Igor (@garregusev), MIT. Full text in
[LICENSE-UPSTREAM-MIT](LICENSE-UPSTREAM-MIT); upstream README in
[UPSTREAM-README.md](UPSTREAM-README.md).

## Build

CI: push `longshot/**`, then Actions → build-longshot → download `longshot-debug`.
Locally: `cd longshot && ./gradlew assembleDebug` (JDK 17 + SDK 36).

## Install & use

1. Install `longshot-v1.0.0-1-debug.apk`. Sideloaded accessibility services on
   Android 13+ need **Settings → App info → LongShot → Allow restricted settings**
   before the toggle is enabled.
2. Open LongShot → **Open accessibility settings** → enable LongShot. Also allow
   **Notifications** when prompted (progress + one-tap open rely on it).
3. Capture **another app** using one of the two external triggers — do **not** use
   the two in-app buttons, because `takeScreenshot()` grabs whatever is in the
   foreground, which would be LongShot itself:
   - **Capture other app in 5s**: tap it, switch to the target app within 5 s.
   - **Quick Settings tile *LongShot***: go to the target app, pull down the
     shade, tap the tile (1.2 s delay), the panel collapses back to that app.
4. The capture auto-saves to `Pictures/LongShot` and reports via Toast +
   notification. Tap the completion notification to open the PNG. A progress
   notification shows `Frame X/Y` with a **Cancel** action during the ~20 s run.

For manual inspection only, **Capture one frame** / **Capture scrolling (stitched)**
preview inside the app and save via **Save to gallery**.

## What changed from upstream

- Package `dev.garregusev.scrollcapture` → `dev.longshot`, app name → LongShot.
- `MainActivity`: added **Save to gallery** (MediaStore), a 5 s delayed trigger,
  and raised `MAX_FRAMES` 8 → 30, since the reported failures stopped at ~3 screens.
- Added `CaptureTileService` (QS tile), `GallerySaver` (auto-save), and
  `CaptureNotifier` (progress / cancel / one-tap open). Both MIT source files
  (`ScrollCaptureService`, `ScrollStitcher`) keep the original matching algorithm;
  the added logic only wraps capture with delay, save and notification.
- Both debug and release are signed with a checked-in PKCS12 key so every CI
  artifact upgrades cleanly instead of being blocked by Play Protect.

## Known limits

- **Cannot be triggered by Power + Volume Down** — an AccessibilityService never
  sees that key combo. It runs from the app or a launcher shortcut only.
- Requires Android 11+ (`takeScreenshot()` was added in API 30); target 36 here.
- Sideloaded accessibility services hit Android 13+ "Restricted settings": after
  installing, the toggle may require enabling "Allow restricted settings" in
  App info first.
- `takeScreenshot()` can fail on secure/DRM surfaces; `captureOnce` retries 3×.
- The stitcher rejects ambiguous matches on highly repetitive content rather
  than guessing — a rejected frame simply ends the capture early. That is a
  deliberate correctness trade.
