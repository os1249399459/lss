# LongShot — System Architecture

For an engineer who wants to change or extend the app. Describes the code at v1.1.0 (201 passing tests after the dead-code cleanup and the composer characterization test). Paths are relative to the repo root; `:core`
always means `longshot/core/src/main/kotlin/dev/longshot/core/`.

---

## 1. Module Boundaries

| Module | Path | Runtime | Rule |
|---|---|---|---|
| `:core` | `longshot/core/` | Pure JVM (Kotlin 2.2.20, `jvmToolchain(17)`) | **Zero `android.*` / `androidx.*` imports** in `src/main` (verified). Policies are the only place with `suspend` (`ContentPolicy.check`, `ContentPolicyGate.evaluate`). |
| `:app` | `longshot/app/` | Android (Compose, `compileSdk = 36`, `minSdk = 30`, AGP 8.11.1) | `namespace = applicationId = dev.longshot`. Holds `Bitmap`, `ContentResolver`, SAF, MediaScanner, Compose. |

The `:core` zero-Android property is enforced by test: `EditorStatePurityTest`
(source-reading assertions) in `longshot/app/src/test/kotlin/dev/longshot/ui/`.

App → core imports (`EditorViewModel.kt` and friends): `CaptureOrder`, `CaptureSession`,
`ContractKeys`, `DecodeBudget`, `EditResult`, `Frame`, `KeepRange`, `PairStatus`,
`PostSession`, `RangeEditor`, `StitchFlags`, `Stitched`, plus `policy.*`.

Two things are *never* in the state: `Bitmap` and `Context`. `EditorState` carries
`@StringRes Int` ids and `ScreenListRow` only; the pixels live in `EditorViewModel`
(`editableScreens: List<EditableScreen>`) and `EditableScreen` (`longshot/app/src/main/kotlin/dev/longshot/ui/EditableScreen.kt`).

---

## 2. Key Data Flow (shipping path)

```
Photo picker (StitchActivity.pickLauncher: PickMultipleVisualMedia(MAX_PICKS))
        │  uris
        ▼
StitchActivity.stitchPicked()
        │  IO: readMeta() -- DISPLAY_NAME, DATE_TAKEN/DATE_ADDED, header Size
        │  DecodeBudget.plan() -- one power-of-two sample factor (header-only)
        │  IO: decodeSampled() -> Bitmap -> EditableScreen(keep = KeepRange.FULL)
        ▼
EditorViewModel.load(screens, topInsetPx = statusBarHeightPx())
        │  CaptureSession.prepare(...) -- sort chronologically, then cap at 5
        │  Default: RangeEditor(frames), restoreChromeInOutput = true, ed.seed(topInset)
        ▼
RangeEditor.recompute() ──► TolerantStitcher.stitch() / pair()
        │      ChromeDetector.detect(live,...) only inside seed()
        │      per pair: TolerantStitcher.pair -> OverlapMatcher.match
        │                -> ChromeDetector is NOT re-run; ranges come from `seed`
        │      compose() -> Stitched + TolerantResult (pairs, flags, rowsPerScreen)
        ▼
EditResult { result, cropBreaksOverlap, firstBrokenScreen, liveScreenIndices,
             chrome, bottomUnmeasured }
        ▼
EditorViewModel._state : EditorState  ──►  EditorScreen (Compose)
        │      EditResult -> derived getters: exportBlocked / exportNeedsConfirm / flags
        │      recompute() also runs ContentPolicyGate.evaluate -> PolicyDecision
        ▼
Export: EditorScreen preview (PreviewPurpose.EXPORT) -> confirmExport() -> onExport
        -> StitchActivity.export() -- SAF ACTION_CREATE_DOCUMENT, image/png
        -> IO writeTo(uri) -> publishToGallery() -> MediaScannerConnection.scanFile / toast
```

`core/ContractKeys.kt` remains as the canonical vocabulary and image-limit source
(`MIN_IMAGES = 2`, `MAX_IMAGES = 5`; `EditorViewModel.MIN_PICKS` reads `MIN_IMAGES`).
The `StitchResult` / `PairDiagnostic` / `ContractMapping` types were deleted as
dead code: they had no production caller (`StitchFlags` and `PairResult` are what
the shipping path uses), so `ContractKeysTest` (18 tests) was removed with them.

