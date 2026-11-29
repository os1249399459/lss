# R8 / ProGuard rules for LongShot
#
# The app has no reflection, no serialization framework and no JNI, so there is
# very little to preserve. AGP ships consumer rules for AndroidX and Compose via
# the AARs themselves, which is why this file is short.
#
# Keep this file small on purpose: every rule here is a claim that R8 cannot
# safely figure something out by itself.

# ---------------------------------------------------------------------------
# Compose
#
# Compose relies on reflection-free code generation at compile time, but the
# runtime does look up some composable metadata. AGP 8.x ships the necessary
# consumer rules with the Compose libraries, so nothing is required here. If a
# release build ever crashes in the composition, add the specific rule rather
# than disabling shrinking.
# ---------------------------------------------------------------------------

# ---------------------------------------------------------------------------
# Diagnostics
#
# Keep source file names and line numbers so a stack trace from a release build
# maps back to real code through the mapping file.
# ---------------------------------------------------------------------------
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ---------------------------------------------------------------------------
# Kotlin metadata
#
# Kotlin's stdlib reflection is unused, but the metadata annotation is cheap to
# keep and its absence produces confusing failures if anything ever does touch it.
# ---------------------------------------------------------------------------
-keep class kotlin.Metadata { *; }

# ---------------------------------------------------------------------------
# Application entry points
#
# The Activity is referenced from the manifest, so R8 keeps it automatically;
# this is stated explicitly so a future refactor into a different component type
# does not silently break the launcher.
# ---------------------------------------------------------------------------
-keep class dev.longshot.ui.StitchActivity { *; }

# ---------------------------------------------------------------------------
# Unused by this app, but frequently pulled in transitively:
# silence the warnings instead of letting them hide real ones.
# ---------------------------------------------------------------------------
-dontwarn org.jetbrains.annotations.**
-dontwarn kotlinx.coroutines.**
