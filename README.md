# LongShot — one X/Twitter post, one long image

Stitches up to **5 consecutive screenshots of a single post detail page** into one
long image. Everything runs on the device; nothing is uploaded.

Two implementations of the same algorithm live here, kept in sync on purpose:

| what | where | runs on |
|---|---|---|
| Reference implementation + oracle | `scripts/stitch.py`, `scripts/scenario_check.py` | WSL (python3 + numpy + Pillow) |
| App core, ported function-for-function | `longshot/core/` (pure JVM, no `android.*`) | CI unit tests, then the phone |
| Android shell | `longshot/app/` (Compose) | the phone |

The WSL script exists because the app cannot be built in WSL by design (no Android
SDK, no Gradle): stitching changes are validated there in ~0.5 s against real adb
captures instead of a ~10-minute CI round trip, and the Kotlin port is then checked
against the same numbers by a golden test.

## The rules this app enforces

1. **Scope: one post detail page.** Never a timeline, never a feed.
2. **Hard cap: 5 screens.** If the post continues past screen 5, the run stops and
   `TRUNCATED AT 5 SCREENS` is **burned into the pixels** — not only logged,
   because the marker has to survive being saved, shared and re-opened.
3. **Never guess an alignment.** If a pair cannot be matched reliably, that screen
   is kept whole and flagged. A cropped bad match is a plausible-looking image with
   a hole in it; a kept-whole screen is visibly wrong and fixable.
4. **ContentPolicy is local and fail-open.** It returns `Allowed` /
   `Rejected(reason)` / `Unavailable(error)`. A checker that is missing or throws
   becomes `Unavailable`: the run continues, `policy_unavailable` is logged, and
   export needs one explicit confirmation. A `Rejected` blocks export. No policy
   circumvents platform moderation or the law.
5. **Sort before capping.** Picks are ordered chronologically first, then cut to 5.
   Capping first would keep whichever five the user happened to tap rather than the
   earliest five. `CaptureSession.prepare` owns that order and is tested.
6. **A cap is reported persistently.** The dropped count lives in UI state and
   renders as a standing banner, never a toast: once a toast fades, a truncated
   result looks like a complete post.
7. **Decode budget from headers.** Sizes are read with `inJustDecodeBounds` before
   any pixels are allocated, and one power-of-two sample factor is applied to the
   whole session. Power of two because `BitmapFactory` silently rounds anything
   else; session-wide because the stitcher is width-locked, and per-image factors
   would give the frames different widths.
8. **No network.** The app declares no `INTERNET` permission at all, so it cannot
   upload even by accident.

## Privacy and legal use

- All processing is on-device. No analytics, no ads, no third-party SDK that asks
  for broad permissions.
- Screenshots may contain other people's posts, names, avatars and images. You are
  responsible for what you capture and share: only stitch content you have the
  right to reproduce, keep personal data out of shared images, and respect the
  platform's terms and applicable copyright and privacy law.
- This tool does not bypass any access control, moderation, paywall or privacy
  setting. It only joins screenshots **you** already took of content **you** could
  already see.