`PostSession.stitch` is a **separate, core-tested API** (order/consense/compose with
`LongComposer`). The app does **not** call `PostSession.stitch`; it uses
`RangeEditor` → `TolerantStitcher`. `PostSession.MAX_SCREENS` is what the app imports
from `PostSession` (`EditorViewModel.MAX_PICKS`, `EditorState.atCap`,
`EditorScreen`). Keep that in mind when changing one path: they share
`OverlapMatcher` and `ChromeDetector` but compose in different classes.

---

## 3. State Management

### 3.1 `EditorState` (pure data) vs `EditorViewModel`

| File | Role |
|---|---|
| `longshot/app/src/main/kotlin/dev/longshot/ui/EditorState.kt` | `data class EditorState` + `enum PreviewPurpose` + `data class ScreenListRow`. **No `android.*` imports**, only `@StringRes` from `androidx.annotation`. All decisions are derived properties: `exportBlocked`, `exportNeedsConfirm`, `exportBlockedReason`, `rejectedByPolicy`, `truncationNotice`, `atCap`, `canRemove`, `bottomUnmeasured`. |
| `longshot/app/src/main/kotlin/dev/longshot/ui/EditorViewModel.kt` | `ViewModel` with `_state: MutableStateFlow<EditorState>` exposed as `StateFlow<EditorState> state`. Owns `RangeEditor`, `frames: List<Frame>`, `editableScreens: List<EditableScreen>` (bitmaps), the `ContentPolicyGate`, and launches all work via `viewModelScope`. |
| `longshot/app/src/main/kotlin/dev/longshot/ui/EditableScreen.kt` | One screen + its `Bitmap` + `keep: KeepRange`; `toRow()` projects to the bitmap-free `ScreenListRow`. |

**Why the split:** the state file is what a test or a reader reasons about without
a device; the ViewModel is what touches `Bitmap`, `Log` and coroutines. `EditorState`
carries `topCrop`, `bottomCrop`, `firstScreenRows`, `screenRows` so the sliders are
bound to state, not to ViewModel reads.

### 3.2 `PreviewPurpose` — one zoom component, two entry points

- `PreviewPurpose.EXPORT`: opened by the Export button (`EditorViewModel.startExportPreview()`); bottom button is "Confirm & Export", calls `confirmExport()` which returns `Stitched?` only when `preview == EXPORT` and clears `preview` before SAF opens.
- `PreviewPurpose.INSPECT`: opened by tapping the thumbnail (`startInspectPreview()`); read-only, bottom button closes; `confirmExport()` returns null.

The flag lives in the ViewModel state so rotation keeps the user in the same
view; `EditorScreen` checks `state.preview != null && stitched != null` and renders
`ExportPreviewScreen(...)` **instead of** the editor.

### 3.3 State fields worth knowing

`EditorState.result: EditResult?` is the single source for flags, crop warnings and
`chrome`. `droppedByCap` is persistent state (banner), not a toast.
`seamError: SeamError?` is the blocking dialog payload; `seamUnresolved` stays
true after `dismissSeamError()` so export remains blocked until the next
`recompute()` re-derives `SeamError.from(result)`.

---

## 4. Crop UX Architecture

The two controls the user sees are `CropSlider` composables in
`longshot/app/src/main/kotlin/dev/longshot/ui/EditorScreen.kt`, driven by state:

| Control | State | ViewModel | `RangeEditor` | Effect |
|---|---|---|---|---|
| Top (first screen) | `state.topCrop` (max `firstScreenRows − bottomCrop − 1`) | `setTopCrop(rows)` | `setTopCrop(rows)` | writes `ranges[firstLiveIndex].top` only |
| Bottom (last screen, applies to all) | `state.bottomCrop` (max `screenRows − topCrop − 1`) | `setBottomCrop(rows)` | `setBottomCrop(rows)` | writes `ranges[i].bottom` for **every live frame**, clamped to `min(height − top − 1)` |

Details that matter when modifying:

- **Propagation lives in `RangeEditor.setBottomCrop`**, not in the UI. All frames get
  the same value because the floating composer is redrawn at the same screen rows
  on each capture. **Do not move it into the composable or the ViewModel** — the editor
  is tested directly (`RangeEditorTest`: `the bottom crop is applied to every screen`;
  it fails if propagation is removed — verified by reverting it).
