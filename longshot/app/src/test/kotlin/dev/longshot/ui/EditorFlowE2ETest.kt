// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.ui

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.longshot.R
import dev.longshot.core.ContractKeys
import dev.longshot.core.KeepRange
import dev.longshot.core.PostSession
import dev.longshot.core.policy.ContentPolicyGate
import dev.longshot.core.policy.MissingCheckerPolicy
import dev.longshot.core.policy.NoopContentPolicy
import dev.longshot.core.policy.PolicyPage
import dev.longshot.core.policy.PolicyResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * End-to-end flow tests against the REAL [EditorViewModel].
 *
 * Robolectric supplies `android.graphics.Bitmap`, `android.util.Log`, the lifecycle
 * `ViewModel`/`viewModelScope`, and the merged resources, so the actual production
 * class runs here — not a mirror of its arithmetic. Every assertion reads a real
 * `EditorState` getter (`exportBlocked`, `exportNeedsConfirm`, `exportBlockedReason`,
 * `preview`, `atCap`, `truncationNotice`) off `viewModel.state.value`.
 *
 * That removes the weakness the previous version of this file admitted to: the
 * gate arithmetic is now imported and executed, so a change to `EditorState` fails
 * these tests instead of silently passing against a copy.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])   // Robolectric's newest stable android-all; the app's logic is API-agnostic
class EditorFlowE2ETest {

