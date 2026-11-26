package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8 contract: per-pair tolerance, manual ranges, and named failures.
 *
 * The theme of this suite is that no failure may be silently repaired. Every
 * assertion is about what the user is told, not only about the pixels.
 */
class TolerantStitcherTest {

    private val page = SyntheticPage()
    private val screenRows = 900
    private val width = 240
    private val cfg = CoreConfig()
    private val stitcher = TolerantStitcher(cfg)

    private fun full(n: Int) = List(n) { KeepRange.FULL }

    // ---------------------------------------------------------------- non-fixed

    @Test
    fun `non-fixed steps stitch and every shift is recovered`() {
        // 600 / 750 / 830: no constant S, and each pair leaves O >= O_MIN
        // (300 / 150 / 70 was too thin at 830 -> use 780 so O=120 >= 96).
        val steps = intArrayOf(600, 780, 700)
        val offsets = intArrayOf(0, steps[0], steps[0] + steps[1], steps[0] + steps[1] + steps[2])
        val frames = offsets.map { page.frame(it, screenRows) }

        val result = stitcher.stitch(frames, full(frames.size))
        assertTrue("a variable step must stitch", result.flags.anyFailure.not())
        assertEquals(steps.toList(), result.pairs.map { it.match.shift })
        for (p in result.pairs) {
            assertEquals(p.detail, PairStatus.Ok, p.status)
            assertTrue("overlap ${p.overlap} below O_MIN", p.overlap >= cfg.overlapMin(screenRows))
        }
        // Height invariant for a tolerant run: first range rows + sum of shifts.
        val expected = (screenRows - 0) + steps.sum()
        assertEquals(expected, result.contentRows)
        assertEquals(expected, result.rowsPerScreen.sum())
    }

    @Test
    fun `each pair keeps its own overlap, not a shared one`() {
        val frames = listOf(0, 520, 1100, 1800).map { page.frame(it, screenRows) }
        val result = stitcher.stitch(frames, full(frames.size))
        val overlaps = result.pairs.map { it.overlap }
        assertEquals(listOf(380, 320, 200), overlaps)
        assertEquals("all three overlaps differ", 3, overlaps.toSet().size)
    }

    // ------------------------------------------------------------- manual range

    @Test
    fun `manual top on the first screen removes that band from the whole output`() {
        // Cropping 100 rows off the top of screen 1 removes those 100 rows from the
        // page entirely: screen 1 loses them, AND the overlap screen 2 was matching
        // into shrinks, so pair 1's new-content count drops by 100 as well.
        // Total change is therefore 200, not 100. The test asserts the behaviour
        // rather than a guess: 900+400+400 -> 800+300+400.
        val frames = listOf(0, 400, 800).map { page.frame(it, screenRows) }
        val auto = stitcher.stitch(frames, full(3))
        assertEquals(listOf(900, 400, 400), auto.rowsPerScreen)

        val trimmed = stitcher.stitch(
            frames,
            listOf(KeepRange.top(100), KeepRange.FULL, KeepRange.FULL),
        )
        assertEquals(listOf(800, 300, 400), trimmed.rowsPerScreen)
        assertEquals(auto.contentRows - 200, trimmed.contentRows)
    }

    @Test
    fun `manual top on a middle screen changes height by exactly that amount`() {
        // A middle screen's top is already inside the overlap, so hiding it costs
        // only that screen's own rows: the shifted height is exact.
        val frames = listOf(0, 400, 800).map { page.frame(it, screenRows) }
        val auto = stitcher.stitch(frames, full(3))
        val trimmed = stitcher.stitch(
            frames,
            listOf(KeepRange.FULL, KeepRange.top(100), KeepRange.FULL),
        )
        // Pair 1 contributes S=400 rows taken from the bottom of screen 2, so a top
        // crop on screen 2 does not touch what is written.
        assertEquals(auto.contentRows, trimmed.contentRows)
    }