- `syncKeeps()` in the ViewModel copies `ed.rangeOf(i)` back onto `editableScreens`
  so a reload keeps the crop.
- The bottom slider turns red when `state.result?.cropBreaksOverlap == true` and the
  error text `crop_breaks_overlap` is shown; `exportBlocked` is derived separately
  from `seamUnresolved`, so a broken overlap also blocks the export via the seam path.
- `EditorState.bottomUnmeasured` (`result?.bottomUnmeasured == true`) drives the
  advisory banner `bottom_ui_hint`; it is **not** a gate. See §6.
- `CropSlider` uses `Slider` with `valueRange = 0f..max`, `onValueChange = { viewModel.setX(it) }`,
  `enabled = !state.busy`. A slider rather than a drag-line on the image because the
  preview is `ContentScale.Fit`-scaled; a finger delta is not a source row.
- `restoreChromeInOutput = true` is set only in `EditorViewModel.load` (line 101);
  `RangeEditor.recompute()` then calls `restoreChrome(...)` to re-attach the first
  screen's `top` rows and the last screen's `bottom` rows **after** stitching. On a
  later `reloadFrames` (reorder/move) the flag is left `false` in the fresh `RangeEditor`
  — noted here so a fix to restore behaviour knows where to look.

---

## 5. Threading & Concurrency

Nothing in `:core` touches threads except the `suspend` policy interface.

| Work | Where | Dispatcher |
|---|---|---|
| Bitmap ↔ Frame conversion, `RangeEditor` creation/seed | `EditorViewModel.load`, `reloadFrames` | `Dispatchers.Default` (`withContext`) |
| Stitch / recompute (`ed.recompute()`), policy `gate.evaluate` | `EditorViewModel.recompute` | `Dispatchers.Default` |
| Read MediaStore metadata, decode bitmaps, decode-sample headers | `StitchActivity.stitchPicked` / `readMeta` / `decodeSampled` | `Dispatchers.IO` |
| Write SAF document | `StitchActivity.exportLauncher` callback | `Dispatchers.IO` |
| MediaScanner callback | `StitchActivity.publishToGallery` | binder thread; toast posted with `runOnUiThread` |
| State mutations | `EditorViewModel` | main confirmer via `viewModelScope.launch` (default Main) |
| Compose preview bitmap | `EditorScreen` `remember(previewKey) { PreviewBitmaps.of(...) }` | **main thread, blocking** (comment: bitmap alloc is fast relative to the stitch) |

Loading state: `EditorState.busy` (the field is named `busy`, not `isStitching`).
`load()` and `reloadFrames()` set it `true` before the Default-dispatcher frame
work and `false` after; `recompute()` does not touch it. `EditorScreen` reads
`state.busy` to disable the pick button and the sliders.
`recompute()` is serialised by `viewModelScope` launches; overlapping
`setTopCrop`/`setBottomCrop` calls each launch a recompute and the last one wins.

No injected dispatcher: `EditorFlowE2ETest` runs the **real** `EditorViewModel`
under Robolectric (`@RunWith(AndroidJUnit4::class)`, `@Config(sdk = [34])`),
redirects `Dispatchers.Main` to `UnconfinedTestDispatcher`, and awaits state
because `withContext(Dispatchers.Default)` cannot be advanced by a test scheduler.
`Threading` is therefore a test constraint as well as a runtime one.

---

## 6. Error & Policy Gate

### 6.1 `ContentPolicyGate` (`core/policy/ContentPolicy.kt`)

`suspend fun evaluate(page: PolicyPage): PolicyDecision`. Order of rules:

1. Each `ContentPolicy.check(page)` runs in sequence; a thrown exception is caught and recorded as `PolicyResult.Unavailable(className)` (class name only, never the message, so OCR text cannot leak); `CancellationException` is rethrown.
2. Any `Rejected(reason)` → `PolicyDecision.allowed = false`.
3. No rejection and at least one `Unavailable` → `allowed = true`, `decision.unavailable` non-empty.

`PolicyResult` has three states: `Allowed`, `Rejected(reason)`, `Unavailable(error)`.
`MissingCheckerPolicy` reports **Unavailable** (not Rejected); `NoopContentPolicy`
reports Allowed. `PolicyDecision.unavailable` / `.rejections` are the lists the UI
reads. The ViewModel configures `ContentPolicyGate(policies = [NoopContentPolicy(),
MissingCheckerPolicy("content_checker", "checker_not_bundled")], onLog = { Log.i(TAG, it) })`.

