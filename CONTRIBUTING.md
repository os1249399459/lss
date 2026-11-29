# Contributing to LongShot

Thanks for taking the time to contribute. This document covers how to get the
project building, how to run the tests, and what a good change looks like here.

## Before you start

- For a **security issue**, do not open a public issue — follow
  [SECURITY.md](SECURITY.md).
- For a **bug or feature**, open an issue first if the change is non-trivial.
  Algorithm changes are easier to accept when the measurement behind them is
  agreed before the code is written.
- By contributing you agree that your contribution is licensed under the same
  terms as this project (GPL-3.0).

## Repository layout

```
longshot/core/     Pure-Kotlin stitching engine. No android.* imports at all.
longshot/app/      Compose UI, photo picker, export plumbing.
scripts/           Python reference implementation and acceptance tooling.
testdata/          Fixtures, including a real adb capture.
```

The split is deliberate: because `core` has no Android dependencies, the whole
matching algorithm is covered by fast JVM unit tests that run on every push.

## Requirements

| Tool | Version | Notes |
|---|---|---|
| JDK | 17 | `core` uses a Java 17 toolchain; the app targets 17 |
| Android SDK | API 36 (compile), min API 30 | Only needed for the `app` module |
| Gradle | via `./gradlew` (8.14) | Do not install Gradle separately |

Point Gradle at your SDK with an untracked `local.properties`:

```properties
sdk.dir=/path/to/Android/Sdk
```

## Running the tests

The unit tests need **no emulator and no device**.

```bash
cd longshot

# Everything: core algorithm + app (string parity, seam-dialog triggers)
./gradlew test

# Just the algorithm
./gradlew :core:test

# Just the app module
./gradlew :app:testDebugUnitTest

# Build the debug APK (this also runs both test tasks via the assembleDebug hook)
./gradlew assembleDebug
```

There are **186 tests**: 169 in `core`, 17 in `app`. They must all pass before a
change is merged, and CI enforces exactly that.

> `assembleDebug` is wired to depend on both test tasks, so a green build means
> the algorithm and the translations passed — not merely that the code compiled.

### Running a single test

```bash
./gradlew :core:test --tests 'dev.longshot.core.CaptureOrderTest'
```

## Changing the algorithm

The matcher's thresholds were derived by measurement, not by taste. If you want
to change one:

1. State the failure you are fixing and **how you measured it**.
2. Add or adjust a test that fails before your change and passes after.
3. Do not relax an existing threshold to make a test pass. Several tests pin
   numbers measured on real captures specifically to stop a fixed defect from
   returning.

`scripts/` contains a Python reference implementation and the acceptance tools
used to validate the Kotlin port against the same numbers:

```bash
python3 scripts/stitch.py --input testdata/post_a --max-screens 5 --hint 760
python3 scripts/scenario_check.py
```

## Code style

- Match the surrounding code. The comments explain *why* a thing is the way it
  is; keep that convention when you add non-obvious code.
- Keep `core` free of `android.*` imports — that is what keeps it testable.
- No new dependencies without discussing it first. The project deliberately has
  a very small dependency set.

## Adding UI strings

Every user-visible string must exist in **both** `res/values/strings.xml` and
`res/values-zh-rCN/strings.xml`, with identical placeholders.
`StringResourceParityTest` fails the build otherwise, so run `./gradlew test`
before opening a pull request.

## Signing builds locally

Release builds are **not** signed by anything in this repository. To sign one
yourself, create an untracked `keystore.properties` in the repo root:

```properties
storeFile=/absolute/path/to/your-release.jks
storePassword=…
keyAlias=…
keyPassword=…
```

Alternatively set `LONGSHOT_KEYSTORE_PATH`, `LONGSHOT_KEYSTORE_PASSWORD`,
`LONGSHOT_KEY_ALIAS` and `LONGSHOT_KEY_PASSWORD` in the environment.

Never commit a keystore or its passwords. `*.jks`, `*.keystore`, `*.p12` and
`keystore.properties` are gitignored; a key that has been committed is
compromised and must be rotated, not merely deleted.

## Submitting a pull request

1. Fork, then branch from `main`.
2. Make the change, with tests.
3. Run `./gradlew test` locally.
4. Open the pull request describing the problem, the measurement, and the fix.

CI runs `assembleDebug` plus both test tasks. A red build will not be reviewed
until it is green.
