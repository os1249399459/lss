package dev.longshot.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8 editor rules. Every test here corresponds to a sentence in the acceptance
 * list, because those sentences are about behaviour under manual edits.
 */
class RangeEditorTest {

    private val page = SyntheticPage()
    private val H = 900
    private val W = 240

    private fun frames(steps: IntArray): List<Frame> {
        val offsets = IntArray(steps.size + 1)
        for (i in steps.indices) offsets[i + 1] = offsets[i] + steps[i]
        return offsets.map { page.frame(it, H) }
    }

    @Test
    fun `trimming the top of screen 1 changes the output by the cropped rows`() {
        val f = frames(intArrayOf(400, 400))
        val ed = RangeEditor(f)
        val before = ed.recompute()
        assertTrue(before.result.flags.anyFailure.not())

        assertTrue(ed.setRange(0, KeepRange.top(120)))
        val after = ed.recompute()

        // Cropping screen 1's top removes those rows from the page: screen 1 is 120
        // shorter and the pair that matched into that region contributes 120 fewer.
        assertEquals(before.stitched.contentRows - 240, after.stitched.contentRows)
        assertFalse(after.cropBreaksOverlap)
    }

    @Test
    fun `nudging a bound is clamped to a valid range`() {
        val f = frames(intArrayOf(400))
        val ed = RangeEditor(f)
        // Push the top far past the bottom.
        val r = ed.nudge(0, top = true, delta = 10_000)
        assertNotNull(r)
        assertTrue("top must leave at least one row", r!!.rowsOf(H) >= 1)
        assertEquals(H - r.bottom - 1, r.top)
    }

    @Test
    fun `a crop that removes the overlap is reported as breaking the seam`() {
        val f = frames(intArrayOf(400, 400))
        val ed = RangeEditor(f)
        ed.recompute()

        // Keep only the top 300 rows of the MIDDLE screen: the rows it shares with
        // its neighbours (its bottom) are gone, so BOTH pairs that read it break.
        //
        // The first broken pair is therefore pair 1, not pair 2. This expectation
        // changed when SuspectedMissingScreen was added to `cropBreaksOverlap`:
        // before that, pair 1 classified as SuspectedMissingScreen and was silently
        // ignored while pair 2 happened to land on OverlapTooSmall, so the UI was
        // pointed at the second pair. Pair 1 genuinely reads the cropped screen's
        // bottom and genuinely cannot be stitched, so 1 is the truthful answer.
        assertTrue(ed.setRange(1, KeepRange(top = 0, bottom = H - 300)))
        val after = ed.recompute()
        assertTrue("the UI must be told the crop broke the seam", after.cropBreaksOverlap)
        assertEquals("the first pair that reads the cropped screen breaks first", 1, after.firstBrokenScreen)
        assertTrue(
            after.result.pairs.any {
                it.status == PairStatus.RangesLeaveNoOverlap ||
                    it.status == PairStatus.OverlapTooSmall ||
                    it.status == PairStatus.Unreliable ||
                    it.status == PairStatus.SuspectedMissingScreen
            },
        )
    }

    @Test
    fun `a suspected missing screen also blocks the stitch`() {
        // Regression for a real gap: `cropBreaksOverlap` used to check only
        // RangesLeaveNoOverlap and OverlapTooSmall. When a crop leaves no usable
        // overlap the matcher classifies the pair as SuspectedMissingScreen -- "a
        // screen may be missing" -- and the UI was told nothing was wrong, so the
        // broken seam could be exported.
        val f = frames(intArrayOf(400, 400))
        val ed = RangeEditor(f)
        ed.recompute()

        // Keep only the top 100 rows: NO strip of overlap survives, so BOTH pairs
        // classify as SuspectedMissingScreen and neither lands on OverlapTooSmall.
        // That matters -- with a 300-row crop the other pair is OverlapTooSmall,
        // which already set cropBreaksOverlap and would have made this test pass
        // even with the bug present. Verified by reverting the fix: that weaker
        // fixture kept the flag true, so it guarded nothing.
        assertTrue(ed.setRange(1, KeepRange(top = 0, bottom = H - 100)))
        val after = ed.recompute()

        val statuses = after.result.pairs.map { it.status }
        assertTrue(
            "the fixture must produce ONLY SuspectedMissingScreen, or this " +
                "regression test cannot detect the bug; got $statuses",
            statuses.isNotEmpty() && statuses.all { it == PairStatus.SuspectedMissingScreen },
        )
        assertTrue(
            "SuspectedMissingScreen must block the export",
            after.cropBreaksOverlap,
        )
        assertNotNull(
            "the UI needs a screen index to point at",
            after.firstBrokenScreen,
        )
    }

    @Test
    fun `a degenerate range is refused instead of dropping the screen`() {
        val f = frames(intArrayOf(400))
        val ed = RangeEditor(f)
        assertFalse("a range covering every row must be refused", ed.setRange(0, KeepRange(0, H)))
        assertFalse(ed.setRange(0, KeepRange(H, 0)))
        // The previous value is untouched.
        assertEquals(KeepRange.FULL, ed.rangeOf(0))
    }