### 6.2 How errors block export

All in `EditorState` (`longshot/app/src/main/kotlin/dev/longshot/ui/EditorState.kt`):

| Property | True when |
|---|---|
| `rejectedByPolicy` | any policy returned `Rejected` |
| `seamUnresolved` | set by `EditorViewModel.recompute()` as `SeamError.from(result) != null`; cleared only by a later recompute |
| `exportBlocked` | `seamUnresolved || rejectedByPolicy` |
| `exportBlockedReason` | `@StringRes`: `export_blocked` if policy, `export_blocked_seam` if seam, else 0 |
| `exportNeedsConfirm` | any failure flag (`flags.anyFailure`) or an unavailable checker not overridden → requires `confirmPolicy()` |

`SeamError.from(result)` (`longshot/app/src/main/kotlin/dev/longshot/ui/SeamError.kt`)
picks the first pair that is not `Ok`; if `pair.match.reason` starts with
`complex_seam_unmatchable`, it returns the distinguished "complex seam" message
(`R.string.seam_reason_complex`, `isComplexSeam = true`), otherwise it maps the
`PairStatus` to a `(reasonRes, recoveryRes)` pair. The dialog in `EditorScreen` is
blocking (`onDismissRequest` empty); "Reselect" calls `resetSession()` + `onReselect`,
"Dismiss" keeps export blocked.

### 6.3 Banners and hints

| UI element | Source | Blocking? |
|---|---|---|
| `truncationNotice` card | `EditorState.truncationNotice` (`droppedByCap > 0`) | No (export allowed; image marked in pixels) |
| `bottom_ui_hint` card | `EditorState.bottomUnmeasured` (`EditResult.bottomUnmeasured`, from `seededChrome.bottom == 0 && liveFrames.size >= 2`) | **No** — advisory, points at the Bottom slider |
| `FlagsBanner` (`CropEditorUi.kt`) | `state.flags.activeKeys()` + optional `onConfirm` for `exportNeedsConfirm` | only via `exportNeedsConfirm` confirmation |
| Seam `AlertDialog` | `state.seamError` | Yes (via `seamUnresolved`) |
| Crop-break warning | `state.result?.cropBreaksOverlap` (red slider + `crop_breaks_overlap` text) | indirectly via the seam status of the broken pair |

The known limitation behind `bottom_ui_hint`: `ChromeDetector.detect()` returns 0
when frames disagree about the bottom bar (the floating composer), and the engine
then refuses to crop. It never guesses. Per-frame edge-density detection was
attempted and **removed**; no `detectPerFrame`, `@ExperimentalChromeDetection`
or `@Ignore` exists in the tree. The limitation is pinned by a characterization
test (`ChromeDetectorTest` `the floating composer is not measured`): if
`detect(...).bottom` ever becomes non-zero for a redrawn composer pair, the
"refuses to guess" contract is invalidated and it must be re-validated on device
before shipping that change. See `docs/ALGORITHM.md` §6.

---

## 7. Testing Strategy

### 7.1 Inventory — 201 tests, 2 Gradle tasks skipped, no `@Ignore`

| Module | Files | `@Test` |
|---|---|---|
| `:core` | `longshot/core/src/test/kotlin/dev/longshot/core/*.kt` | **170** |
| `:app` | `longshot/app/src/test/kotlin/dev/longshot/ui/*.kt` | **31** |

`:core` per file (170): `SyntheticHarnessTest` 18, `FunctionalChecklistTest` 16, `TolerantStitcherTest` 16, `RangeEditorTest` 15,
`FormalEdgeCaseTest` 11, `IdentityGateTest` 11, `LongComposerTest` 11,
`OverlapMatcherTest` 10, `PostSessionTest` 10, `FallbackMatcherTest` 7,
`CaptureSessionTest` 7, `ContentPolicyGateTest` 7, `DecodeBudgetTest` 7,
`CaptureOrderTest` 6, `ChromeDetectorTest` 7, `PlannerTest` 6,
`GoldenRealCaptureTest` 5.

`:app` (31): `EditorFlowE2ETest` 9 (Robolectric), `StringResourceParityTest` 9,
`SeamErrorTest` 8, `EditorStatePurityTest` 5.

