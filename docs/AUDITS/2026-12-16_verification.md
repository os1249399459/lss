# Verification — external audit of `docs/ALGORITHM.md` and `docs/ARCHITECTURE.md`

Date: 2026-12-16 · Verified at commit `088dc5b` (v1.1.0) · Read-only pass; no code
or docs changed by the verification itself.

## Context

An external design audit reviewed `docs/ALGORITHM.md` and `docs/ARCHITECTURE.md`
**without source access**. It reported 9 behaviour-affecting issues, 10 doc
contradictions and 3 systemic patterns; most were marked `[verify]` because the
auditor could not confirm them without reading code. This document records the
audit's items against the source, the verdict for each (CONFIRMED / REFUTED /
PARTIAL), and the fix/no-fix decision for v1.1.0.

Evidence lines are in `longshot/core/src/main/kotlin/dev/longshot/core/` unless
the path is given in full.

---

## 1. Auditor's items — verdicts

| # | Audit item | Verdict | Evidence | Severity |
|---|---|---|---|---|
| 1 | `TolerantStitcher.pair(...)` rules 5 and 7 unreachable; rule 6 uses only `probe.bestMae` | **CONFIRMED** | `TolerantStitcher.kt:105-121`. Rule 5 (`:116`) requires `match.accepted && !match.reliable`; `Match.reliable = accepted && !ambiguous` (`OverlapMatcher.kt:41`) and the only `accepted = true` sites both set `ambiguous = false` (`OverlapMatcher.kt:210,217`, `:390,397`), so the condition is unsatisfiable. Rule 7 `else` (`TolerantStitcher.kt:120`): `probeSharedRows` yields finite `bestMae` only with `bestRows >= 1` (`TolerantStitcher.kt:379-392`); `bestMae <= maxMae` is caught by rule 4 (`:113`), `> maxMae` (including `+∞`) by rule 6 (`:119`), so `else` is unreachable. Rule 6 is literally `probe.bestMae > cfg.maxMae` (`:119`). | **High** |
| 2 | `SeamError.from(result)` filters benign statuses (`DuplicateFrame` / `LowTexture`) | **REFUTED** | `SeamError.kt:50-95`: the function takes **any** non-`Ok` pair. `DuplicateFrame` (`:79`) and `LowTexture` (`:81`) each map to their own reason/recovery and return a `SeamError`. `SeamErrorTest.kt:86-99` asserts all six failing statuses block export. What the audit got right downstream: `LowTexture` therefore **does** block export, which contradicts `ContractKeys.kt:75-80` ("Never blocking on its own") and `ContractKeys.kt:110-111` ("Low texture is excluded too") while `LOW_TEXTURE` is in `BLOCKING` (`ContractKeys.kt:113-119`). | Medium (doc/comment contradiction; product behaviour is the block) |
| 3 | `OverlapMatcher` §2.4: what is `second`? Is `ScanResult.rival` consumed anywhere? | **PARTIAL** | `second = refined.getOrNull(1)` — the second-best **full-resolution refined** 2D candidate (`OverlapMatcher.kt:154-167`), not a coarse rival. `ScanResult.rival` **is** consumed — in the 1D fallback (`OverlapMatcher.kt:293-303`, `ratioAmbiguous`/`epsilonAmbiguous`). In the 2D path it is only interpolated into the diagnostic string (`:182`, `"ambiguous(second/best=…)".format(scan.rivalRatio())` — the label says `second/best` but the number is the rival ratio). `ScanResult.isAmbiguous` (`ShiftScanner.kt:107`) has no caller. `Match.ambiguous` is `false` at every construction site (`OverlapMatcher.kt:47,217,397,545`). | Low |
| 4 | `EditorViewModel.recompute`: job cancellation / generation check / `busy` around recompute | **CONFIRMED** | `EditorViewModel.kt:296-329`: plain `suspend fun`; `withContext(Dispatchers.Default)` at `:298-306`; state write at `:316-328`. No `Job` field, no `cancel()`, no generation/epoch token. `busy` is set only in `load` (`:72,:113`) and `reloadFrames` (`:285,:291`) — never by `recompute`. `resetSession()` (`:230-235`) nulls `editor`/`frames`, but an in-flight `recompute` already captured `ed` at `:297` and will still write `_state.value.copy(...)` at `:316` when it resumes — **state resurrection after reset**. Overlapping `setTopCrop`/`setBottomCrop` launches (`:154,:163,:187,:200`) each run a recompute; completion order decides which wins. `ARCHITECTURE.md:163-164` claims "serialised by `viewModelScope` launches … the last one wins" — false. | **High** |
| 5 | `TolerantStitcher.scaleToWidth` + `Stitched.data`: upscale possible? bytes or ints? | **CONFIRMED** | `scaleToWidth` (`TolerantStitcher.kt:408-420`): `sx = (x.toLong() * f.width / width).toInt().coerceIn(0, f.width - 1)` — when `width > f.width` destination columns duplicate source columns, i.e. nearest-neighbour **upscale**; `scaleToCommonWidth` (`:402-405`) picks `maxOf(a.width, b.width)`, so the narrower frame is upscaled — and `stitch` normalises every frame to `used[0].width` (`:182`), so a later narrower frame is upscaled too. `Stitched.data` is `ByteArray` (`LongComposer.kt:11`), one unsigned byte per pixel via `.toInt() and 0xFF` — not ints. | Low |
| 6 | `ChromeDetector.detect`: absolute floor on `thr`? Loop bound really `min(size,3)`? | **CONFIRMED** | `ChromeDetector.kt:115` `val thr = median * cfg.pinnedRelativeThreshold` — no absolute floor/`coerceAtLeast`. `median == 0` (identical frames) → `thr = 0` → `diff[y] < 0` never true → run 0 (safe default). Loop bound `:98` `for (i in 1 until minOf(frames.size, 3))` → at most the first two pairs. Dead locals: `tops` (`:96`) never read; `top` (`:118-119`) computed then discarded (only `bottom` is returned at `:197-204`). | Low |
| 7 | `TruncationMarker` call sites: can the height-cap path burn "AT 5 SCREENS"? | **PARTIAL** | Height-cap alone never sets `truncated`: `TolerantStitcher.compose`'s `push()` (`:225-233`) only records a note (`:229`) and `flags.truncated` is decided before compose at `:200-204`; `LongComposer` height-cap branches only note (`:109`, `:218`) while `truncated` is positional (`:65-67`, `:173-175`). So the marker is **not** burned by height cap alone. **But**: (a) if `truncated` is already true (e.g. 5 `Ok` screens) and the cap also trims, the marker still reads "TRUNCATED AT 5 SCREENS", which misstates why rows ended; (b) `LongComposer.kt:81` `val firstRows = minOf(first.height, maxHeight)` silently clips the **first** frame when `first.height > maxHeight`, with no `truncated` flag and no marker; (c) the `LongComposer` default `markerText` hardcodes `"TRUNCATED AT 5 SCREENS"` (`:57`, `:159`) even when a caller passes a different `maxScreens`. | Medium |
| 8 | Who calls `PostSession.stitch` besides tests? | **CONFIRMED** (only tests) | `PostSession.stitch` referenced only in `PostSessionTest.kt` (11), `FormalEdgeCaseTest.kt`, `FunctionalChecklistTest.kt`, `SyntheticHarnessTest.kt`. No `src/main` caller. The app uses only `PostSession.MAX_SCREENS`: `EditorViewModel.kt:86,359`, `EditorState.kt:140,151`, `EditorScreen.kt:197`. The single-`Chrome` `LongComposer.compose` overload (`LongComposer.kt:153`) is likewise reached only through `PostSession`. | Medium (dead API, test-only) |

