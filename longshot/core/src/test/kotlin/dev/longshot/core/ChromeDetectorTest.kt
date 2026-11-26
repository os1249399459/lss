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
        val chrome = ChromeDetector.detect(listOf(a, a.copyOf()), cfg)
        assertTrue(chrome.bottom <= 900 / 4)
        assertTrue(chrome.top <= 900 / 4)
    }

    @Test
    fun `single frame has no chrome evidence`() {
        val page = SyntheticPage()
        assertEquals(Chrome.NONE, ChromeDetector.detect(listOf(page.frame(0, 900)), cfg))
    }
}
