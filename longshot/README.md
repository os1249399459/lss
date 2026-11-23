# LongShot — long screenshots via AccessibilityService

MIT-derived port of [garregusev/android-scroll-capture](https://github.com/garregusev/android-scroll-capture):
`AccessibilityService.takeScreenshot()` + a two-stroke `dispatchGesture()` swipe,
stitched by per-row luma matching. No MediaProjection consent dialog, no system
notification, and **no SystemUI tiles** — which is exactly why it cannot produce
the duplicated-tile corruption that broke the stock screenshot flow.

Upstream: Copyright (c) 2026 Igor (@garregusev), MIT. Full text in
[LICENSE-UPSTREAM-MIT](LICENSE-UPSTREAM-MIT); upstream README in
[UPSTREAM-README.md](UPSTREAM-README.md).

## Build

CI: push `longshot/**`, then Actions → build-longshot → download `longshot-debug`.
Locally: `cd longshot && ./gradlew assembleDebug` (JDK 17 + SDK 36).

## Install & use

1. `adb install -r app-debug.apk` (or open the artifact on the phone).
2. Open LongShot → **Open accessibility settings** → enable LongShot.
3. Go to the app/content you want, pull down the notification shade, tap
   *Capture scrolling* via a shortcut, or keep LongShot in the foreground — the
   service screenshots **whatever is currently on screen**, including other apps.
4. Results are previewed in the app; press **Save to gallery** → `Pictures/LongShot`.

## What changed from upstream

- Package `dev.garregusev.scrollcapture` → `dev.longshot`, app name → LongShot.
- `MainActivity`: added **Save to gallery** (MediaStore) and raised
  `MAX_FRAMES` 8 → 30, since the reported failures stopped at ~3 screens.
- Nothing else in the two MIT source files was modified: the static detection,
  ambiguity rejection and two-stroke scroll gesture are intact.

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
