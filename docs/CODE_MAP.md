# CODE_MAP — LongShot

Read this instead of the source. Two modules, one rule: **`core` never imports `android.*`.**

| Module | Path | Purpose | Runs on |
|---|---|---|---|
| `core` | `longshot/core/` | Pure-Kotlin stitching engine + policy gate | JVM tests, then device |
| `app` | `longshot/app/` | Compose UI, ViewModel, photo picker, SAF export | Device only |

Critical constants (only numbers that matter architecturally):

| Constant | Value | Where | Meaning |
|---|---|---|---|
| `PostSession.MAX_SCREENS` | **5** | `core/PostSession.kt` | Hard product cap. Marker burned into pixels past it. |
| `ContractKeys.MIN_IMAGES` | **2** | `core/ContractKeys.kt` | Floor. A single frame is not a stitch. |
| `CoreConfig.maxOutputHeight` | 32 000 | `core/CoreConfig.kt` | Pixel ceiling for the composed canvas. |
| `TruncationMarker.HEIGHT` | 96 | `core/TruncationMarker.kt` | Height of the burned-in "TRUNCATED" bar. |
| `Separator.HEIGHT` | 24 | `core/TolerantStitcher.kt` | Grey notch bar inserted where a pair was kept whole. **Not** the truncation marker. |

---

## 1. `core` — pure algorithms

### Entry points

| File | Responsibility | Key types | Depends on |
|---|---|---|---|
| `core/PostSession.kt` | Shipping entry point: order shots, detect chrome, match pairs, compose. | `Shot`, `SessionResult`, `StopReason`, `PostSession` | ChromeDetector, OverlapMatcher, Planner, LongComposer |
| `core/RangeEditor.kt` | Interactive path: user crop ranges, remove/restore screens, recompute. | `RangeEditor`, `EditResult` | ChromeDetector, TolerantStitcher, KeepRange |

> **Two compose paths exist and must both be kept in sync:**
> `PostSession` → `OverlapMatcher` + `LongComposer` (unattended flow)
> `RangeEditor` → `TolerantStitcher` (editor flow)
> Any change to chrome handling has to be applied to **both**.

### Alignment

| File | Responsibility | Key types | Depends on |
|---|---|---|---|
| `core/OverlapMatcher.kt` | Decides whether two frames align: per-row MAE (2D) with a row-variance profile (1D) fallback. | `Match`, `MatchStrategy`, `OverlapMatcher` | MatchSignals, ShiftScanner, CoreConfig |
| `core/MatchSignals.kt` | Internal signal extraction: row-variance profile, edge energy, downsampling. | `MatchSignals` (internal) | Frame |
| `core/ShiftScanner.kt` | Internal candidate-shift search + winner selection. | `ShiftScanner` (internal) | MatchSignals |
| `core/AlignmentProposer.kt` | Proposes the shift at which identity is evaluated; excludes vacuous shifts. | `AlignmentProposer`, `Candidate`, `Result` | Frame |
| `core/IdentityScore.kt` | "Same content at this shift?" measured on ink only; blank-blank never scores. | `IdentityScore`, `Result` | AlignmentProposer |

### Chrome (dynamic UI)

| File | Responsibility | Key types | Depends on |
|---|---|---|---|
| `core/ChromeDetector.kt` | Measures pinned UI rows (status bar, reply box, nav bar) that do not move between frames. | `Chrome`, `ChromeDetector` | CoreConfig, Frame |

**Per-frame detection exists (`detectPerFrame`) — this is the Task B change.** The X bottom nav bar hides during scroll, so frame 1 may carry reply-box + nav (180 rows) while frame 2 carries only the reply box (80 rows). A session-wide consensus is wrong by construction: it over-crops short frames or under-crops tall ones, and an under-crop duplicates the bar into a seam.

| API | Returns | Use |
|---|---|---|
| `detect(frames, cfg, declaredTop)` | one `Chrome` | Session consensus (legacy) |
| `detectPerFrame(frames, cfg, declaredTop)` | `List<Chrome>` | **One entry per frame — the correct one for dynamic bars** |

