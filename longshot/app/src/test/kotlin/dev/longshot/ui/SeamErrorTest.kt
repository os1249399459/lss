package dev.longshot.ui

import dev.longshot.core.EditResult
import dev.longshot.core.PairResult
import dev.longshot.core.PairStatus
import dev.longshot.core.StitchFlags
import dev.longshot.core.Stitched
import dev.longshot.core.TolerantResult
import dev.longshot.core.Match
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The blocking seam dialog is the only thing standing between a broken stitch and
 * a silently wrong export, so its trigger condition is tested rather than tapped.
 */
class SeamErrorTest {

    private fun pair(index: Int, status: PairStatus) = PairResult(
        index = index,
        match = Match.reject(status.name),
        status = status,
        overlap = 100,
        newRows = 0,
        detail = status.name,
    )

    private fun result(vararg statuses: PairStatus): EditResult {
        val pairs = statuses.mapIndexed { i, s -> pair(i + 1, s) }
        val flags = StitchFlags.of(statuses.toList(), truncated = false)
        return EditResult(
            result = TolerantResult(
                stitched = Stitched(1, 1, byteArrayOf(0), listOf(1), emptyList(), 1, false),
                pairs = pairs,
                flags = flags,
                rowsPerScreen = listOf(1),
                markerRows = 0,
                droppedByCap = false,
            ),
            cropBreaksOverlap = false,
            firstBrokenScreen = null,
            liveScreenIndices = listOf(0, 1, 2),
        )
    }

    @Test
    fun `healthy seams produce no error`() {
        assertNull(SeamError.from(result(PairStatus.Ok, PairStatus.Ok)))
    }

    @Test
    fun `overlap too small names the two screens`() {
        val e = SeamError.from(result(PairStatus.Ok, PairStatus.OverlapTooSmall))
        assertEquals(2, e!!.screenFrom)
        assertEquals(3, e.screenTo)
        assertTrue(e.message.contains("Overlap too small"))
        assertTrue(e.message.contains("screen 2 and screen 3"))
    }

    @Test
    fun `the missing-screen message tells the user what to do`() {
        val e = SeamError.from(result(PairStatus.SuspectedMissingScreen))!!
        assertTrue(
            "must say a screen was missed: ${e.message}",
            e.message.contains("No overlap found") && e.message.contains("missed a screen"),
        )
    }

    @Test
    fun `the unreliable message names video or animated GIF as the cause`() {
        val e = SeamError.from(result(PairStatus.Unreliable))!!
        assertTrue("must mention blur: ${e.message}", e.message.contains("blurry"))
        assertTrue(
            "must name videos/GIFs: ${e.message}",
            e.message.contains("videos/animated GIFs"),
        )
    }

    @Test
    fun `every failing status blocks, not just the two named in the spec`() {
        val failing = listOf(
            PairStatus.OverlapTooSmall,
            PairStatus.SuspectedMissingScreen,
            PairStatus.Unreliable,
            PairStatus.DuplicateFrame,
            PairStatus.LowTexture,
            PairStatus.RangesLeaveNoOverlap,
        )
        for (s in failing) {
            val e = SeamError.from(result(s))
            assertTrue("$s must block export", e != null)
            assertTrue(e!!.message.contains("re-capture") || e.message.contains("adjust"))
        }
    }

    @Test
    fun `the first broken pair is reported so the user fixes the earliest one`() {
        val e = SeamError.from(
            result(PairStatus.Unreliable, PairStatus.OverlapTooSmall)
        )
        assertEquals(1, e!!.screenFrom)
    }

    @Test
    fun `a single screen has no pair and no error`() {
        assertNull(SeamError.from(result()))
    }
}
