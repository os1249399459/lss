package dev.longshot.ui

import dev.longshot.R
import dev.longshot.core.EditResult
import dev.longshot.core.Match
import dev.longshot.core.PairResult
import dev.longshot.core.PairStatus
import dev.longshot.core.StitchFlags
import dev.longshot.core.Stitched
import dev.longshot.core.TolerantResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The blocking seam dialog is the only thing standing between a broken stitch and
 * a silently wrong export, so its trigger condition is tested rather than tapped.
 *
 * After P8.4 the reason is a string RESOURCE id, not text: asserting on the id keeps
 * the test language-independent, and the wording itself is pinned by
 * `StringResourceParityTest` which reads both strings.xml files.
 */
class SeamErrorTest {

    private fun pair(index: Int, status: PairStatus, reason: String = status.name) = PairResult(
        index = index,
        match = Match.reject(reason),
        status = status,
        overlap = 100,
        newRows = 0,
        detail = reason,
    )

    /** Variant that also carries each pair's matcher reason, for the complex-seam case. */
    private fun resultWithReasons(vararg entries: Pair<PairStatus, String>): EditResult =
        build(entries.mapIndexed { i, (status, reason) -> pair(i + 1, status, reason) })

    private fun result(vararg statuses: PairStatus): EditResult =
        build(statuses.mapIndexed { i, s -> pair(i + 1, s) })

    private fun build(pairs: List<PairResult>): EditResult {
        val statuses = pairs.map { it.status }
        val flags = StitchFlags.of(statuses, truncated = false)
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
    fun `overlap too small maps to its own reason resource`() {
        val e = SeamError.from(result(PairStatus.Ok, PairStatus.OverlapTooSmall))!!
        assertEquals(2, e.screenFrom)
        assertEquals(3, e.screenTo)
        assertEquals(R.string.seam_reason_overlap_too_small, e.reasonRes)
    }

    @Test
    fun `missing screen and unreliable get distinct, specific reasons`() {
        val missing = SeamError.from(result(PairStatus.SuspectedMissingScreen))!!
        val blurry = SeamError.from(result(PairStatus.Unreliable))!!
        assertEquals(R.string.seam_reason_missing_screen, missing.reasonRes)
        assertEquals(R.string.seam_reason_unreliable, blurry.reasonRes)
        // The acceptance list requires these two to be DIFFERENTIATED, not one text.
        assertNotEquals(missing.reasonRes, blurry.reasonRes)
    }

    @Test
    fun `every failing status blocks and has a reason resource`() {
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
            assertTrue("$s must carry a reason id", e!!.reasonRes != 0)
        }
    }

    @Test
    fun `a seam where both matchers failed gets the nested-image message`() {
        // P8.5.1: the status is Unreliable (same as a blurry seam), so the ONLY way to
        // tell them apart is the matcher's reason string.
        val e = SeamError.from(
            resultWithReasons(PairStatus.Unreliable to "complex_seam_unmatchable(1D mad=0.84)")
        )!!
        assertEquals(R.string.seam_reason_complex, e.reasonRes)
        assertTrue("must be flagged as a complex seam", e.isComplexSeam)
    }

    @Test
    fun `an ordinary unreliable seam is NOT flagged as a complex seam`() {
        val e = SeamError.from(result(PairStatus.Unreliable))!!
        assertEquals(R.string.seam_reason_unreliable, e.reasonRes)
        assertFalse(e.isComplexSeam)
    }

    @Test
    fun `the first broken pair is reported so the user fixes the earliest one`() {
        val e = SeamError.from(result(PairStatus.Unreliable, PairStatus.OverlapTooSmall))!!
        assertEquals(1, e.screenFrom)
    }

    @Test
    fun `a single screen has no pair and no error`() {
        assertNull(SeamError.from(result()))
    }
}
