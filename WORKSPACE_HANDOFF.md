# WORKSPACE_HANDOFF.md — Stitch / LongShot workspace

Compiled 2026-12-17 from executed commands. This is the workspace root handoff;
project detail stays in `docs/` and `docs/v1.2.0_BACKLOG.md`.

## 1. Root Path

`/home/hex636869/playground/Stitch` — git repo, remote
`git@github.com:os1249399459/lss.git`, branch `main`, HEAD `7cdb74a`
(2026-12-16 13:46:11 +0800, `test(docs): archive the 2026-12-16 audit verification,
v1.2.0 backlog, and pin the composer limitation`). Working tree clean.
Tags: `v1.0.0` → `eb5591a`; `v1.1.0` → `088dc5b` (v1.1.0 is tagged; the two commits
after it are docs/test only: `17a75f5`, `7cdb74a`).

## 2. Directory Tree / Project List

| Path | Purpose | Status |
|---|---|---|
| `longshot/core/` | Pure-JVM Kotlin stitching engine, zero `android.*` imports | 170 `@Test`; verified by CI |
| `longshot/app/` | Compose UI, `EditorViewModel`, SAF export, picker | 31 `@Test` (9 Robolectric E2E) |
| `longshot/app/build.gradle.kts` | `versionName = "1.1.0"`, `versionCode = 2`, `compileSdk = 36`, `minSdk = 30`; APK name `LongShot-v<version>-<type>.apk`; `assembleDebug`/`assembleRelease` depend on `:core:test` + `:app:testDebugUnitTest` | — |
| `docs/` | `ALGORITHM.md`, `ARCHITECTURE.md`, `CODE_MAP.md`, `CONTRACT.md`, `HARNESS.md`, `TEST_REPORT.md` (v1.0.0 snapshot), `v1.2.0_BACKLOG.md`, `AUDITS/2026-12-16_verification.md` | current except TEST_REPORT historical |
| `tools/stitchlab/`, `scripts/`, `testdata/`, `artifacts/` | research/oracle scripts and fixtures | not modified recently |
| `lss-xposed/`, `core_m5/`, `out/` | other working trees inside the repo | not part of the shipping app |

Verified facts (2026-12-17):
- Tests: **201** — `:core` 170, `:app` 31 (`grep @Test` excluding comments counts).
- Latest known CI: run `49729151510`, commit `7cdb74a`, **attempt 2 success,
  201 PASSED / 0 FAILED** (attempt 1 failed on Maven Central HTTP 429 during
  Robolectric download; `:core:test` had already passed including the new test).
  On 2026-12-17 the GitHub API intermittently returned `EOF` — re-query when
  reachable; the last confirmed result is the one above.
- `docs/v1.2.0_BACKLOG.md` holds confirmed deferred bugs (B1–B4 + doc gaps D1–D8);
  nothing there is fixed.

## 3. Environment & Toolchain

- WSL host; **Windows adb** at `/mnt/d/platform-tools/adb.exe` (WSL has no Android
  SDK / Gradle / `kotlinc` currently; `/tmp` toolchains were cleaned). Device
  connected: `192.168.1.43:37337` (Redmi K30S Ultra / lineage_apollon, Android 16 /
  SDK 36, wireless debugging; port rotates on reboot — `adb connect` needed).
- JDK 21 at `~/.local/share/mise/installs/java/global`; Gradle wrapper 8.14
  (`gradle-8.14-all.zip`), AGP 8.11.1, Kotlin 2.2.20. Local unit tests cannot run
  without `kotlinc` + jars (not currently present) — **CI is the verifier**.
- Windows adb cannot read WSL `/tmp` paths: stream files with
  `cat file | adb.exe exec-in "cat > /data/local/tmp/x"` or `adb.exe exec-out`.
- GitHub CLI: `gh api` used for runs/artifacts/logs; may return `EOF` transiently.
- Device install convention: `adb.exe uninstall dev.longshot` first (signing key was
  rotated), then `pm install -r -d /data/local/tmp/LongShot.apk`.

## 4. Known Blockers / Known Data Issues

### 4.1 PENDING DELIVERABLE — color export design (NOT written yet)

`docs/COLOR_EXPORT_DESIGN.md` **does not exist**. User confirmed the color-loss bug
and asked for a design first (do not implement until reviewed):

- **Color loss CONFIRMED** (read-only audit, HEAD `7cdb74a`):
  - `Frame.fromArgb` (`longshot/core/.../Frame.kt:34-44`) discards RGB, keeps BT.601
    luma; `Frame`/`Stitched.data` are gray `ByteArray`.
  - Preview/export bitmap: `PreviewBitmaps.of` (`EditorScreen.kt:575-587`) writes
    `px[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v` → **R=G=B=luma**, ARGB_8888.
  - Export chain: `EditorScreen.kt:80` builds `preview`; `:172-173` passes it to
    `onExport`; `StitchActivity.kt:119` → `export(bmp)` (`:315-324`, `pendingExport`);
    `writeTo` (`:428-435`) PNG-compresses that bitmap. `EditableScreen.bitmap`
    (original ARGB) is retained by `EditorViewModel.editableScreens` (`:46`, set
    `:110`, edited `:121-129`, `:170-171`, `:183-185`, `:194-198`; cleared only in
    `resetSession` `:233`) and is NOT released before export; it is used only by
    `toFrame` (`:364-368`).
  - All core geometry uses gray `Frame.data` only: `scaleToWidth`
    (`TolerantStitcher.kt:408-421`) maps columns `sx = (x.toLong()*f.width/width)`,
    rows copied 1:1; `crop`/`restoreChrome`/`LongComposer` likewise gray.