`top` is *declared* from window insets (pixels cannot find it: the clock ticks). `bottom` is *measured* from that frame's own edge.

### Composition

| File | Responsibility | Key types | Depends on |
|---|---|---|---|
| `core/LongComposer.kt` | Writes aligned rows into one tall canvas with correct seam geometry. | `Stitched`, `LongComposer` | Frame, Match, Chrome, TruncationMarker |
| `core/TolerantStitcher.kt` | Editor-path composition that never crops on an untrusted match: keeps the screen whole and flags it. | `TolerantStitcher`, `TolerantResult`, `Seam`, `Separator` | OverlapMatcher, KeepRange, Chrome, TruncationMarker |
| `core/TruncationMarker.kt` | Burns "TRUNCATED AT N SCREENS" into the pixels (5×7 bitmap font, no Android types). | `TruncationMarker`, `Bar` | — |

`LongComposer.compose` has **two overloads**: single `Chrome` (legacy) and `List<Chrome>` (**per-frame**, Task B). First frame keeps its top, cuts its own bottom; middle frames cut their own top+bottom; the last frame of an untruncated run keeps its bottom.

### Data model & config

| File | Responsibility | Key types | Depends on |
|---|---|---|---|
| `core/Frame.kt` | Grayscale row-major image buffer (one channel, not ARGB). | `Frame`, `crop`, `row`, `fromArgb` | — |
| `core/KeepRange.kt` | Per-screen crop range + the classification vocabulary for a pair. | `KeepRange`, `PairStatus`, `PairResult`, `StitchFlags` | — |
| `core/CoreConfig.kt` | Every tunable threshold in one place, as fractions not absolutes. | `CoreConfig` | — |
| `core/StitchResult.kt` | Result of a tolerant stitch: text, rows, flags, per-pair diagnostics. | `StitchResult`, `PairDiagnostic` | KeepRange |
| `core/ContractKeys.kt` | Stable English keys for logs/metadata + blocking-set mapping. | `ContractKeys`, `ContractMapping` | — |

### Ingestion utilities

| File | Responsibility | Key types | Depends on |
|---|---|---|---|
| `core/CaptureOrder.kt` | Sort picks chronologically **then** cap at 5 (order matters: capping first keeps the wrong five). | `CaptureOrder`, `CaptureSession`, `Prepared` | — |
| `core/DecodeBudget.kt` | OOM guard: read headers first, pick one power-of-two sample factor for the whole session. | `DecodeBudget`, `Size`, `Plan` | — |
| `core/Planner.kt` | Predicts whether a scroll plan can reach the end within the cap. | `Planner`, `CapturePlan` | CoreConfig |

### Policy

| File | Responsibility | Key types | Depends on |
|---|---|---|---|
| `core/policy/ContentPolicy.kt` | Local, fail-open content gate. Missing checker ⇒ `Unavailable` (confirm once), `Rejected` ⇒ hard block. | `ContentPolicy`, `PolicyResult`, `PolicyPage`, `PolicyDecision`, `ContentPolicyGate`, `NoopContentPolicy`, `MissingCheckerPolicy`, `ScreenBudgetPolicy` | — |

---

## 2. `app` — UI layer only