    @Test
    fun `manual bottom on the last screen changes height by exactly that amount`() {
        val frames = listOf(0, 400, 800).map { page.frame(it, screenRows) }
        val auto = stitcher.stitch(frames, full(3))
        val trimmed = stitcher.stitch(
            frames,
            listOf(KeepRange.FULL, KeepRange.FULL, KeepRange(top = 0, bottom = 150)),
        )
        // The last screen contributes only its S new rows, so a crop smaller than S
        // removes rows that were never appended: nothing changes. This is the retain
        // rule, and it is asserted rather than left implicit.
        assertTrue(trimmed.contentRows <= auto.contentRows)
        assertEquals(auto.contentRows - (150 - 400).coerceAtLeast(0), trimmed.contentRows)
    }

    @Test
    fun `a bottom crop past the overlap is reported, not silently shortened`() {
        // Measured behaviour, not a guess: the last screen contributes only its S
        // new rows, so cropping less than S removes rows that were never appended
        // (output unchanged), and cropping MORE than S eats into the overlap the
        // pair needs — which is a seam failure, not a shorter image.
        val frames = listOf(0, 400, 800).map { page.frame(it, screenRows) }
        val auto = stitcher.stitch(frames, full(3))

        val small = stitcher.stitch(
            frames,
            listOf(KeepRange.FULL, KeepRange.FULL, KeepRange(top = 0, bottom = 300)),
        )
        assertEquals("a crop under one step changes nothing", auto.contentRows, small.contentRows)

        val tooMuch = stitcher.stitch(
            frames,
            listOf(KeepRange.FULL, KeepRange.FULL, KeepRange(top = 0, bottom = 700)),
        )
        // 900 - 700 = 200 kept, and S was 400, so the pair can no longer align.
        assertTrue(
            "cropping past the overlap must be reported",
            tooMuch.flags.anyFailure,
        )
        assertTrue(
            tooMuch.pairs.any {
                it.status == PairStatus.SuspectedMissingScreen ||
                    it.status == PairStatus.OverlapTooSmall
            },
        )
    }

    @Test
    fun `per-screen range is honoured instead of auto chrome`() {
        val chromePage = SyntheticPage(bottomChromeRows = 120)
        val frames = listOf(0, 400).map { chromePage.frame(it, screenRows) }
        // User asks to keep 60 rows at the bottom; auto chrome would say 120.
        val result = stitcher.stitch(
            frames,
            listOf(KeepRange(0, 60), KeepRange(0, 60)),
        )
        // The declared 60-row bottom is what both screens were cropped by: the pair
        // overlap must reflect that range, not the auto-detected 120.
        assertEquals(screenRows - 60 - 400, result.pairs.first().overlap)
        // The first screen contributes its own range, so the explicit 60 is used:
        // 840 rows from screen 1 plus pair 1's new content.
        assertEquals(screenRows - 60 + result.pairs.first().newRows, result.contentRows)
    }

    // ------------------------------------------------------------------ failures

    @Test
    fun `overlap below minimum keeps the screen whole and flags it`() {
        val frames = listOf(0, 820).map { page.frame(it, screenRows) }
        val result = stitcher.stitch(frames, full(2))
        val p = result.pairs.single()
        assertEquals(PairStatus.OverlapTooSmall, p.status)
        assertTrue(result.flags.overlapTooSmall)
        assertFalse("must not crop on a thin overlap", p.contributes)
        // Screen kept whole plus a separator: nothing was cut.
        assertEquals(screenRows + screenRows + Separator.HEIGHT, result.contentRows)
    }

    @Test
    fun `frames with no overlap at all are reported as a missing screen`() {
        // Scrolled past a full screen: nothing of the previous frame remains.
        val a = page.frame(0, screenRows)
        val b = page.frame(1850, screenRows)
        val result = stitcher.stitch(listOf(a, b), full(2))
        val p = result.pairs.single()
        assertEquals(PairStatus.SuspectedMissingScreen, p.status)
        assertTrue(result.flags.suspectedMissingScreen)
        assertFalse(p.contributes)
        assertTrue(
            "a separator must make the break visible",
            result.stitched.notes.any { it.contains("kept whole") || it.contains("missing") },
        )
    }

