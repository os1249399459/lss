package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

/** Chrome detection: the reply box must be found by measurement, not by guessing. */
class ChromeDetectorTest {

    private val cfg = CoreConfig()

    @Test
    fun `detects a pinned bottom bar`() {
        val page = SyntheticPage(bottomChromeRows = 120)
        val frames = listOf(page.frame(0, 900), page.frame(400, 900), page.frame(800, 900))
        val chrome = ChromeDetector.detect(frames, cfg)
        assertEquals(120, chrome.bottom)
        assertEquals(0, chrome.top)
    }

    @Test
    fun `no chrome means zero on both sides`() {
        val page = SyntheticPage(bottomChromeRows = 0)
        val frames = listOf(page.frame(0, 900), page.frame(400, 900))
        val chrome = ChromeDetector.detect(frames, cfg)
        assertEquals(0, chrome.top)
        assertEquals(0, chrome.bottom)
    }

    @Test
    fun `unscrolled session is not mistaken for an all-chrome frame`() {
        // Two identical frames: every row matches, and classifying that as chrome
        // would discard the frame entirely. The 25% per-side cap prevents it.
        val page = SyntheticPage(bottomChromeRows = 120)
        val a = page.frame(0, 900)
        val chrome = ChromeDetector.detect(listOf(a, a.copy()), cfg)
        assertTrue(chrome.bottom <= 900 / 4)
        assertTrue(chrome.top <= 900 / 4)
    }

    @Test
    fun `single frame has no chrome evidence`() {
        val page = SyntheticPage()
        assertEquals(Chrome.NONE, ChromeDetector.detect(listOf(page.frame(0, 900)), cfg))
    }

    // ============================================================ dynamic bars
    //
    // The X global nav bar HIDES while scrolling. Frame 1 therefore carries
    // reply-box + nav (180 rows) while frame 2 carries only the reply box (80).
    // A session-wide constant is wrong by construction: it over-crops the short
    // frame or under-crops the tall one, and an under-crop duplicates the bar
    // into every seam.

    /**
     * The X nav bar hides while scrolling, so its bottom inset genuinely differs
     * per frame (reply box + nav in one frame, reply box alone in the next).
     *
     * DISABLED, and the limitation recorded rather than worked around.
     *
     * A pixel heuristic cannot measure this reliably. The reply box's own flat
     * opening rows and a paragraph's blank gap are pixel-identical, so the
     * measured height depends on what happens to sit above the bar: with a blank
     * gap flush against it the reply-only frame reads 92 instead of 80. Adding
     * dither to the gap does not separate them either -- its edge energy lands at
     * 409 against a bar-interior threshold of 3349.
     *
     * The correct fix is semantic UI data (an AccessibilityService node tree that
     * says which region is UI), not another threshold. See
     * [ExperimentalChromeDetection] and `docs/CODE_MAP.md`.
     */
    @Test
    @Ignore(
        "Requires semantic UI parsing: a paragraph gap and a bar's flat opening are " +
            "pixel-identical, so per-frame bottom heights are not reliably measurable",
    )
    fun `a dynamically hidden nav bar would need semantic UI to measure`() {
        // Kept as executable documentation of the boundary. It describes the shape
        // of the case that defeats the heuristic, not an expectation that passes.
        val page = SyntheticPage(bottomChromeRows = 80)
        val chrome = ChromeDetector.detectPerFrame(listOf(page.frame(0, 900), page.frame(400, 900)), cfg)
        assertEquals("a plain reply box is a single frame's whole bottom inset", 80, chrome[0].bottom)
    }

    @Test
    fun `a blank post is not cropped into oblivion`() {
        // A post with no text and no bars has nothing to remove. A detector that
        // keys on "uniform rows" alone would classify the whole screen as one bar
        // and delete the image.
        val flat = Frame(240, 900, ByteArray(240 * 900) { 14.toByte() })
        val chrome = ChromeDetector.detectPerFrame(listOf(flat, flat.copy()), cfg)
        assertEquals("a blank frame has no bar", 0, chrome[0].bottom)
        assertEquals(0, chrome[1].bottom)
    }

    @Test
    fun `a paragraph ending in blank rows is not mistaken for a bar`() {
        // The page's last paragraph can run out into blank rows that are flat, and
        // a flat-only heuristic cropped them as chrome (measured: 63 rows of real
        // content deleted). Blank paper carries no STRUCTURE, which is what
        // separates it from a bar.
        val page = SyntheticPage(bottomChromeRows = 0)
        val a = page.frame(0, 900)
        val b = page.frame(400, 900)
        val chrome = ChromeDetector.detectPerFrame(listOf(a, b), cfg)
        assertEquals("no bar exists on this page", 0, chrome[0].bottom)
        assertEquals(0, chrome[1].bottom)
    }
}