| File | Responsibility | Key types | Depends on |
|---|---|---|---|
| `app/.../StitchActivity.kt` | Activity shell: photo picker, decode, launch editor, SAF export, MediaScanner. | `StitchActivity` | EditorViewModel, EditorScreen, DecodeBudget |
| `app/.../EditorViewModel.kt` | **Logic only.** Drives sort→cap→stitch→recompute; owns the Bitmaps and coroutines. | `EditorViewModel` | EditorState, RangeEditor, PostSession, ContentPolicyGate |
| `app/.../EditorState.kt` | **Zero `android.*`.** State + every derived gate (`exportBlocked`, `exportNeedsConfirm`). | `EditorState`, `ScreenListRow`, `PreviewPurpose` | core (EditResult, StitchFlags, PolicyDecision) |
| `app/.../EditorScreen.kt` | Compose editor + the shared full-screen zoom view (1–8×, two entry modes). | `EditorScreen`, `ExportPreviewScreen`, `PreviewBitmaps` | EditorState, EditorViewModel |
| `app/.../EditableScreen.kt` | One screen + its Bitmap + keep range; `toRow()` projects to the bitmap-free state. | `EditableScreen` | Frame, KeepRange, ScreenListRow |
| `app/.../SeamError.kt` | Blocking dialog payload: which pair failed, why, and the recovery action. | `SeamError` | PairStatus, R.string ids |
| `app/.../CropEditorUi.kt` | Reusable Compose pieces: screen row, flags banner. | `ScreenRow` (composable), `FlagsBanner` | EditorState types |

> **Naming trap:** `ScreenRow` is a *composable* in `CropEditorUi.kt`; `ScreenListRow` is the *data class* in `EditorState.kt`. They are different things.

Separation rule that is enforced by a test (`EditorStatePurityTest`): `EditorState.kt` and `SeamError.kt` must contain **no `android.*` imports**. Bitmaps live only in `EditorViewModel` / `EditableScreen`.

---

## 3. Data Flow

### Unattended path (PostSession — the shipping one)

```
SAF/picker URIs
   │  picker: PickMultipleVisualMedia(5)         [StitchActivity]
   ▼
DecodeBudget.plan(headers) ──► one power-of-two sample factor      [DecodeBudget]
   ▼
Bitmap per shot → Frame.fromArgb()                                [Frame]
   ▼
CaptureOrder / CaptureSession.prepare()  ── sort chronologically ──► cap at MAX_SCREENS=5
   ▼
ChromeDetector.detectPerFrame() ──► List<Chrome>, one per frame    [ChromeDetector]
   │      top  = declared window inset
   │      bottom = THIS frame's own static run  ← dynamic nav bar
   ▼
OverlapMatcher.match(prev, next, skipTop, skipBottom) ──► Match per pair
   │      2D MAE first, 1D row-variance fallback, refuses when neither decides
   ▼
LongComposer.compose(frames, matches, chromePerFrame) ──► Stitched
   │      first: keep top, cut own bottom
   │      middle: cut own top + own bottom
   │      last (untruncated): keep bottom
   │      truncated: burn TruncationMarker (96 rows)
   ▼
SessionResult { stitched, matches, chrome, truncated, stoppedBy }
   ▼
SAF CreateDocument("image/png") → MediaScanner,
   success message emitted from the scanner callback
```

### Editor path (RangeEditor — interactive crops)

```
EditableScreen (Bitmap + KeepRange)         [app]
   ▼
RangeEditor.seed(topInset)  ── ChromeDetector.detect() seeds bottom crop
   ▼
user move/remove/nudge → RangeEditor.recompute()
   ▼
TolerantStitcher.stitch(frames, ranges)     [core]
   │      accepted pair → contributes `shift` new rows
   │      rejected pair → kept WHOLE + flagged (never a silent hole)
   ▼
EditResult { result, cropBreaksOverlap, liveScreenIndices }   [RangeEditor]
   ▼
EditorViewModel.recompute() ──► EditorState (seamError, seamUnresolved, flags)
   ▼
EditorScreen: blocking seam dialog / full-screen preview / export gate
```

### Where the export gate lives

`EditorState` derives every decision; the UI only reads it:

| Property | Rule | Rendered as |
|---|---|---|
| `exportBlocked` | `seamUnresolved \|\| rejectedByPolicy` | Export button disabled |
| `exportBlockedReason` | policy ⇒ `export_blocked`; seam ⇒ `export_blocked_seam` | Button label names the real cause |
| `exportNeedsConfirm` | any failure flag, or an unavailable checker not yet overridden | "I understand — export anyway" |
| `truncationNotice` | `(MAX_SCREENS, droppedByCap)` | Persistent banner, never a toast |

