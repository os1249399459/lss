# Test Report — LongShot v1.0.0

Generated 2026-12-07. Covers the QA pass that added formal edge-case tests and
flow-level coverage before tagging.

---

## 1. Summary

| Metric | Value |
|---|---|
| **Total tests** | **205** |
| Passed | **205** |
| Failed | **0** |
| Core module (`:core`) | 179 |
| App module (`:app`) | 26 |
| Wall-clock (core) | ~10.5 s |
| Wall-clock (app) | ~0.24 s |
| New tests added this pass | **19** (10 core + 9 app) |
| Mutation checks | 2 run, **both caught** |
| CI status | **UNKNOWN — see §6** |

### How these numbers were produced — read this before trusting them

The task asked for `./gradlew :core:test :app:testDebugUnitTest`. **That could not
run here**, for two environment reasons that are not code defects:

1. **No Android SDK.** `ANDROID_HOME` is empty and no SDK exists at
   `/usr/lib/android-sdk`, `/opt/android-sdk` or `~/Android/Sdk`. The root
   `settings.gradle.kts` resolves `com.android.application:8.11.1` during plugin
   resolution, so **every** Gradle invocation fails before reaching `:core:test` —
   including the pure-JVM module.
2. **`~/.gradle` is not writable in this sandbox** (the directory lists but file
   creation is denied), so the wrapper cannot create its `.lck`.

`GRADLE_USER_HOME=/tmp/gradle-home` fixes (2). (1) needs network to download the
AGP plugin, and the network was unavailable during this pass.

**So the numbers above come from compiling and running the suites directly with
`kotlinc` + JUnit 4 on the JVM**, using the same sources, the same JUnit, and the
same test classes that Gradle would compile. This is a faithful run of the *test
code*, not of the *Gradle task graph*. It does not verify Gradle configuration,
the `assembleDebug` hook, or the Android packaging step. CI is the authority for
those; see §6.

---

## 2. Core coverage — 179 tests

| Area | Class | Tests |
|---|---|---|
| **Formal edge cases (NEW)** | `FormalEdgeCaseTest` | **10** |
| 2D/1D matcher | `OverlapMatcherTest` | 10 |
| 1D fallback | `FallbackMatcherTest` | 7 |
| Identity gate (ink-only) | `IdentityGateTest` | 11 |
| Hint invariance / fixtures | `SyntheticHarnessTest` | 18 |
| OOM / decode budget | `DecodeBudgetTest` | 7 |
| Chrome detection | `ChromeDetectorTest` | 4 |
| Composition / truncation marker | `LongComposerTest` | 11 |
| Tolerant stitching | `TolerantStitcherTest` | 16 |
| Session + cap | `PostSessionTest` | 10 |
| Sort-then-cap ordering | `CaptureOrderTest` | 6 |
| Session preparation | `CaptureSessionTest` | 7 |
| Keep-range editing | `RangeEditorTest` | 10 |
| Contract keys | `ContractKeysTest` | 18 |
| Content policy gate | `ContentPolicyGateTest` | 7 |
| Functional checklist | `FunctionalChecklistTest` | 16 |
| Real-capture golden | `GoldenRealCaptureTest` | 5 |
| Planning | `PlannerTest` | 6 |

### The four formal edge cases (`FormalEdgeCaseTest`, 10 tests)

**1. Hint invariance** — `hint invariance holds across a dense shift grid`

Sweeps every plausible hint against the hintless baseline for 4 variants: `0`,
the exact truth, truth ±1, `400` (the value that historically broke variant (g)),
mid-range, two illegal values (−500 and 99 999), plus a stride-137 dense sweep of
the whole legal range. Asserts **verdict, shift and confidence** are byte-identical.
A grid this dense cannot pass by luck. This is the property that keeps the shipped
path (no hint) identical to the tested path.

**2. Undefined-domain rejection** — 2 tests

- `an ink-free overlap is undefined and never scores`: variant (i)'s truth overlap
  carries no ink, so `defined == false`, both statistics are `NaN`, and
  `occupiedBlocks == matchedBlocks == 0`. Also asserts the two statistics agree
  about definedness (the (i)/(l) split that once let one report a score while the
  other reported NaN).
- `every shift of a blank pair is undefined, not just the truth`: sweeps shifts and
  asserts no undefined shift ever carries a score, and every defined shift has
  real blocks.

**3. Blank platform reject** — 2 tests

- `a blank frame is rejected before the search runs`: a featureless frame is
  refused with `low_texture_unreliable`, in **both** argument positions.
- `two blank frames are refused, never matched as a perfect pair`: two identical
  flat frames must not be accepted (that would be a zero-content crop).

