// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Architectural guard: [EditorState] must not depend on Android at runtime.
 *
 * The whole point of extracting the state into its own file was to make the editor's
 * decisions reachable without a device. That property is invisible to a functional
 * test -- someone could add a `Bitmap` field tomorrow and every behavioural test
 * would still pass. So it is asserted directly, by reading the source.
 *
 * This runs on a plain JVM: it reads files, not classes.
 */
class EditorStatePurityTest {

    private fun resolve(path: String): File {
        val direct = File(path)
        if (direct.exists()) return direct
        return File("longshot/app/$path")
    }

    private fun source(name: String): String {
        val f = resolve("src/main/kotlin/dev/longshot/ui/$name")
        assertTrue("missing $name (looked in ${f.absolutePath})", f.exists())
        return f.readText()
    }

    @Test
    fun `EditorState has no android imports`() {
        val src = source("EditorState.kt")
        val androidImports = src.lines()
            .filter { it.startsWith("import android.") }
        assertEquals(
            "EditorState.kt must not import any android.* class; it is the " +
                "Android-free state machine. Found: $androidImports",
            emptyList<String>(),
            androidImports,
        )
    }

    /** Source with comments stripped, so prose explaining a rule is not mistaken
     *  for a violation of it. */
    private fun code(path: String): String =
        source(path)
            .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""//[^\n]*"""), "")

    @Test
    fun `EditorState does not reference Bitmap or Context`() {
        val src = code("EditorState.kt")
        // Word-boundary check on CODE only: `Bitmap` must not appear as a type.
        assertTrue(
            "EditorState.kt must not mention Bitmap in code (it holds pixel data)",
            !Regex("""\b(Bitmap|Canvas|Paint)\b""").containsMatchIn(src),
        )
        assertTrue(
            "EditorState.kt must not reference Context (state carries res IDs, not Context)",
            !Regex("""\bContext\b""").containsMatchIn(src),
        )
    }

    @Test
    fun `EditorViewModel no longer declares the state types`() {
        // After the split, these live in EditorState.kt. If they reappear in the
        // ViewModel the file becomes Android-coupled again and the "pure logic"
        // property is lost.
        val src = source("EditorViewModel.kt")
        assertTrue(
            "EditorState must NOT be declared in EditorViewModel.kt",
            !Regex("""^data class EditorState\b""", RegexOption.MULTILINE)
                .containsMatchIn(src),
        )
        assertTrue(
            "PreviewPurpose must NOT be declared in EditorViewModel.kt",
            !Regex("""^enum class PreviewPurpose\b""", RegexOption.MULTILINE)
                .containsMatchIn(src),
        )
    }

    @Test
    fun `SeamError remains Android-free`() {
        val src = source("SeamError.kt")
        assertEquals(
            "SeamError.kt must not import android.* (it uses @StringRes ids only)",
            emptyList<String>(),
            src.lines().filter { it.startsWith("import android.") },
        )
    }

    @Test
    fun `ScreenListRow is a plain data class`() {
        // The row the UI renders must stay bitmap-free, which is what lets the state
        // avoid Android entirely.
        val src = source("EditorState.kt")
        assertTrue(
            "ScreenListRow must be declared in EditorState.kt",
            Regex("""data class ScreenListRow\(""").containsMatchIn(src),
        )
    }
}