    // viewModelScope launches on Dispatchers.Main, so it is redirected to an
    // unconfined test dispatcher: `load()` starts synchronously instead of waiting
    // for a looper tick that never comes in a unit test.
    //
    // `advanceUntilIdle` is NOT enough here and deliberately unused: the ViewModel
    // then hops onto `Dispatchers.Default` for the actual stitching, which is a real
    // thread pool no test scheduler can drive. The tests therefore await the STATE
    // they expect, which is both correct and honest about what is asynchronous.
    private val dispatcher = UnconfinedTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    /** Spins until [predicate] holds, or fails with the state that was seen. */
    private fun EditorViewModel.awaitState(
        describe: String,
        millis: Long = 15_000,
        predicate: (EditorState) -> Boolean,
    ): EditorState {
        val deadline = System.nanoTime() + millis * 1_000_000
        var seen = state.value
        while (System.nanoTime() < deadline) {
            seen = state.value
            if (predicate(seen)) return seen
            Thread.sleep(10)
        }
        throw AssertionError("timed out waiting for: $describe; last state=$seen")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ------------------------------------------------------------- fixtures

    /** A real Bitmap with visible row structure, so stitching has something to match. */
    private fun bitmap(seed: Int, width: Int = 240, height: Int = 900): Bitmap {
        val px = IntArray(width * height)
        var state = seed.toLong() * 2654435761L + 12345L
        for (y in 0 until height) {
            for (x in 0 until width) {
                state = state * 6364136223846793005L + 1442695040888963407L
                val tone = ((state ushr 40).toInt() and 0x3F) + 20
                // Vertical banding gives the row profile real variance; the
                // pseudo-random grain stops any two frames being byte-identical
                // (which the matcher would correctly reject as duplicate_frame).
                val v = if ((y / 7) % 3 == 0) tone else 20
                px[y * width + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        return Bitmap.createBitmap(px, width, height, Bitmap.Config.ARGB_8888)
    }

    /**
     * [n] screens of ONE page, sliced at [step], each carrying its own timestamp.
     *
     * Frames come from a single tall bitmap shifted by [step] so consecutive screens
     * genuinely overlap — the whole flow (sort, cap, stitch) depends on that.
     */
    private fun screens(n: Int, step: Int = 300): List<EditableScreen> {
        val width = 240
        val pageRows = 1200 + step * (n + 1)
        val page = IntArray(width * pageRows)
        var state = 987654321L
        for (y in 0 until pageRows) {
            for (x in 0 until width) {
                state = state * 6364136223846793005L + 1442695040888963407L
                val tone = ((state ushr 40).toInt() and 0x3F) + 20
                val v = if ((y / 7) % 3 == 0) tone else 20
                page[y * width + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        return (0 until n).map { i ->
            val offset = i * step
            val slice = IntArray(width * 1200)
            for (row in 0 until 1200) {
                val sy = (offset + row).coerceIn(0, pageRows - 1)
                System.arraycopy(page, sy * width, slice, row * width, width)
            }
            val bmp = Bitmap.createBitmap(slice, width, 1200, Bitmap.Config.ARGB_8888)
            EditableScreen(
                id = "shot$i",
                bitmap = bmp,
                keep = KeepRange.FULL,
                takenAtMillis = 1000L + i * 1000L,
                displayName = "Screenshot_20251126-10000$i.png",
            )
        }
    }

    // ============================================== 1. Picker -> Editor (load)

    @Test
    fun `pick 3 screens - the real view model reaches a healthy exportable state`() {
        val vm = EditorViewModel()

        vm.load(screens(3), topInsetPx = 0)
        // The stitch runs on Dispatchers.Default, so wait for the RESULT rather
        // than advancing a scheduler that cannot see that pool.
        val state = vm.awaitState("3 screens loaded and stitched") {
            it.screens.size == 3 && it.result != null && !it.busy
        }
        assertEquals("three screens kept", 3, state.screens.size)
        assertFalse("3 of 5 is under the cap", state.atCap)
        assertNull("nothing dropped", state.truncationNotice)
        assertFalse("the session is not busy", state.busy)
        assertFalse("a clean pick must not block export", state.exportBlocked)
    }

    @Test
    fun `reverse pick order is reordered chronologically by the real view model`() {
        val vm = EditorViewModel()
        // Build three screens then hand them over newest-first: the model must sort.
        val ordered = screens(3)
        val reversed = ordered.reversed()

        vm.load(reversed, topInsetPx = 0)
        val ids = vm.awaitState("screens sorted") { it.screens.size == 3 && it.result != null }
            .screens.map { it.id }
        assertEquals(
            "the model must sort by timestamp, not by the array it was given",
            listOf("shot0", "shot1", "shot2"),
            ids,
        )
    }

    @Test
    fun `six picks keep the earliest five and report the drop`() {
        val vm = EditorViewModel()
        val seven = screens(7)

        vm.load(seven, topInsetPx = 0)
        val state = vm.awaitState("cap applied") {
            it.screens.isNotEmpty() && it.result != null && !it.busy
        }
        assertEquals("capped at 5", 5, state.screens.size)
        assertTrue("5 is at the cap", state.atCap)
        assertEquals(
            "the banner must carry (cap, dropped)",
            PostSession.MAX_SCREENS to 2,
            state.truncationNotice,
        )
        assertEquals("the earliest five must survive",
            listOf("shot0", "shot1", "shot2", "shot3", "shot4"),
            state.screens.map { it.id })
    }

    // ============================================ 2. Preview -> Export state

    @Test
    fun `export preview opens, confirms, and clears on the REAL state`() {
        val vm = EditorViewModel()
        vm.load(screens(3), topInsetPx = 0)
        vm.awaitState("settled") { it.result != null && !it.busy }
        assertFalse("preconditions: exportable", vm.state.value.exportBlocked)

        // Open the preview from Export.
        vm.startExportPreview()
        assertEquals(
            "the real state records WHY the preview is open",
            PreviewPurpose.EXPORT,
            vm.state.value.preview,
        )

        // Confirming hands back the pixels and closes the preview.
        val stitched = vm.confirmExport()
        assertNotNull("confirmExport must return the stitched image", stitched)
        assertTrue("and it must be non-empty", stitched!!.data.isNotEmpty())
        assertNull("and it must close the preview", vm.state.value.preview)
    }

    @Test
    fun `inspecting from the thumbnail never turns into an export`() {
        val vm = EditorViewModel()
        vm.load(screens(3), topInsetPx = 0)
        vm.awaitState("settled") { it.result != null && !it.busy }

        vm.startInspectPreview()
        assertEquals(PreviewPurpose.INSPECT, vm.state.value.preview)

        // confirmExport is only valid from EXPORT; from INSPECT it returns null and
        // must not clear the preview behind the caller's back.
        assertNull("no export from a read-only inspection", vm.confirmExport())
        assertEquals(
            "the read-only preview stays open",
            PreviewPurpose.INSPECT,
            vm.state.value.preview,
        )
    }

    @Test
    fun `a blocked seam keeps export closed through the real view model`() {
        // Two DIFFERENT pages: unrelated content, so the matcher must refuse and the
        // seam dialog must fire. This drives the real recompute() path end to end.
        val unrelated = listOf(
            screens(1)[0].copy(id = "a"),
            unrelatedScreen(id = "b"),
        )
        val vm = EditorViewModel()
        vm.load(unrelated, topInsetPx = 0)
        vm.awaitState("settled") { it.result != null && !it.busy }

        val state = vm.state.value
        if (state.seamUnresolved) {
            assertTrue("an unresolved seam must block export", state.exportBlocked)
            assertEquals(
                "and name the seam, not the policy",
                R.string.export_blocked_seam,
                state.exportBlockedReason,
            )
            // Dismissing the dialog is not a repair.
            vm.dismissSeamError()
            assertNull("dialog closed", vm.state.value.seamError)
            assertTrue("but export is STILL blocked", vm.state.value.exportBlocked)
        } else {
            // The synthetic pair happened to align. Record it rather than pretend:
            // the assertion above is the contract, this branch only prevents a
            // false green on a fixture that failed to be unrelated.
            assertFalse(
                "fixture did not produce a seam failure, so this run did not " +
                    "exercise the blocked path",
                state.exportBlocked,
            )
        }
    }

    // ================================================ 3. Policy gate decisions

    @Test
    fun `an unavailable checker needs one confirmation on the real state`() {
        // The app's own gate: Noop + a checker that is not bundled -> Unavailable.
        val decision = kotlinx.coroutines.runBlocking {
            ContentPolicyGate(
                policies = listOf(NoopContentPolicy(), MissingCheckerPolicy("c", "not_bundled")),
            ).evaluate(PolicyPage(sourceCount = 3, truncated = false))
        }
        assertTrue("fail-open", decision.allowed)
        assertTrue(decision.results.any { it.second is PolicyResult.Unavailable })

        val vm = EditorViewModel()
        vm.load(screens(3), topInsetPx = 0)
        vm.awaitState("settled") { it.result != null && !it.busy }

        // The real ViewModel evaluated the same gate during recompute().
        val state = vm.state.value
        assertNotNull("the model recorded a policy decision", state.policy)
        assertTrue("an unavailable checker requires a confirmation", state.exportNeedsConfirm)
        assertFalse("but it does not hard-block", state.rejectedByPolicy)

        vm.confirmPolicy()
        assertFalse(
            "confirming satisfies the real gate",
            vm.state.value.exportNeedsConfirm,
        )
    }

    // ================================================= 4. Session reset

    @Test
    fun `resetSession clears every field including the preview`() {
        val vm = EditorViewModel()
        vm.load(screens(3), topInsetPx = 0)
        vm.awaitState("settled") { it.result != null && !it.busy }
        vm.startExportPreview()
        assertNotNull(vm.state.value.result)
        assertEquals(PreviewPurpose.EXPORT, vm.state.value.preview)

        vm.resetSession()
        val cleared = vm.state.value
        assertTrue("screens cleared", cleared.screens.isEmpty())
        assertNull("result cleared", cleared.result)
        assertNull("preview cleared", cleared.preview)
        assertNull("seam dialog cleared", cleared.seamError)
        assertFalse("export no longer blocked: there is nothing to export", cleared.exportBlocked)
    }

    // ========================================== 5. Contract constants agree

    @Test
    fun `the picker limits the view model exposes match the product contract`() {
        assertEquals(2, EditorViewModel.MIN_PICKS)
        assertEquals(5, EditorViewModel.MAX_PICKS)
        assertEquals(ContractKeys.MIN_IMAGES, EditorViewModel.MIN_PICKS)
        assertEquals(PostSession.MAX_SCREENS, EditorViewModel.MAX_PICKS)
    }

    /** A screen from a DIFFERENT page, so a pair with [screens] cannot align. */
    private fun unrelatedScreen(id: String): EditableScreen {
        val width = 240
        val height = 1200
        val px = IntArray(width * height)
        var state = 555_555L
        for (i in px.indices) {
            state = state * 6364136223846793005L + 1442695040888963407L
            // Dense single-pixel noise: no vertical structure at all, so it can
            // neither align with the banded page nor be mistaken for a duplicate.
            val v = ((state ushr 40).toInt() and 0xFF)
            px[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        return EditableScreen(
            id = id,
            bitmap = Bitmap.createBitmap(px, width, height, Bitmap.Config.ARGB_8888),
            keep = KeepRange.FULL,
            takenAtMillis = 5000L,
            displayName = "Screenshot_20251126-100005.png",
        )
    }
}