---

## 4. Test surface

| Suite | Location | Count | Proves |
|---|---|---|---|
| `core` | `core/src/test/kotlin/` | 183 | Algorithms, geometry, ordering, budget, chrome, policy |
| `app` | `app/src/test/kotlin/` | 31 | Real `EditorViewModel` under Robolectric, string parity, state purity |
| **Total** | — | **214** (3 skipped by design) | Gated on every CI run |

Notable guards: `FormalEdgeCaseTest` (hint invariance over a dense grid, undefined-domain, blank-platform, truncation burn-in), `EditorStatePurityTest` (asserts no `android.*` in the state files), `StringResourceParityTest` (EN/ZH key + placeholder parity).

---

## 5. Task B — per-frame chrome: NOT in production, isolated as experimental

The X nav bar hides while scrolling, so a frame's bottom inset genuinely varies.
That is a real problem — but the pixel heuristic built for it does not work on
real captures, so **`PostSession` measures chrome once for the session**.

| File | What it does now | State |
|---|---|---|
| `core/PostSession.kt` | Calls **`ChromeDetector.detect()`** (consensus, pinned rows). The per-frame list is filled with that one value so the `LongComposer` overload and the `SessionResult` shape stay usable | **consensus — production** |
| `core/ChromeDetector.kt` | `detectPerFrame()` measures each frame by pinned rows **plus** horizontal edge density | **`@ExperimentalChromeDetection` — not wired** |
| `core/LongComposer.kt` | `compose(..., chromePerFrame: List<Chrome>)` overload exists and is used, fed uniform values | available, not per-frame |
| `core/RangeEditor.kt` | Consensus measurement, plus `cropBreaksOverlap` honouring `SuspectedMissingScreen` | **production** |
| `core/ChromeDetectorTest.kt` | 120 static bar, blank post, no-chrome, paragraph-gap; dynamic 180/80 recorded as `@Ignore` | done |

### Why it was pulled from production

**Verified on a physical device** (Redmi K30S Ultra / LineageOS 23.2, real X post
in dark mode): after picking three screenshots, both the bottom nav bar and the
"只有部分账号可以回复" reply box **survived into the stitched output**.

Root cause is a fixture/reality mismatch, not a tuning miss:

| | Synthetic fixture | Real X, dark mode |
|---|---|---|
| Background | light | near-black |
| Bar icons | high contrast | low contrast |
| Edge energy in bar | strong | weak |

The edge threshold was calibrated on the left column. On the right column the bar
looks like page paper, so it is never detected.

The consensus pass keys on "rows identical between frames", which a dark bar
satisfies exactly as well as a light one — which is why v1.0.0 worked.

### What is needed to finish it

Either semantic UI data (an `AccessibilityService` node tree saying which region
is UI) or an edge threshold calibrated on real dark-mode captures. Neither is a
threshold tweak; both need on-device capture data the project does not yet have.

Two further limits remain regardless, both measured:

- A bar's flat opening rows and a paragraph's blank gap are pixel-identical (12
  blank rows flush above the reply box read as part of it: 92 rows for an 80-row
  bar). Dither raises the gap's edge energy only to 409 against a threshold of 3349.
- `PostSession` and `RangeEditor` are **two** compose paths; any future chrome
  change must keep both consistent.

### Fixture complexity removed

| Removed | Why |
|---|---|
| `navBarRows` parameter + `navBarValue()` | Existed only to force the 180/80 case, now formally deferred |
| Anti-aliased glyph text + rewritten line/gap cursor | Changed page layout enough to break unrelated match tests (2px scale, crop seam) |

One realism fix was kept: the pinned bottom bar carries structure on every row
(previously it opened with 6 perfectly flat rows), with amplitude kept below text
level so it cannot poison the detector's text-level quartile.
