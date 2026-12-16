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

    // ------------------------------------------- §5.3 floating-composer boundary
    //
    // CHARACTERIZATION TEST, not a feature.
    //
    // The X floating composer (the reply box) sits at the SCREEN bottom in every
    // capture and is redrawn between captures (cursor, counter, icons), so it is
    // identical in neither frame and pinned-row detection measures nothing. The
    // v1.1.0 contract is that the engine REFUSES TO GUESS: detect() must return 0
    // and the UI asks the user to crop by hand. This test pins that contract; it
    // is the only thing standing between "honest" and a silent wrong crop.
    //
    // If this ever becomes non-zero, re-validate on device before celebrating:
    // the synthetic pair below is a redrawn composer, and a non-zero answer means
    // the detector has started claiming a bar it cannot actually locate.
    @Test
    fun `the floating composer is not measured`() {
        // Both frames carry a composer band at the SAME screen rows, but each
        // frame's band is drawn differently (a redraw). The page above scrolls.
        val page = SyntheticPage(bottomChromeRows = 0)
        val composerRows = 80
        fun withComposer(offset: Int, seed: Int): Frame {
            val base = page.frame(offset, 900)
            val d = base.data.copyOf()
            val rnd = java.util.Random(seed.toLong())
            for (y in (900 - composerRows) until 900) {
                for (x in 0 until base.width) d[y * base.width + x] = (rnd.nextInt(256)).toByte()
            }
            return Frame(base.width, base.height, d)
        }
        val a = withComposer(0, 1)
        val b = withComposer(400, 2)

        val chrome = ChromeDetector.detect(listOf(a, b), cfg)

        // The contract: unmeasurable floating UI is NOT guessed at.
        // If this becomes non-zero, re-validate on device before celebrating.
        assertEquals(
            "a per-frame redrawn composer is unmeasurable: detect() must stay 0",
            0,
            chrome.bottom,
        )
        assertEquals("top comes only from the declared inset", 0, chrome.top)
    }
}