- Derived from the MIT-licensed
  [garregusev/android-scroll-capture](https://github.com/garregusev/android-scroll-capture);
  see `longshot/LICENSE-UPSTREAM-MIT`.

## Capturing screenshots over adb (WSL)

The phone must be reachable from WSL (`adb devices` shows it as `device`).

```bash
export PATH=/tmp/platform-tools:$PATH        # wherever your adb lives
adb devices -l

mkdir -p testdata/post_a
# Screen 1 at the top of the post.
adb shell screencap -p /sdcard/p1.png && adb pull /sdcard/p1.png testdata/post_a/01.png

# Then scroll by a FIXED step before each capture.
for i in 2 3 4 5; do
  adb shell input swipe 540 1320 540 560 900   # 760 px over 900 ms
  sleep 1.3                                    # let the fling settle
  adb shell screencap -p /sdcard/p$i.png && adb pull /sdcard/p$i.png testdata/post_a/0$i.png
done
```

Two parameters decide whether this works at all:

| parameter | value used | why |
|---|---|---|
| swipe duration | 900 ms over 760 px | a 300 ms flick keeps flinging ~1 s and travels ~2000 px, leaving **zero** overlap between consecutive screens |
| settle delay | 1.3 s | a capture inside the fling is a motion frame and cannot be aligned |

Stop at 5 screens even if the post continues, and record it (`capped=true` in
`meta.txt`).

## Validating the algorithm in WSL

```bash
python3 scripts/stitch.py --input testdata/post_a --max-screens 5 --hint 760
python3 scripts/scenario_check.py            # 11 content-class scenarios
python3 scripts/accept.py --sessions testdata/post_a --swipe 800
```

`stitch.py` prints `n=`, `S=`, `O=`, `truncated=`, `unreliable=` and asserts the
height invariant. Exit codes: `0` ok, `2` bad input, `3` pair rejected, `4` height
invariant broken, `5` unreliable (kept whole, flagged), `6` write failed.

The geometry, and why the matcher is MAE-based (row-gradient NCC was measured and
rejected), are documented in `scripts/README.md`.

## Building and testing

CI is the only build path — WSL intentionally has no Android SDK, Gradle or
emulator. The existing pipeline runs one Gradle command, `assembleDebug`; core unit
tests are hooked onto it, so a green run means the algorithm passed too.

```bash
git push                       # triggers the existing workflow on longshot/**
gh run list --limit 1
gh run watch <run-id> --exit-status
```

Retrieve the APK and install it:

```bash
gh api "repos/<owner>/<repo>/actions/artifacts/$(gh api \
  repos/<owner>/<repo>/actions/runs/<run-id>/artifacts --jq '.artifacts[0].id')/zip" \
  > apk.zip && unzip -o apk.zip
adb install -r longshot-v*-debug.apk
```

### Pushing test images for a manual run

The document picker only lists files that are indexed by MediaStore **and** live in
a directory it recognises as a gallery. `adb push` into `Pictures/` root, or into a
new subdirectory, then `content insert` still shows "no files" in the picker.
Put them in an existing gallery directory instead:

```bash
adb push /tmp/aaaaaa_01.png /sdcard/Pictures/Screenshots/
adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE \
    -d file:///sdcard/Pictures/Screenshots/aaaaaa_01.png
```

Prefix the names so they sort together, and delete them afterwards with
`content delete --where "_display_name LIKE 'aaaaaa_%'"`.

A test set built by scaling one screenshot into several sizes will be reported as
`duplicate_frame` and blocked by the seam dialog. That is the guard working, not a
failure: genuinely different screenshots do not take that path.

Note: `gh run download` can fail without an error on a cache directory it cannot
write. Setting `XDG_CACHE_HOME` to a writable path, or using the API call above,
avoids it.

## Debugging the running app

```bash
adb logcat -c && adb logcat -s StitchApp:*     # stitch + policy decisions
adb shell am force-stop dev.longshot           # reset before a test
adb shell am start -n dev.longshot/dev.longshot.ui.StitchActivity
adb logcat -d | grep -c "FATAL EXCEPTION"      # 0 = no crash
```

Log lines you will see, and what they mean:

| line | meaning |
|---|---|
| `stitch 1080x5365 screens=5 truncated=false unreliable=false` | normal result |
| `policy_unavailable policy=content_checker error=checker_not_bundled` | the checker did not run; export needs a confirmation |
| `policy_rejected policy=<name> reason=<reason>` | export blocked by policy |
| `decode_plan sample=4 reason=budget est_px=2592000` | the session was sampled; `reason=as-is` means it fit |
| `order=Timestamp notes=[...]` | which signal ordered the picks, and any fallback |
| `cap_dropped: 1 of 6` | one pick exceeded the 5-screen cap (banner shows this) |
| `decode_failed` | nothing decoded; the pick or its metadata was unreadable |
| `export_ok` / `export_failed` | SAF write result |

## Layout

```
longshot/core/            pure-JVM algorithm (the contract, unit tested)
longshot/app/             Compose UI, gallery/capture glue, service bridge
scripts/stitch.py         reference implementation / oracle
scripts/scenario_check.py content-class matrix (11 scenarios)
scripts/accept.py         acceptance gates on real captures
testdata/post_a/          real adb capture used by the golden test
testdata/scenarios/       per-content-class fixtures
tools/stitchlab/          scratch experiments (earlier capture/stitch helpers)
lss-xposed/               retired SystemUI hook approach, kept for the analysis
```

## Background: why not SystemUI scroll capture

`lss-xposed/` is a retired approach: the duplicate rows in real captures (20–25%
of each image, period exactly equal to tile height) came from SystemUI tile
placement in `ImageTileSet`, not from correlation thresholds, so raising
`getMaxTiles()` could not fix it. AOSP/Pixel "Capture more" runs that same code;
MIUI/ColorOS long screenshots are closed-source. The MIT app above is the reusable
implementation that replaced it. See `lss-xposed/PATCHES.md` for the analysis.
