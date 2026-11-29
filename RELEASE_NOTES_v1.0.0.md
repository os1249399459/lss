# LongShot v1.0.0

**Pixel-perfect long screenshots for X/Twitter. Zero permissions, fully local, F-Droid ready.**

Stitches 2–5 consecutive screenshots of a single post detail page into one clean,
long image. Everything happens on the device: no account, no upload, no analytics,
no third-party SDK.

---

## Highlights

### Nested image handling

Quoted posts and embedded screenshots don't have clean row structure, so pixel
matching alone can misread them. A **1D row-projection fallback** takes over when
the 2D matcher can't decide — and when *neither* can agree, the pair is refused
rather than silently cropped. A plausible-looking image with a hole in it is worse
than an error you can act on.

### OOM protection — 5×4K safe

Image headers are read with `inJustDecodeBounds` before any pixels are allocated,
then a single power-of-two sample factor is chosen for the whole session from a
pixel budget. Five 3840×2160 screenshots drop to `sample=4` (2.6 MP each) instead
of exhausting memory. Power of two because `BitmapFactory` silently rounds anything
else; session-wide because the stitcher is width-locked.

### Actionable error dialogs

Every failure names its cause *and* its remedy, and offers a one-tap exit:

- *"Screens are misaligned or missing. Please scroll vertically and ensure
  consecutive screens overlap by at least 20%."*
- *"Duplicate screenshots detected. Please remove the extra screen."*
- *"Reached 5-screen limit. Please stitch the first part, then start a new session
  for the rest."*

Export never jumps straight to the file picker — a full-screen preview with 1–8×
zoom comes first, with **Confirm & Export** as the only way to save. Tapping the
thumbnail opens the same zoomable view in read-only mode.

---

## Under the hood

- **169 strict core tests** in the pure-Kotlin engine, plus 17 in the app module
  (186 total) — every CI run gates on all of them.
- **Pure Kotlin + Compose.** The `core` module has no `android.*` imports at all,
  which is why the algorithm is testable on the JVM without an emulator.
- **GPL-3.0.** Commercial use is permitted; redistribution must also be
  open-sourced. See [LICENSE](https://github.com/os1249399459/lss/blob/main/LICENSE).

The matcher uses per-row MAE over downsampled frames as its primary strategy and a
row-variance profile comparison as a fallback. Row-gradient NCC was measured and
rejected: on real post pages its strongest peak sat at the wrong offset with a
correlation of only 0.63.

---

## Requirements

- Android 11 (API 30) or newer
- **No permissions requested.** Not even storage — the system photo picker hands
  back exactly the images you choose, and the app cannot upload anything.

## Install

Download `longshot-v1.0.0-1-release.apk` from the assets below and open it. You
will need to allow your browser or file manager to install unknown apps.

Debug builds are unsigned-for-distribution and exist only as CI artifacts.

## Known limitations

- **Hard 5-screen cap.** Past five screens the run stops and `TRUNCATED AT 5
  SCREENS` is burned into the pixels. For longer threads, export the first part
  and continue in a new session.
- Screenshots must overlap by roughly 20% or more. Without shared content there is
  nothing to align on, and the app will say so.
- Duplicate screenshots are blocked by design.

## License

GPL-3.0. Derived from the MIT-licensed
[garregusev/android-scroll-capture](https://github.com/garregusev/android-scroll-capture);
that notice is preserved in `longshot/LICENSE-UPSTREAM-MIT`.
