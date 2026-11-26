package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Composition contract: the retain rule, the height invariant, the 5-screen cap
 * and the truncation marker.
 */
class LongComposerTest {

    private val cfg = CoreConfig()
    private val matcher = OverlapMatcher(cfg)
    private val page = SyntheticPage()
    private val screenRows = 900
    private val width = 240

    private fun session(offsets: IntArray): Pair<List<Frame>, List<Match>> {
        val frames = offsets.map { page.frame(it, screenRows) }
        val matches = (1 until frames.size).map { matcher.match(frames[it - 1], frames[it]) }
        return frames to matches
    }

    @Test
    fun `output height equals the sum of retained rows`() {
        val offsets = intArrayOf(0, 400, 800, 1200)
        val (frames, matches) = session(offsets)
        val out = LongComposer(width).compose(frames, matches, Chrome.NONE)
        // First screen keeps all rows; each accepted pair adds exactly S.
        val expected = screenRows + matches.filter { it.accepted }.sumOf { it.shift }
        assertEquals(expected, out.contentRows)
        assertEquals(expected, out.height)
        assertEquals(expected, out.rowsPerFrame.sum())
        assertFalse(out.truncated)
    }

    @Test
    fun `content is contiguous with no duplicated or skipped rows`() {
        val offsets = intArrayOf(0, 400, 800)
        val (frames, matched) = session(offsets)
        val out = LongComposer(width).compose(frames, matched, Chrome.NONE)
        // Row y of the output must equal page row y: that is the whole point of
        // the retain rule, and the single check that catches a wrong cursor.
        for (y in 0 until out.contentRows) {
            val got = out.data[y * width].toInt() and 0xFF
            val want = page.luma(0, y)
            assertEquals("row $y diverged", want, got)
        }
    }

    @Test
    fun `five screen cap truncates and appends the marker`() {
        val offsets = IntArray(5) { it * 400 } // exactly 5
        val (frames, matches) = session(offsets)
        val five = LongComposer(width).compose(frames, matches, Chrome.NONE, maxScreens = 5)
        assertFalse("exactly 5 screens must not be marked", five.truncated)
        assertEquals(TruncationMarker.HEIGHT, 96)

        // A 6th frame exists: the result must be marked and must not grow.
        val sixOffsets = IntArray(6) { it * 400 }
        val (frames6, matches6) = session(sixOffsets)
        val six = LongComposer(width).compose(frames6, matches6, Chrome.NONE, maxScreens = 5)
        assertTrue("6 frames must be marked truncated", six.truncated)
        assertEquals(five.contentRows, six.contentRows)
        assertEquals(five.contentRows + TruncationMarker.HEIGHT, six.height)
        assertTrue(six.notes.any { it.contains("truncated") })
    }

    @Test
    fun `marker is visible ink, not a white bar`() {
        val bar = TruncationMarker.paint(width, 1000, "TRUNCATED AT 5 SCREENS")
        assertEquals(TruncationMarker.HEIGHT, bar.rows)
        val dark = bar.data.count { (it.toInt() and 0xFF) < 128 }
        assertTrue("marker has no glyph pixels", dark > 100)
        // The top rule must be solid black across the full width.
        for (x in 0 until width) {
            assertEquals(0, bar.data[x].toInt())
        }
    }

    @Test
    fun `rejected frame is kept whole and flagged, never cropped`() {
        val frames = listOf(page.frame(0, screenRows), page.frame(400, screenRows))
        // Deliberately wrong match, as a failed alignment would produce.
        val bad = listOf(Match.reject("weak_match(conf=0.90>0.55)"))
        val out = LongComposer(width).compose(frames, bad, Chrome.NONE)
        assertEquals(screenRows * 2, out.contentRows)
        assertTrue(out.notes.any { it.contains("kept_whole") })
    }

    @Test
    fun `pinned bottom chrome is excluded from composed content`() {
        val p = SyntheticPage(bottomChromeRows = 120)
        val frames = listOf(p.frame(0, screenRows), p.frame(400, screenRows))
        val chrome = Chrome(top = 0, bottom = 120)
        val matches = (1 until frames.size).map {
            matcher.match(frames[it - 1], frames[it], chrome.top, chrome.bottom)
        }
        val out = LongComposer(width).compose(frames, matches, chrome)
        // 900 - 120 content rows on screen 1, then +400 for the second screen.
        assertEquals(screenRows - 120 + 400, out.contentRows)
    }

    @Test
    fun `height cap stops composition instead of overflowing`() {
        val offsets = intArrayOf(0, 400, 800)
        val (frames, matches) = session(offsets)
        val out = LongComposer(width, maxHeight = 1200).compose(frames, matches, Chrome.NONE)
        assertTrue(out.contentRows <= 1200)
        assertEquals(out.contentRows, out.rowsPerFrame.sum())
    }

    @Test
    fun `six screens truncate at five and keep the first five`() {
        val offsets = IntArray(6) { it * 400 }
        val (frames, matches) = session(offsets)
        val out = LongComposer(width).compose(frames, matches, Chrome.NONE, maxScreens = 5)
        assertEquals(5, out.rowsPerFrame.size)
        assertTrue(out.truncated)
        // The truncated output must end exactly 5 screens in, plus the marker.
        assertEquals(screenRows + 400 * 4 + TruncationMarker.HEIGHT, out.height)
    }

    @Test
    fun `truncation marker survives as pixels in the composed image`() {
        val offsets = IntArray(6) { it * 400 }
        val (frames, matches) = session(offsets)
        val out = LongComposer(width).compose(frames, matches, Chrome.NONE, maxScreens = 5)
        val markerStart = out.contentRows * width
        val markerRows = (markerStart until out.data.size step width)
            .map { out.data[it].toInt() and 0xFF }
        // Bar background is white (0xFF); glyph rows contain black pixels.
        assertTrue("no white bar background", markerRows.any { it == 0xFF })
        val darkCount = out.data.copyOfRange(markerStart, out.data.size).count { (it.toInt() and 0xFF) == 0 }
        assertTrue("marker has no glyph ink", darkCount > 100)
    }

    @Test
    fun `unreliable match keeps the screen whole and sets the flag`() {
        val frames = listOf(page.frame(0, screenRows), page.frame(400, screenRows))
        val unreliable = listOf(
            Match(
                accepted = false, shift = 0, overlap = 0,
                mae = 30.0, medianMae = 34.0, confidence = 0.88,
                reason = "weak_match(conf=0.88>0.55)", ambiguous = false,
            )
        )
        val out = LongComposer(width).compose(frames, unreliable, Chrome.NONE)
        assertEquals(screenRows * 2, out.contentRows)
        assertFalse(out.truncated)
        assertTrue(out.notes.any { it.contains("kept_whole") })
    }

    @Test
    fun `exactly five screens with more content is marked truncated`() {
        val offsets = IntArray(5) { it * 400 }
        val (frames, matches) = session(offsets)
        // Same five frames, two different truths about the page.
        val complete = LongComposer(width).compose(frames, matches, Chrome.NONE, maxScreens = 5)
        assertFalse("no evidence of more content -> not truncated", complete.truncated)

        val capped = LongComposer(width).compose(
            frames, matches, Chrome.NONE, maxScreens = 5, contentContinues = true,
        )
        assertTrue("cap hit with content remaining -> truncated", capped.truncated)
        assertEquals(complete.contentRows, capped.contentRows)
        assertEquals(complete.height + TruncationMarker.HEIGHT, capped.height)
    }
}