### Structural items (S1 / S2 / §5.3)

| Item | Verdict | Evidence |
|---|---|---|
| **S1 — sentinel encoding** | **CONFIRMED** | `Match.reject` encodes failure as `accepted = false, shift = 0, overlap = 0`, `mae/median/confidence = +Infinity` (`OverlapMatcher.kt:44-49`), with `shift`/`overlap` meaningful only when `accepted` (`:23-41`). `Chrome.bottom = 0` means "not measured" (`ChromeDetector.kt:184-196`), and `Chrome.NONE = Chrome(0,0)` (`:49`) conflates "no bar" with "unmeasured". `Chrome.evidence`, `distinctBottoms`, `maxBottom`, `minBottom`, `unevenBottom` (`ChromeDetector.kt:21-45`, written `:198-204`) are **never read anywhere** (grep: only definitions/population; `ALGORITHM.md:196` describes them as live). `IdentityScore` encodes undefined G1/G2 as `Double.NaN` plus a separate `defined` Boolean (`IdentityScore.kt:44-66,81`). Dead code: `VERIFY_MAX_ROWS` (`OverlapMatcher.kt:662`, never read), `ScanResult.isAmbiguous` (`ShiftScanner.kt:107`, no caller), `ChromeDetector.tops` (`:96`), `Match.ambiguous` (always `false`). |
| **S2 — `cfg.*` and local constants shared across metrics** | **CONFIRMED** | See §2 below. |
| **§5.3 — is the composer limitation pinned by a test?** | **CONFIRMED: no test** | Grep finds no composer fixture in tests. `detect(...).bottom == 0` assertions exist only for: no-chrome page (`ChromeDetectorTest.kt:23-27`), blank `Frame` (`:58-62`), paragraph-gap page (`:69-72`), single frame → `Chrome.NONE` (`:42-44`). No test asserts the floating-composer case (`runs_bottom = [0]`) or `bottomUnmeasured`; those appear only in comments/docs (`ALGORITHM.md:201-205`, `ARCHITECTURE.md:222-224`) and `RangeEditor.kt:258`. The limitation was **doc-only** at the time of audit. **Closed in v1.1.0** by `ChromeDetectorTest` `the floating composer is not measured` (added 2026-12-16): asserts `detect(...).bottom == 0` for a redrawn-composer pair, with the note to re-validate on device if it turns non-zero. |