    @Test
    fun `deleting a duplicate screen updates the composition`() {
        val a = page.frame(0, H)
        val f = listOf(a, a.copy(), page.frame(400, H))
        val ed = RangeEditor(f)
        val before = ed.recompute()
        assertTrue(
            "a copied screen must be reported as a duplicate",
            before.result.flags.duplicateFrame ||
                before.result.pairs.any { it.status == PairStatus.DuplicateFrame },
        )

        assertTrue(ed.remove(1))
        val after = ed.recompute()
        assertEquals(listOf(0, 2), after.liveScreenIndices)
        assertEquals(2, after.liveScreenIndices.size)
        // The duplicate is gone, so no pair reports one any more. The height is NOT
        // expected to shrink: removing the middle screen leaves a larger single
        // step (0 -> 800 instead of 0 -> 400 -> 800), which adds the same total
        // content in one pair instead of two.
        assertFalse(after.result.flags.duplicateFrame)
        assertTrue(after.result.pairs.none { it.status == PairStatus.DuplicateFrame })
        assertEquals(1, after.result.pairs.size)
    }

    @Test
    fun `removing the last remaining screen is refused`() {
        val ed = RangeEditor(frames(intArrayOf(400)))
        ed.remove(1)
        // Only one screen left: further removal must be refused, not empty the UI.
        assertFalse(ed.remove(0))
        assertEquals(1, ed.screenCount)
    }

    @Test
    fun `restoring a removed screen puts it back in order`() {
        val f = frames(intArrayOf(400, 400))
        val ed = RangeEditor(f)
        assertTrue(ed.remove(1))
        assertEquals(listOf(0, 2), ed.recompute().liveScreenIndices)
        assertTrue(ed.restore(1))
        assertEquals(listOf(0, 1, 2), ed.recompute().liveScreenIndices)
    }

    @Test
    fun `seeding never overwrites a manual edit`() {
        val chromePage = SyntheticPage(bottomChromeRows = 100)
        val f = listOf(0, 400).map { chromePage.frame(it, H) }
        val ed = RangeEditor(f)
        // The user picks an explicit bottom crop.
        assertTrue(ed.setRange(0, KeepRange(0, 40)))
        ed.seed()
        assertEquals("a manual range must survive seeding", 40, ed.rangeOf(0).bottom)
    }

    @Test
    fun `seeding applies the declared top inset`() {
        val f = frames(intArrayOf(400))
        val ed = RangeEditor(f)
        val chrome = ed.seed(topInset = 96)
        assertEquals(96, chrome.top)
        assertEquals(96, ed.rangeOf(0).top)
    }

    @Test
    fun `seam rows line up with the composed content`() {
        val f = frames(intArrayOf(400, 400))
        val ed = RangeEditor(f)
        val r = ed.recompute()
        val seams = r.result.seams()
        assertEquals(2, seams.size)
        assertEquals(r.result.rowsPerScreen[0], seams[0].atRow)
        assertTrue(seams.all { it.atRow <= r.stitched.contentRows })
    }

    // --------------------------------------------------- product crop contract
    //
    // Exactly two controls, matching the physics: the first screen's TOP and the
    // last screen's BOTTOM. The bottom applies to every screen because the floating
    // composer is redrawn at the same screen rows on each capture.

    @Test
    fun `the top crop touches only the first screen`() {
        val ed = RangeEditor(frames(intArrayOf(400, 400, 400)))
        ed.seed(topInset = 0)

        assertEquals(60, ed.setTopCrop(60))
        assertEquals(60, ed.rangeOf(0).top)
        assertEquals("middle screen keeps its top: cutting it would delete content", 0, ed.rangeOf(1).top)
        assertEquals(0, ed.rangeOf(2).top)
    }

    @Test
    fun `the bottom crop is applied to every screen`() {
        // The composer is on screen in EVERY capture. Cropping only the last frame
        // left the middle frames' UI in the output (measured: 8 leftover rows on a
        // 3-screen case), so one value must reach all of them.
        val ed = RangeEditor(frames(intArrayOf(400, 400, 400)))
        ed.seed(topInset = 0)

        assertEquals(90, ed.setBottomCrop(90))
        assertArrayEquals(intArrayOf(90, 90, 90), listOf(0, 1, 2).map { ed.rangeOf(it).bottom }.toIntArray())
        assertEquals("the editor reports one bottom value", 90, ed.bottomCrop)
    }

    @Test
    fun `a bottom crop that removes the overlap is reported`() {
        val ed = RangeEditor(frames(intArrayOf(400, 400)))
        ed.seed(topInset = 0)
        val before = ed.recompute()
        assertFalse("precondition: the untouched session stitches", before.cropBreaksOverlap)

        // Keep only a sliver of each frame: the shared rows are gone on both sides.
        ed.setBottomCrop(H - 60)
        val after = ed.recompute()
        assertTrue("the UI must be told the crop broke the seam", after.cropBreaksOverlap)
    }

    @Test
    fun `crop values are clamped so no screen is emptied`() {
        val ed = RangeEditor(frames(intArrayOf(400, 400)))
        ed.seed(topInset = 0)

        val top = ed.setTopCrop(Int.MAX_VALUE)
        assertTrue("top must leave at least one row", ed.rangeOf(0).rowsOf(H) >= 1)
        assertEquals("clamped against the bottom crop too", H - ed.bottomCrop - 1, top)

        val bottom = ed.setBottomCrop(Int.MAX_VALUE)
        assertTrue("bottom must leave at least one row", ed.rangeOf(0).rowsOf(H) >= 1)
        assertEquals(H - ed.rangeOf(0).top - 1, bottom)
    }

}
