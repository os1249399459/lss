package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.GZIPInputStream

/**
 * Golden test on a REAL capture.
 *
 * `core/src/test/resources/golden/frame*.gray.gz` are five consecutive adb
 * screenshots of one X post detail page (1080x2400, cropped to a 240px-wide
 * column at x=300 with full row resolution, so shifts stay exact).
 *
 * The expected numbers come from `scripts/stitch.py`, which is the validated
 * oracle — this test exists to prove the Kotlin port has not drifted from it.
 * Ground truth for the shifts was established independently of both, by
 * row-median MAE (0.00 at the exact shift) over the full-width capture.
 */
class GoldenRealCaptureTest {

    private val golden: List<Frame> by lazy { load() }

    private fun load(): List<Frame> {
        val meta = javaClass.getResourceAsStream("/golden/meta.json")!!.readBytes().decodeToString()
        val width = Regex("\"width\"\\s*:\\s*(\\d+)").find(meta)!!.groupValues[1].toInt()
        val height = Regex("\"frame_height\"\\s*:\\s*(\\d+)").find(meta)!!.groupValues[1].toInt()
        val frames = ArrayList<Frame>()
        for (i in 1..5) {
            val raw = javaClass.getResourceAsStream("/golden/frame$i.gray.gz")!!.use { ins ->
                GZIPInputStream(ins).use { it.readBytes() }
            }
            assertEquals("fixture frame$i size", width * height, raw.size)
            frames.add(Frame(width, height, raw))
        }
        return frames
    }

    @Test
    fun `fixtures load with the documented geometry`() {
        assertEquals(5, golden.size)
        assertEquals(240, golden[0].width)
        assertEquals(2400, golden[0].height)
    }

    @Test
    fun `shifts match the oracle within 2px on every real pair`() {
        val expected = intArrayOf(799, 802, 803, 801)
        val matcher = OverlapMatcher(CoreConfig())
        for (i in 1 until golden.size) {
            val m = matcher.match(
                prev = golden[i - 1],
                next = golden[i],
                skipTop = 0,
                skipBottom = 242,   // the reply box, measured by chrome detection
                hint = 760,
            )
            assertTrue("pair $i rejected: ${m.reason}", m.accepted)
            val delta = Math.abs(m.shift - expected[i - 1])
            assertTrue(
                "pair $i: recovered S=${m.shift}, oracle says ${expected[i - 1]} (delta $delta > 2)",
                delta <= 2,
            )
            assertEquals("pair $i overlap", 2400 - 242 - m.shift, m.overlap)
            assertTrue("pair $i unreliable: ${m.reason}", m.reliable)
        }
    }

    @Test
    fun `chrome detection finds the reply box on the real capture`() {
        val chrome = ChromeDetector.detect(golden, CoreConfig())
        // The real reply box measures 242 rows; the 25%-per-side cap allows 600.
        assertTrue("bottom chrome ${chrome.bottom} should be ~242", chrome.bottom in 220..260)
        assertEquals(0, chrome.top)
    }

    @Test
    fun `composed height equals the sum of retained rows on the real capture`() {
        val matcher = OverlapMatcher(CoreConfig())
        val chrome = ChromeDetector.detect(golden, CoreConfig())
        val matches = (1 until golden.size).map {
            matcher.match(golden[it - 1], golden[it], chrome.top, chrome.bottom, hint = 760)
        }
        val planner = Planner.plan(
            screenRows = golden[0].height - chrome.top - chrome.bottom,
            cfg = CoreConfig(),
            step = 760,
        )
        assertEquals(2158, planner.screenRows)

        val out = LongComposer(golden[0].width).compose(
            frames = golden,
            matches = matches,
            chrome = chrome,
            maxScreens = 5,
            // The capture step verified a 6th screen had new content (mae 26.0
            // against screen 5), so the cap is what stopped this session.
            contentContinues = true,
        )
        // 2158 + 799 + 802 + 803 + 801
        assertEquals(5363, out.contentRows)
        assertEquals(5363, out.rowsPerFrame.sum())
        // Exactly 5 screens captured of a page that continues -> must be marked.
        assertTrue("5 screens of continuing content must be marked", out.truncated)
        assertEquals(5363 + TruncationMarker.HEIGHT, out.height)
    }

    @Test
    fun `a genuinely repeated pair is reported instead of guessed`() {
        val matcher = OverlapMatcher(CoreConfig())
        // Frame 1 against itself: the exact "the screen did not move" case.
        val m = matcher.match(golden[0], golden[0], skipTop = 0, skipBottom = 242)
        assertFalse(m.accepted)
        assertEquals("frames_identical", m.reason)
    }
}