---

## 2. S2 inventory — thresholds in `:core` and cross-metric sharing

All verified by grep over `longshot/core/src/main/kotlin/dev/longshot/core/`.

| Constant | Value | Used by | Cross-metric note |
|---|---|---|---|
| `cfg.downscale` | 4 | 2D coarse scan (`OverlapMatcher.kt:138`) | 2D only |
| `cfg.maxConfidenceRatio` | 0.55 | 2D global gate (`:175`), 2D `crossValidate` (`:497`), 1D `crossValidateProfile` (`:432`), 1D prominent-peak (`:492`) | **shared across 2D MAE ratio and 1D normalized-MAD ratio — different score scales** |
| `cfg.maxMae` | 6.0 | `crossMaxMae` (`:634`), 2D `crossValidate` (`:497`), `TolerantStitcher` rules 4/5/6 (`:113,:116,:119`), `probeSharedRows.exactMae` (`TolerantStitcher.kt:359`) | **shared across matcher, probe, classifier** |
| `cfg.minAmbiguityGap` | 1.25 | 2D `second/best` (`:165`) | 2D only |
| `cfg.overlapMinAbs` 96 / `overlapMinFraction` 0.08 | via `overlapMin(h)` | `Planner.kt:48`, `TolerantStitcher.kt:51`, `OverlapMatcher.kt:85,181` | **shared planner/matcher/classifier** |
| `cfg.maxScreens` | 5 | `Planner.kt:46` default | duplicated by `PostSession.MAX_SCREENS` (`PostSession.kt:74`) and `ContractKeys.MAX_IMAGES` (`ContractKeys.kt:96`) |
| `cfg.identicalMae` | 1.5 | `OverlapMatcher.identical` (`:569`), `TolerantStitcher.isDuplicate` (`:439`) | **shared matcher/stitcher** |
| `cfg.lowTextureEdge` | 2.0 | `OverlapMatcher.kt:91-92` | 2D entry only |
| `cfg.pinnedRelativeThreshold` | 0.35 | `ChromeDetector.kt:115` | Chrome only |
| `cfg.chromeMaxFraction` | 0.25 | `ChromeDetector.kt:116` | Chrome only |
| `cfg.hintTolerance` | 0.35 | 2D range (`OverlapMatcher.kt:140`), 1D range (`:274`), `Planner.kt:71` | shared |

Local constants:

- `OverlapMatcher`: `centerMargin 0.15` (`:580`), `projectionMinSpread 0.05` (`:586`), `projectionMaxRelativeMad 0.35` (`:594`), `projectionMinGap 1.12` (`:603`), `ambiguityEpsilon 0.02` (`:613`, **shared by 2D ambiguity `:166`, 1D rival `:297`, `crossValidateProfile` `:430`, `crossValidate` pixel-identical `:493`**), `crossRadius 40` (`:624`), `IDENTITY_MAX_G1 0.30` (`:645`), `IDENTITY_MIN_G2 0.60` (`:646`), companion `MIN_ROWS_SLACK 16` (`:650`), `RIVAL_GAP_DOWNSCALED 8` (`:653`, shared 2D `:145`/1D `:278`), `MAX_REFINED_CANDIDATES 3` (`:653`), `FALLBACK_MARGIN_MAX 48` (`:656`), `VERIFY_MAX_ROWS 240` (`:662`, **unused**), `RESULT_NO_MATCH` (`:665`).
- `ChromeDetector`: `MIN_BAR_ROWS 40` (`:56`).
- `TolerantStitcher`: `overlapMaxFraction 0.98` (`:26`), `Separator.HEIGHT 24` (`:472`).
- `AlignmentProposer`: `INK_DELTA 12` (`:190`, also used by `IdentityScore.kt:98,133`), `BLOCK 8` (`:193`, **duplicated** with `IdentityScore.BLOCK_SIZE 8` `:172`).
- `IdentityScore`: `BLOCK_SIZE 8` (`:172`), `COLUMNS 64` (`:175`).
- `DecodeBudget`: `MAX_TOTAL_PIXELS 30_000_000` (`:27`), `MAX_OUTPUT_WIDTH 1080` (`:30`).
- `PostSession.MAX_SCREENS 5` (`:74`) duplicated with `ContractKeys.MAX_IMAGES 5` / `MIN_IMAGES 2` (`:96,:99`), pinned by `FunctionalChecklistTest.kt:31-33`.
- `TruncationMarker.HEIGHT 96` (`:16`); `KeepRange.FULL` (`:27`).

