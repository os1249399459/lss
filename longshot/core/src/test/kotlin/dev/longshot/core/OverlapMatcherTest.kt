package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The matcher contract. Every number here was measured on real captures first
 * (tools/stitchlab/), then frozen so a regression in the Kotlin port fails CI
 * instead of silently producing a seam.
 */
class OverlapMatcherTest {

    private val cfg = CoreConfig()
    private val matcher = OverlapMatcher(cfg)
    private val page = SyntheticPage()
    private val screenRows = 900

    @Test
    fun `recovers exact shift on synthetic content`() {
        // A spread of steps, including one that lands off the downscale grid.
        for (shift in intArrayOf(200, 360, 402, 500, 640)) {
            val a = page.frame(0, screenRows)
            val b = page.frame(shift, screenRows)
            val m = matcher.match(a, b)
            assertTrue("shift=$shift rejected: ${m.reason}", m.accepted)
            assertEquals("shift=$shift", shift, m.shift)
            assertEquals(screenRows - shift, m.overlap)
        }
    }

    @Test
    fun `shift off the downscale grid is refined to the exact row`() {
        // 806 is not a multiple of 4: the coarse pass lands on 804 and the
        // full-resolution refine must recover the real row. Without this the
        // stitcher is off by two rows on every seam of a real capture.
        //
        // Taller frame on purpose: on a 900-row frame, S=806 leaves 94 rows of
        // overlap, below O_MIN=96, so the shift is illegal by construction and a
        // correct matcher MUST reject it. 1200 rows leaves 394.
        val tall = SyntheticPage()
        val a = tall.frame(0, 1200)
        val b = tall.frame(806, 1200)
        val m = matcher.match(a, b)
        assertTrue(m.reason, m.accepted)
        assertEquals(806, m.shift)
        assertEquals(1200 - 806, m.overlap)
    }

    @Test
    fun `shift leaving less than the minimum overlap is refused, not clamped`() {
        // Same arithmetic as the test above, on a short frame: 900 - 806 = 94 < 96.
        val a = page.frame(0, screenRows)
        val b = page.frame(806, screenRows)
        val m = matcher.match(a, b)
        assertFalse("S=806 on a 900-row frame leaves only 94 rows of overlap", m.accepted)
    }

    @Test
    fun `identical frames are rejected with a distinct reason`() {
        val a = page.frame(0, screenRows)
        val m = matcher.match(a, a.copy())
        assertFalse(m.accepted)
        assertEquals("frames_identical", m.reason)
        // Not a threshold failure: re-matching cannot help, the caller must
        // scroll again. Tests encode that distinction because the log line
        // drives the capture loop.
        assertFalse(m.ambiguous)
    }

    @Test
    fun `flat frames are refused as low texture instead of forced`() {
        val flat = Frame(240, screenRows, ByteArray(240 * screenRows) { 120.toByte() })
        val m = matcher.match(flat, flat.copy())
        assertFalse(m.accepted)
        assertTrue(m.reason, m.reason.contains("low_texture") || m.reason == "frames_identical")
    }

    @Test
    fun `hint narrows the search and still finds the true shift`() {
        val a = page.frame(0, screenRows)
        val b = page.frame(400, screenRows)
        val m = matcher.match(a, b, hint = 400)
        assertTrue(m.reason, m.accepted)
        assertEquals(400, m.shift)
    }

    @Test
    fun `a hint outside the true shift does NOT change the answer`() {
        // Updated per Ruling 12.4. The old assertion ("a wrong hint must reject")
        // encoded the pre-11.3 behaviour where a hint pruned the candidate set. Since
        // Ruling 11.3 a hint may order evaluation but never remove evidence, so the
        // correct expectation is full equality with the hintless result -- a stronger
        // claim than the old one, because it forbids both spurious rejection and
        // spurious acceptance.
        val a = page.frame(0, screenRows)
        val b = page.frame(400, screenRows)
        val hintless = matcher.match(a, b)
        for (hint in intArrayOf(200, 400, 5000)) {
            val hinted = matcher.match(a, b, hint = hint)
            assertEquals("hint=$hint changed the verdict", hintless.accepted, hinted.accepted)
            if (hintless.accepted) {
                assertEquals("hint=$hint changed the shift", hintless.shift, hinted.shift)
            }
        }
    }

    @Test
    fun `identical frames are still rejected when bottom chrome is skipped`() {
        val p = SyntheticPage(bottomChromeRows = 120)
        val a = p.frame(0, screenRows)
        val m = matcher.match(a, a.copy(), skipTop = 0, skipBottom = 120)
        assertFalse(m.accepted)
        assertEquals("frames_identical", m.reason)
    }

    @Test
    fun `chrome exclusion does not change the recovered shift`() {
        val p = SyntheticPage(bottomChromeRows = 120)
        val a = p.frame(0, screenRows)
        val b = p.frame(500, screenRows)
        val m = matcher.match(a, b, skipTop = 40, skipBottom = 120)
        assertTrue(m.reason, m.accepted)
        assertEquals(500, m.shift)
    }

    @Test
    fun `overlap below the minimum is rejected`() {
        val a = page.frame(0, screenRows)
        // 20 rows of overlap is below max(96, 8% of 900 = 72) = 96.
        val b = page.frame(screenRows - 20, screenRows)
        val m = matcher.match(a, b)
        assertFalse(m.accepted)
    }
}
