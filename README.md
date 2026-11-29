# LongShot

[![build-longshot](https://github.com/os1249399459/lss/actions/workflows/build-longshot.yml/badge.svg)](https://github.com/os1249399459/lss/actions/workflows/build-longshot.yml)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](https://www.gnu.org/licenses/gpl-3.0)
[![Platform: Android](https://img.shields.io/badge/Platform-Android-3DDC84.svg?logo=android&logoColor=white)](#requirements)

> ### ⚠️ **Notice to Commercial Users**
>
> This project is licensed under **GPL-3.0**. Any commercial redistribution without
> open-sourcing your modifications will result in a DMCA takedown. Commercial
> licensing is available upon request.

**Pixel-perfect stitching for X/Twitter threads.**

Stitch 2–5 consecutive screenshots of a single post detail page into one clean,
long image — entirely on your device. No account, no upload, no network permission,
no storage permission.

> **CI:** every push runs `build-longshot` on GitHub Actions — `assembleDebug` with
> both the `core` and `app` unit-test tasks hooked onto it (186 tests).

---

## Features

- **Pixel-perfect stitching** for X/Twitter threads. Consecutive captures are
  aligned by measuring actual pixel agreement, not by guessing at a scroll
  distance, so seams land exactly where the content does.
- **Nested screenshot support.** Quoted posts and embedded images are handled by a
  2D matcher with a 1D fallback; when neither can decide, the pair is refused
  rather than faked.
- **OOM-safe.** Image headers are read before any pixels are allocated, and one
  power-of-two sample factor is chosen for the whole session from a pixel budget.
  Five 4K screenshots no longer risk an `OutOfMemoryError`.
- **i18n.** Full English and Simplified Chinese UI, kept in lockstep by a test that
  fails the build on a missing key or a placeholder mismatch.
- **Pinned-UI aware.** Status bar, header and reply box are detected as unmoving,
  excluded before matching (they would otherwise outvote the real alignment), then
  restored in the output so the result looks like the screen it came from.
- **Never guesses.** A pair that cannot be matched reliably is kept whole and
  flagged. A cropped bad match looks plausible and has a hole in it; a flagged
  screen is visibly wrong and fixable.
- **Zero permissions.** No storage, no notification, no network. The app cannot
  upload your screenshots even by accident.

## Usage

1. **Open the tweet** you want to capture, and make sure you are on the post detail
   page — not the timeline.
2. **Take 2–5 screenshots**, scrolling a little between each one so consecutive
   images share at least ~20% of their content. The overlap is what the matcher
   aligns on; without it the seam cannot be found.
3. **Select the screenshots in the app.** The system photo picker opens; choose
   between 2 and 5 images. Order does not matter — the app sorts them
   chronologically, so picking 3, 1, 2 still gives you 1, 2, 3.
4. **Preview and export.** The stitched image opens in a full-screen check where
   you can zoom from 1× to 8× to inspect the seams. Tap **Confirm & Export** to
   save via the system file dialog.

If a seam cannot be resolved, the app explains why and what to do about it (for
example, *"Screens are misaligned or missing. Please scroll vertically and ensure
consecutive screens overlap by at least 20%."*) and offers **Reselect screenshots**
to start over.

> **The 5-screen limit is hard.** If the post continues past five screens, the run
> stops and `TRUNCATED AT 5 SCREENS` is **burned into the pixels** — not just
> logged — so the result can never be mistaken for the complete post after it has
> been saved or re-shared. For longer threads, export the first part and start a
> new session for the rest.

## Architecture

Two modules, split so the algorithm can be tested without an emulator:

| Module | What it is | Runs on |
|---|---|---|
| `longshot/core/` | The stitching engine. **Pure Kotlin — no `android.*` imports at all.** | JVM unit tests, then the phone |
| `longshot/app/` | Compose UI, photo picker, export plumbing. | Android |

`core` owns ordering, the 5-screen cap, alignment, chrome detection and
restoration, the decode budget, truncation marking and the content-policy gate.
Because it is free of Android types, all of it is covered by fast JVM tests on
every push.

The matcher uses per-row MAE over downsampled frames as its primary strategy and a
row-variance profile comparison as a fallback. Row-gradient NCC was measured and
rejected: on real post pages its strongest peak sat at the wrong offset with a
correlation of only 0.63.

## Development & CI

CI is the only build path — there is deliberately no local Android SDK requirement
for validating the algorithm.

```bash
git push                       # triggers .github/workflows/build-longshot.yml
gh run list --limit 1
```

The pipeline runs a single `assembleDebug`, with **both** the `core` and `app` unit
test tasks hooked onto it. That means a green build proves the algorithm and the
translations passed — not merely that the code compiled.

**186 strict unit tests** gate every run: 169 in `core` (matching, geometry,
ordering, decode budget, contract keys) and 17 in `app` (seam-dialog triggers,
string parity).

They are strict on purpose. Several tests pin exact numbers measured on real
captures, and a few exist specifically to stop a previously fixed defect from
coming back — the identity gate credits agreement on ink only, so two blank regions
can never score as a perfect match.

```bash
# core + app unit tests
cd longshot && ./gradlew :core:test :app:testDebugUnitTest
```

Install the debug APK from the CI artifact:

```bash
gh run download RUN_ID         # RUN_ID from: gh run list --limit 1
adb install -r longshot-v1.0.0-1-debug.apk
```

### For Maintainers

Releasing is entirely CI-driven. **Nobody needs a local Android SDK or a local
signing key**, and no keystore is ever committed to the repository.

Push a tag and the `release` job in `build-longshot.yml` does the rest:

```bash
git tag -a v1.0.1 -m "v1.0.1"
git push origin v1.0.1
```

It decodes the keystore, builds and signs `assembleRelease`, verifies the
signature with `apksigner`, deletes the temporary keystore, and publishes a GitHub
Release with the APK attached.

#### Required GitHub Secrets

Add these under **Settings → Secrets and variables → Actions**. All four are
required; the job checks for them first and fails with a clear message rather than
publishing an unsigned APK.

| Secret | Contents |
|---|---|
| `RELEASE_KEYSTORE_BASE64` | The release keystore, Base64-encoded (see below) |
| `RELEASE_KEYSTORE_PASSWORD` | Keystore (store) password |
| `RELEASE_KEY_ALIAS` | Key alias inside the keystore |
| `RELEASE_KEY_PASSWORD` | Password for that key — **must equal `RELEASE_KEYSTORE_PASSWORD`** for a PKCS12 keystore, which cannot hold a separate key password |

> **PKCS12 caveat, and why the release job checks it.** `keytool` creates PKCS12
> keystores by default, and PKCS12 forces the key password to equal the store
> password — `-keypass` is silently ignored. If the two secrets differ, Gradle fails
> deep in `packageRelease` with *"Given final block not properly padded"*, which
> names neither the secret nor the cause. The workflow therefore verifies the
> keystore opens **before** building, and fails with a message that says exactly
> which secret to fix. The safest setup is to set both secrets to the same value.

Create the Base64 payload without ever writing the key into the repo:

```bash
base64 -w0 release.jks        # macOS: base64 -i release.jks | tr -d '\n'
```

Paste that single line into `RELEASE_KEYSTORE_BASE64`. Keep the original `.jks`
somewhere safe and offline — **if you lose it you cannot ship an update that
existing installs will accept.** For the same reason, never regenerate the key
casually: Android treats a different signature as a different app.

#### Forks and pull requests

The `build` job needs no secrets, so a fork builds normally and produces a debug
APK. The `release` job is gated on `github.ref_type == 'tag'`, so it simply does
not run outside the upstream repository.

## Privacy and legal use

- All processing happens on-device. No analytics, no ads, no third-party SDK
  requesting broad permissions.
- Screenshots may contain other people's posts, names, avatars and images. You are
  responsible for what you capture and share: only stitch content you have the
  right to reproduce, keep personal data out of shared images, and respect the
  platform's terms and applicable copyright and privacy law.
- This tool does not bypass any access control, moderation, paywall or privacy
  setting. It joins screenshots **you** already took of content **you** could
  already see.

## Credits and license

LongShot is licensed under the **GNU General Public License v3.0** — see
[LICENSE](LICENSE). You may use, study, share and modify it; if you distribute a
modified version, you must make your source available under the same licence.

It is derived from the MIT-licensed
[garregusev/android-scroll-capture](https://github.com/garregusev/android-scroll-capture)
by Igor ([@garregusev](https://github.com/garregusev)). MIT is compatible with
GPL-3.0, so that code is redistributed here under GPL-3.0 with the original
notice preserved at [`longshot/LICENSE-UPSTREAM-MIT`](longshot/LICENSE-UPSTREAM-MIT).

**Commercial use** is permitted by the GPL, but any redistribution must also be
open-sourced under the GPL. If you need to ship a closed-source derivative,
contact the maintainers for a separate commercial licence.

## Changelog

See [CHANGELOG.md](CHANGELOG.md).