CI: `.github/workflows/build-longshot.yml` runs `gradle assembleRelease` for `v*`
tags and `gradle assembleDebug` for branches; **`longshot/app/build.gradle.kts`
hooks `:core:test` and `:app:testDebugUnitTest` into `assembleDebug` and
`assembleRelease`** (`tasks.matching { ... }.configureEach { dependsOn(...) }`).
CI reads `BUILD SUCCESSFUL`, 201 PASSED, 0 FAILED; the only SKIPPED lines are Gradle's
`checkKotlinGradlePluginConfigurationErrors` task markers for `:core` and `:app`.

### 7.2 What each layer proves

| Layer | Files | What it proves |
|---|---|---|
| Geometry & matcher | `OverlapMatcherTest`, `FallbackMatcherTest`, `IdentityGateTest`, `SyntheticHarnessTest` | exact shift recovery on known fixtures; hint invariance; identity separation; branch coverage map per `PairStatus` |
| Composition | `LongComposerTest`, `TolerantStitcherTest` | rows-per-frame geometry, seam positions, separators, truncation marker burn-in |
| Session rules | `PostSessionTest`, `CaptureOrderTest`, `CaptureSessionTest`, `PlannerTest`, `DecodeBudgetTest`, `ContentPolicyGateTest` | ordering-then-cap, power-of-two budget, policy tri-state, canonical key vocabulary |
| Editor rules | `RangeEditorTest` (15) | seeding, manual edits never overwritten, `cropBreaksOverlap` for all three broken statuses, top crop only first frame, bottom crop every frame, clamping |
| Edge / formal | `FormalEdgeCaseTest` | hint invariance over a dense grid, undefined-domain / ink-free overlap, blank pair, single frame throws `"Need at least 2 frames to stitch"`, marker geometry |
| Real capture | `GoldenRealCaptureTest` | fixtures `pair_a/b.gray.gz`; true shifts within 2 px, reply box found, composed height |
| App state machine (pure JVM) | `EditorStatePurityTest`, `StringResourceParityTest`, `SeamErrorTest` | no `android.*` in the state files; EN/ZH key + placeholder parity; every `PairStatus` maps to a distinct reason/recovery |
| App flow (Robolectric) | `EditorFlowE2ETest` | the **real** `EditorViewModel` through load / pick limits / preview / export-block / reset; assertions read `vm.state.value` and its derived getters, not copied arithmetic |

### 7.3 Mutation-check philosophy

Two kinds of check are expected for every test that claims to guard a bug:

1. **Revert the fix and run the test.** It must fail. Done for the two notable
   ones: `RangeEditorTest.a suspected missing screen also blocks the stitch` was
   initially written with a 300-row crop whose other pair was `OverlapTooSmall`,
   so it stayed green with the fix removed; it was rewritten with a 100-row crop
   where *both* pairs are `SuspectedMissingScreen`. Likewise
   `the bottom crop is applied to every screen` fails when the propagation loop in
   `RangeEditor.setBottomCrop` is reduced to the last frame.
2. **Assert the fixture actually produces the state the test is about.** Several
   tests assert the precondition (e.g. statuses contain only the target status)
   or are phrased as "fixture must produce only X, or this regression test guards
   nothing".

There is **no `@Ignore`** test in the tree, and no test is disabled by Gradle.
Tests that cannot be satisfied honestly were not kept as passing: the dynamic
nav-bar / per-frame case was resolved by *removing* the detector API and writing
the limitation down (`docs/ALGORITHM.md` §6), not by ignoring a test that could
not pass. If a future change reintroduces `@Ignore`, that is a signal the
underlying contract is unresolved, not an outcome to keep.

### 7.4 CI gate

`assembleDebug` (branch pushes) and `assembleRelease` (tag `v*`) both depend on
`:core:test` and `:app:testDebugUnitTest`. A failing unit test fails the build, so
a green `build-longshot` run means the pure-JVM algorithm and the app's unit tests
passed; the `build` job needs no secrets, the `release` job uses four keystore
secrets (`RELEASE_KEYSTORE_BASE64`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`,
`RELEASE_KEY_PASSWORD`) and publishes `LongShot-v<version>-release.apk` with
`RELEASE_NOTES_v<version>.md`.