**4. Truncation burn-in** — 2 tests

- `the truncation marker is burned into the image, not merely reported`: the bar
  has the contract height (96), a full-width black top rule, and >100 dark pixels
  of rendered glyph text. An all-white bar would be an invisible marker.
- `a truncated composition is taller by exactly the marker and reports it`: 6
  captures over the 5-screen cap set the `truncated` flag **and** the geometry
  grows by exactly `markerRows` versus an unmarked 5-screen stitch.

Plus **empty input** (3 tests): 0 frames and a range/frame count mismatch both
throw `IllegalArgumentException` with an explanatory message.

---

## 3. UI/UX coverage — 26 tests

| Area | Class | Tests |
|---|---|---|
| **Flow / state transitions (NEW)** | `EditorFlowE2ETest` | **9** |
| Seam dialog triggers | `SeamErrorTest` | 8 |
| i18n parity (EN/ZH) | `StringResourceParityTest` | 9 |

### What `EditorFlowE2ETest` actually asserts

It drives the **real core types the UI is built on**, in flow order:

| Stage | Real API exercised | Assertion |
|---|---|---|
| Picker | `CaptureSession.prepare` | reverse pick (3,1,2) arrives chronological; 6 picks keep the earliest 5 and report `droppedByCap == 1` |
| Stitch | `TolerantStitcher.stitch` | a clean 3-screen page stitches with no failure flags and no marker |
| Gate | flag + policy arithmetic | healthy → `exportBlocked == false`, `exportNeedsConfirm == false` |
| Gate (broken) | `SeamError.from` + statuses | missing-screen seam → export blocked, reason is `export_blocked_seam` (not the policy message) |
| Gate (dialog) | state copy | dismissing the dialog does **not** unlock export |
| Policy | `ContentPolicyGate.evaluate` | `Rejected` hard-blocks and is not confirmable; `Unavailable` needs one confirmation, then allows |
| Export | result availability | stitched pixels non-empty and reachable by the writer |

### What it does NOT assert — stated plainly

It does **not** instantiate `EditorViewModel`, and it does **not** assert on
`EditorState` itself. Both live in `EditorViewModel.kt`, which imports
`android.graphics.Bitmap`, `android.util.Log` and `androidx.lifecycle.ViewModel`.
A plain JVM unit test has none of these on its classpath, so that file cannot
compile under `app/src/test` without Robolectric — and adding Robolectric requires
editing `app/build.gradle.kts`, outside this task's allowed files.

The gate arithmetic in the test (`exportBlocked`, `exportNeedsConfirm`,
`exportBlockedReason`) is therefore **replicated**, not imported. It is marked with
a comment pointing at the originals. This is a real weakness: the mirror can drift
from `EditorState` without any test failing. See §5.

---

## 4. Mutation checks

Two mutations were applied to `src/main`, the suite run, and the source reverted.
Both were caught, which proves the suite is not "always green".

### Mutation 1 — `PostSession.MAX_SCREENS` 5 → 6

**Caught by 9 tests:**

| Test | Failure |
|---|---|
| `CaptureSessionTest > six picks sort then truncate to five` | expected 5, was 6 |
| `CaptureSessionTest > ten picks report five dropped` | expected 5, was 6 |
| `ContractKeysTest > image limits match the product rule` | expected 5, was 6 |
| **`FormalEdgeCaseTest > a truncated composition is taller by exactly the marker`** | 6 captures no longer exceed the cap |
| `FunctionalChecklistTest > image limits match the contract` | expected 5, was 6 |
| `PostSessionTest > cap above the product limit is refused, not clamped` | maxScreens=6 must be refused |
| `PostSessionTest > exactly five screens with content remaining is still marked` | a 6th screen with new pixels means the cap stopped us |
| `PostSessionTest > six screen post truncates at five and is marked` | cap not visible in output |
| `TolerantStitcherTest > six frames truncate at five and are marked` | expected 5, was 6 |

### Mutation 2 — `IdentityScore.BLOCK_SIZE` 8 → 16

**Caught by 2 tests:**

| Test | Failure |
|---|---|
| `IdentityGateTest > the identity atom sizes are declared and stable` | atom size is part of the gate's domain contract |
| `IdentityGateTest > same content with drift is correctly reported as not identical` | block quantisation changed the drift measurement |

Both mutations were reverted; `git diff --stat -- longshot/core/src/main/` is empty.

---

## 5. Uncovered gaps — honest list

These are **not** covered, and the tests above should not be read as claiming they are.

### Blocking gaps