---

## 3. Extra finding (missed by the original auditor)

**`EditorViewModel.recompute()` can resurrect state after `resetSession()`.**

`resetSession()` (`EditorViewModel.kt:230-235`) clears `editor`, `frames`,
`editableScreens`, and resets `_state.value = EditorState()`. But a `recompute()`
already in flight has captured `val ed = editor` at `:297` and is suspended in
`withContext(Dispatchers.Default)` at `:298-306`. When it resumes it writes
`_state.value = _state.value.copy(result = result, …)` at `:316-328`, restoring
the old `result`/`policy`/crop values onto a session that was supposed to be
empty — after the seam dialog's Reselect or a new pick. There is no generation
token and no job cancellation to stop it. The same absence means overlapping
`setTopCrop`/`setBottomCrop` launches race and the last-completing one wins, not
the last-invoked one; `ARCHITECTURE.md:163-164` claims the opposite ("serialised
by `viewModelScope` launches … the last one wins").

This belongs to the same concurrency-model gap as item 4 and is deferred with it.

---

## 4. Classification for v1.1.0

**Product bugs (behaviour-affecting, deferred to v1.2.0 — see `v1.2.0_BACKLOG.md`):**

1. `TolerantStitcher.pair` classifier rules 5 and 7 are unreachable → `Unreliable`
   can never be emitted by `TolerantStitcher.pair`; ambiguous pairs are mislabelled
   `OverlapTooSmall` or `SuspectedMissingScreen`. `Match.ambiguous` is always false.
2. `EditorViewModel.recompute()`: no cancellation/generation check, no `busy`
   around recompute; `resetSession()` resurrection; overlapping crop launches race.
3. `LowTexture` blocks export via `SeamError.from` (`SeamError.kt:81-82`) despite
   `ContractKeys.kt:75-80` saying it is never blocking on its own and `:110-111`
   saying it is excluded from `BLOCKING` (it is in `BLOCKING` at `:118`).
4. `LongComposer.kt:81` silently clips the first frame to `maxHeight` with no
   flag/marker; when `truncated` is already true, the height-cap trim is still
   labelled "AT 5 SCREENS"; `LongComposer`'s default `markerText` hardcodes 5 even
   when a custom `maxScreens` is passed (`:57,:159`).

**Doc gaps (deferred to v1.2.0 doc pass, listed in the backlog):**

- `ALGORITHM.md:122` describes `Match.ambiguous` as meaningful — it is always
  `false`; `:139,:141` list unreachable rules 5/7 as live; `:196` describes
  `Chrome.distinctBottoms/maxBottom/minBottom/unevenBottom` as used — nothing
  reads them; `:204` naming removed `detectPerFrame` in `ChromeDetector.kt` is
  stale (grep shows no reference in that file).
- `ARCHITECTURE.md:163-164` claims recompute serialisation that does not exist.
- `CONTRACT.md` says the only non-dialog warning is the truncation banner,
  contradicted by `bottom_ui_hint` (advisory banner, `EditorScreen.kt:254`).
- Dead symbols described as live: `VERIFY_MAX_ROWS`, `ScanResult.isAmbiguous`,
  `Chrome.evidence`.

**Refuted (audit premise wrong, no action):**

- Item 2's premise that `SeamError.from` filters benign statuses — it takes any
  non-`Ok`, including `DuplicateFrame` and `LowTexture` (the actual bug is the
  opposite: it should not block on them).
- Item 3's implication that `ScanResult.rival` is unused — it is used in the 1D
  path (`OverlapMatcher.kt:293-303`); only the 2D diagnostic prints it while the
  decision uses `second`.
- Item 5's possible implication that upscaling cannot happen — `scaleToWidth`
  does upscale narrower frames.

**Of the audit's claims:**
- Item 2 is a **false alarm as stated** (it claimed filtering; the code filters
  nothing), but it surfaced a real **doc/comment contradiction** (`LowTexture`
  blocks although comments say never blocking).
- Item 3 is **partly a false alarm** (`rival` is consumed in 1D) and partly a
  doc gap (2D decision uses `second`; log string says `second/best` but prints
  the rival ratio; `ambiguous` field never true).
- Items 1, 4, 5, 6, 7, 8 are **product logic facts / dead code** confirmed; of
  these, items 1 and 4 are the product bugs and items 5/6/7/8 are inventory debt.
- **§5.3** is a **doc gap that is now being closed by a characterization test**
  (see `ChromeDetectorTest`, v1.1.0): `detect` on the floating-composer pair must
  stay 0. If it ever becomes non-zero, the v1.1.0 "refuses to guess" contract is
  invalidated and the detector must be re-validated on device before believing it.