- **Memory facts**: `MAX_TOTAL_PIXELS = 30_000_000`, `MAX_OUTPUT_WIDTH = 1080`
  (`DecodeBudget.kt:27,30`), `maxOutputHeight = 32_000` (`CoreConfig.kt:46`).
  Current preview peak is **8 B/px** (`IntArray` + ARGB Bitmap in `PreviewBitmaps`);
  worst 1080×32,000 = 276 MB. Naive color fix (inputs 120 MB + gray stitched 34.6 MB
  + color IntArray/Bitmap 276 MB) ≈ 414 MB → OOM. User target: **~293 MB** (inputs
  120 + gray stitched 34.6 + final color Bitmap 138 + ~1 MB row buffer), do NOT
  materialize a full-size `IntArray` + second Bitmap, color source =
  `EditableScreen.bitmap`.
- **Design questions the doc must answer** (user's list): where color enters
  (suggest `ColorRowPlan` at `Stitched` creation, not a color plane); how
  `TolerantStitcher.compose` signals row contributions (`TolerantResult.rowsPerScreen`,
  `PairResult.newRows`/`shift`/`overlap`, `Stitched.rowsPerFrame`) and what field to
  add; `restoreChrome` (top from `frames[0]`, bottom from `frames[last]`) interaction;
  `scaleToWidth` x-mapping for color; per-row `getPixels`/`setPixels` into the final
  Bitmap (no full IntArray); preview path change (downsample color Bitmap to screen
  size); memory-budget assertion test + `MAX_COLOR_OUTPUT_PIXELS` grayscale
  downgrade with warning if over budget.
- **Hard constraint**: `Frame` stays gray; matching, `OverlapMatcher`,
  `ChromeDetector`, `TolerantStitcher.pair`, all geometry untouched. No code
  changes until the design is reviewed.

### 4.2 Deferred product bugs (v1.2.0 backlog — do not fix without design)

See `docs/v1.2.0_BACKLOG.md` and `docs/AUDITS/2026-12-16_verification.md`:
- B1 `TolerantStitcher.pair` classifier rules 5/7 unreachable → `Unreliable` never
  emitted (`TolerantStitcher.kt:105-121`); `Match.ambiguous` always false.
- B2 `EditorViewModel.recompute()` race + `resetSession()` state resurrection
  (`EditorViewModel.kt:230-235, 296-329`); no generation token/cancel; `busy` not
  set around recompute; `ARCHITECTURE.md:163-164` wrongly claims serialisation.
- B3 `LowTexture` blocks export via `SeamError.from` (`SeamError.kt:81-82`) despite
  `ContractKeys.kt:75-80`/`:110-111` saying it never blocks on its own (it is in
  `BLOCKING` `:118`).
- B4 `LongComposer.kt:81` silently clips first frame to `maxHeight`; height-cap +
  truncation marker "AT 5 SCREENS" interaction; default `markerText` hardcodes 5
  (`LongComposer.kt:57,159`).
- Doc gaps D1–D8 listed in the backlog (incl. dead `VERIFY_MAX_ROWS`,
  `ScanResult.isAmbiguous`, unread `Chrome` fields).

### 4.3 Environment / CI caveats

- Maven Central returns **HTTP 429** for Robolectric's `android-all-instrumented`
  jar / `nativeruntime-dist-compat` occasionally → `:app:testDebugUnitTest` fails
  with `MavenArtifactFetcher`; re-run the job (`gh run rerun <id> --failed`).
- `gh api` intermittently `EOF`; retry.
- Wireless adb port rotates (currently `192.168.1.43:37337`).
- `~/dsh/quant` is a separate project; `verify_all.py` checked GREEN this session
  (`sync=0, gate=24/24, regression=26/26, doctor=ok`) but its own handoff
  `~/dsh/quant/HANDOFF.md` notes a 513350 mechanism HALT — not part of Stitch.

## 5. Next Actions

1. **Write `docs/COLOR_EXPORT_DESIGN.md`** (one page, 7 questions above) from the
   facts in §4.1; get user review; then implement color-preserving export
   (row-plan + per-row fill from `EditableScreen.bitmap`; preview downsample;
   memory budget assertion; downgrade path) without touching gray matching.
2. After color export: v1.2.0 backlog bugs B1–B4 (each needs design first),
   then doc gaps D1–D8.
3. After any code/doc change: push to `main`, confirm CI green
   (`gh api` runs; rerun on 429), and keep `docs/ARCHITECTURE.md` /
   `docs/CODE_MAP.md` counts in sync (201 tests = core 170 + app 31).
4. Device re-validation available: Windows adb + connected phone; follow the
   uninstall/install/exec-in conventions in §3.