1. **`EditorViewModel` coroutine bodies are never executed.** `load()`,
   `recompute()`, `move()`, `remove()`, `resetSession()`, `startExportPreview()` and
   `confirmExport()` have **zero** direct test coverage. Their logic is mirrored in
   `EditorFlowE2ETest` as arithmetic, but the mirror is not the code. A bug inside
   `recompute()` — a wrong `withContext` dispatcher, a missed state copy — would not
   be caught.
2. **The gate arithmetic is duplicated, not shared.** If `EditorState.exportBlocked`
   changes, `EditorFlowE2ETest` keeps passing against its own copy. This is the
   single weakest point of this report.
3. **No Robolectric, no instrumentation tests.** Nothing exercises `StitchActivity`,
   the Compose tree, the photo picker contract, or the SAF export path. The
   `MediaScannerConnection` call added earlier is **entirely untested**.

### Environment gaps

4. **`./gradlew test` never ran in this pass** (no SDK, no network — see §1). The
   Gradle task graph, the `assembleDebug` → test hook, and Android resource merging
   are unverified locally.
5. **CI status is UNKNOWN for this commit.** The added test files were not pushed
   during this pass (network unavailable), so no CI run exists for them.
6. **No physical-device verification.** A device was reachable at the start of this
   pass (`lineage_apollon`, `M2007J3SC`) and disconnected before any test ran. No
   on-device install, no real screenshot set, no visual seam inspection.

### Functional gaps

7. **Single-frame input is accepted as a pass-through, not rejected.** Measured:
   `stitch(frames = [one])` returns the frame unchanged (`pairs = 0`, `h = 1200`,
   no flags). Whether this is a bug is a product decision — the picker already
   enforces a 2-image minimum — so `FormalEdgeCaseTest` **pins the current
   behaviour** rather than asserting a rejection. It is recorded, not endorsed.
8. **1D fallback has no synthetic coverage.** `SyntheticTweets.C2_HOSTILE` was
   intended as a 2D-hostile fixture but 2D still succeeds on it (documented in the
   enum). The fallback is only covered by the real-capture fixture in
   `FallbackMatcherTest`.
9. **Variant (i) blank-overlap proposer defect is pinned, not fixed.** The
   proposer still emits a shift for content the identity score cannot define. The
   test records the measurement.
10. **No performance or memory tests.** The decode budget is unit-tested, but the
    OOM claim ("5×4K safe") is verified by budget arithmetic, not by decoding five
    real 4K images.

---

## 6. Reproducing this run

```bash
# What the task asked for (needs an Android SDK + network):
cd longshot && ./gradlew :core:test :app:testDebugUnitTest

# What actually ran here (no SDK required):
export JAVA_HOME=/home/hex636869/.local/share/mise/installs/java/global
export PATH=$JAVA_HOME/bin:/tmp/kotlinc/bin:$PATH

# core
kotlinc -cp /tmp/libs/kotlinx-coroutines-core-jvm-1.9.0.jar \
  -d /tmp/qa/fm $(find core/src/main/kotlin -name '*.kt')
kotlinc -cp /tmp/qa/fm:/tmp/libs/{kotlinx-coroutines-core-jvm-1.9.0,kotlinx-coroutines-test-jvm-1.9.0,junit-4.13.2,hamcrest-core-1.3}.jar \
  -d /tmp/qa/ft $(find core/src/test/kotlin -name '*.kt')
java -cp /tmp/qa/ft:/tmp/qa/fm:core/src/test/resources:/tmp/libs/*.jar:/tmp/kotlinc/lib/kotlin-stdlib.jar \
  org.junit.runner.JUnitCore <test classes>
```

> Run the `java` step **from `longshot/core/`**. `GoldenRealCaptureTest` and
> `FallbackMatcherTest` resolve fixture paths relative to the working directory;
> running from elsewhere fails 6 tests with `missing fixture pair_a.gray.gz`.

---

## 7. Verdict

**The core algorithm is well covered and the suite is live.** 179 tests, dense
property sweeps on the four named edge cases, and two independent mutations caught
by 9 and 2 tests respectively.

**The app layer is not.** The ViewModel — the class that decides whether a user can
export — has no executable test. `EditorFlowE2ETest` covers the *decisions* by
mirroring them, which is useful but is not the same thing, and it can drift.

**Do not describe this suite as "proving the system is functionally complete".** It
proves the matching engine and the gate arithmetic. It does not prove the UI runs.

To close the blocking gaps: add Robolectric to `app/build.gradle.kts`, move
`EditorState` out of `EditorViewModel.kt` into its own Android-free file so the real
class can be tested, and run one instrumentation pass on the connected device.