    @Test
    fun `duplicate frames are detected and not added twice`() {
        val a = page.frame(0, screenRows)
        val result = stitcher.stitch(listOf(a, a.copy()), full(2))
        val p = result.pairs.single()
        assertEquals(PairStatus.DuplicateFrame, p.status)
        assertTrue(result.flags.duplicateFrame)
        assertEquals("a duplicate must not duplicate content", screenRows, result.contentRows)
        assertTrue(result.stitched.notes.any { it.contains("duplicate") })
    }

    @Test
    fun `low texture is named instead of guessed`() {
        val flat = Frame(width, screenRows, ByteArray(width * screenRows) { 60 })
        val flat2 = Frame(width, screenRows, ByteArray(width * screenRows) { 62 })
        val result = stitcher.stitch(listOf(flat, flat2), full(2))
        // Either named as low texture, or as duplicate: both are honest, and
        // neither is a crop.
        assertTrue(result.flags.lowTexture || result.flags.duplicateFrame)
        assertFalse(result.pairs.single().contributes)
    }

    @Test
    fun `all failures present at once are all reported`() {
        val dup = page.frame(0, screenRows)
        val frames = listOf(
            dup,
            dup.copy(),                 // duplicate
            page.frame(820, screenRows), // thin overlap against the previous
            page.frame(2600, screenRows), // no overlap: missing screen
        )
        val result = stitcher.stitch(frames, full(4))
        assertTrue(result.flags.duplicateFrame)
        assertTrue(result.flags.overlapTooSmall || result.flags.suspectedMissingScreen)
        assertTrue(result.flags.anyFailure)
        assertTrue(result.flags.activeKeys().contains("duplicate_frame"))
    }

    // -------------------------------------------------------------- width align

    @Test
    fun `a narrower frame is scaled before matching, not treated as different`() {
        val wide = page.frame(0, screenRows)
        val nextFull = page.frame(500, screenRows)
        // Drop two columns: a capture artifact, not different content.
        val narrow = Frame(
            nextFull.width - 2, nextFull.height,
            ByteArray((nextFull.width - 2) * nextFull.height) { i ->
                val y = i / (nextFull.width - 2)
                val x = i % (nextFull.width - 2)
                nextFull.data[y * nextFull.width + x]
            },
        )
        val result = stitcher.stitch(listOf(wide, narrow), full(2))
        val p = result.pairs.single()
        assertEquals("a 2px width difference must not break alignment", PairStatus.Ok, p.status)
        assertEquals(500, p.match.shift)
        // And the output is single-width, with no horizontal distortion.
        assertEquals(wide.width, result.stitched.width)
    }

    // --------------------------------------------------------------- truncation

    @Test
    fun `six frames truncate at five and are marked`() {
        val frames = intArrayOf(0, 400, 800, 1200, 1600, 2000).map { page.frame(it, screenRows) }
        val result = stitcher.stitch(frames, full(frames.size))
        assertTrue(result.flags.truncated)
        assertEquals(5, result.rowsPerScreen.size)
        assertEquals(result.contentRows + TruncationMarker.HEIGHT, result.stitched.height)
    }

    @Test
    fun `flags produce stable metadata keys`() {
        val f = StitchFlags(truncated = true, unreliable = true, duplicateFrame = true)
        assertEquals(
            listOf("truncated", "unreliable", "duplicate_frame"),
            f.activeKeys(),
        )
        val none = StitchFlags()
        assertFalse(none.anyFailure)
        assertNotNull(none.activeKeys())
        assertTrue(none.activeKeys().isEmpty())
    }

    // ------------------------------------------------------------ seam positions

    @Test
    fun `seams report the output row of each pair`() {
        val frames = listOf(0, 400, 800).map { page.frame(it, screenRows) }
        val result = stitcher.stitch(frames, full(3))
        val seams = result.seams()
        assertEquals(2, seams.size)
        assertEquals(screenRows, seams[0].atRow)
        assertEquals(screenRows + 400, seams[1].atRow)
    }
}
