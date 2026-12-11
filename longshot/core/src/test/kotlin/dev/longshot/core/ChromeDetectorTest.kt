package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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

    @Test
    fun `a blank post is not cropped into oblivion`() {
        // A post with no text and no bars has nothing to remove. A detector that keys
        // on "uniform rows" alone classifies the whole screen as one bar and deletes
        // the image; the zero floor plus the MIN_BAR_ROWS minimum prevent it.
        val flat = Frame(240, 900, ByteArray(240 * 900) { 14.toByte() })
        val chrome = ChromeDetector.detect(listOf(flat, flat.copy()), cfg)
        assertEquals("a blank frame has no bar", 0, chrome.bottom)
    }

    @Test
    fun `a paragraph ending in blank rows is not mistaken for a bar`() {
        // The page's last paragraph can run out into blank rows. Cropping them as
        // chrome deleted 63 rows of real content in an earlier iteration; the
        // MIN_BAR_ROWS floor and the relative threshold keep the measurement at zero.
        val page = SyntheticPage(bottomChromeRows = 0)
        val chrome = ChromeDetector.detect(listOf(page.frame(0, 900), page.frame(400, 900)), cfg)
        assertEquals("no bar exists on this page", 0, chrome.bottom)
    }
}
