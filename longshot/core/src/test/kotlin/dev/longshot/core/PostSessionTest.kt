package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Product-rule tests: the 5-screen cap, the truncation marker, unreliable pairs,
 * ordering, and the cap being non-negotiable.
 */
class PostSessionTest {

    private val page = SyntheticPage()
    private val screenRows = 900
    private val width = 240

    private fun shots(offsets: IntArray, chromeRows: Int = 0): List<Shot> =
        offsets.mapIndexed { i, off ->
            Shot(
                id = "s$i",
                frame = (if (chromeRows > 0) SyntheticPage(bottomChromeRows = chromeRows) else page)
                    .frame(off, screenRows),
                takenAtMillis = 1_000L * (i + 1),
                label = "shot${i + 1}",
            )
        }

    @Test
    fun `three screen post stitches with no marker`() {
        val result = PostSession.stitch(shots(intArrayOf(0, 400, 800)))
        assertNotNull(result.stitched)
        assertFalse(result.truncated)
        assertFalse(result.unreliable)
        assertEquals(3, result.screenCount)
        // 900 + 400 + 400
        assertEquals(1700, result.stitched!!.contentRows)
        assertEquals(1700, result.stitched!!.height)
        for (m in result.matches) {
            assertTrue(m.reason, m.accepted)
        }
    }

    @Test
    fun `six screen post truncates at five and is marked`() {
        val result = PostSession.stitch(shots(intArrayOf(0, 400, 800, 1200, 1600, 2000)))
        assertTrue("the cap must be visible in the output", result.truncated)
        assertEquals(5, result.screenCount)
        assertEquals(StopReason.ScreenCap, result.stoppedBy)
        // 900 + 4 * 400 = 2500 content rows, plus the burned-in marker.
        assertEquals(2500, result.stitched!!.contentRows)
        assertEquals(2500 + TruncationMarker.HEIGHT, result.stitched!!.height)
    }

    @Test
    fun `exactly five screens with content remaining is still marked`() {
        val five = shots(intArrayOf(0, 400, 800, 1200, 1600))
        assertFalse(
            "without evidence of more content, a 5-screen post is simply complete",
            PostSession.stitch(five).truncated,
        )
        assertTrue(
            "a 6th screen with new pixels means the cap stopped us",
            PostSession.stitch(five, contentContinues = true).truncated,
        )
    }

    @Test
    fun `cap above the product limit is refused, not clamped`() {
        val five = shots(intArrayOf(0, 400, 800, 1200, 1600))
        try {
            PostSession.stitch(five, maxScreens = 6)
            throw AssertionError("maxScreens=6 must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("product limit"))
        }
    }

    @Test
    fun `unreliable pair is flagged and its screen kept whole`() {
        // Two identical frames: the screen did not move, which is exactly the
        // case where cropping would delete content that never appeared.
        val same = SyntheticPage().frame(0, screenRows)
        val dup = listOf(
            Shot("a", same.copy(), 1L, "shot1"),
            Shot("b", same.copy(), 2L, "shot2"),
        )
        val result = PostSession.stitch(dup)
        assertTrue(result.unreliable)
        assertEquals(StopReason.Unreliable, result.stoppedBy)
        assertEquals(screenRows * 2, result.stitched!!.contentRows)
        assertTrue(result.notes.any { it.contains("kept_whole") })
    }

    @Test
    fun `pinned reply box is excluded once, not once per screen`() {
        val result = PostSession.stitch(shots(intArrayOf(0, 400, 800), chromeRows = 120))
        assertEquals(120, result.chrome.bottom)
        // (900-120) + 400 + 400
        assertEquals(1580, result.stitched!!.contentRows)
    }

    @Test
    fun `ordering prefers the capture sequence over timestamps`() {
        // Same timestamp on every shot, as a gallery multi-pick can produce:
        // a time sort would leave them in arbitrary order.
        val shots = listOf(
            Shot("c", page.frame(800, screenRows), 5_000L, "shot3"),
            Shot("a", page.frame(0, screenRows), 5_000L, "shot1"),
            Shot("b", page.frame(400, screenRows), 5_000L, "shot2"),
        )
        val ordered = PostSession.order(shots)
        assertEquals(listOf("shot1", "shot2", "shot3"), ordered.map { it.label })
        // And that order actually stitches.
        assertTrue(PostSession.stitch(ordered).matches.all { it.accepted })
    }

    @Test
    fun `ordering falls back to timestamps when labels carry no sequence`() {
        val shots = listOf(
            Shot("b", page.frame(400, screenRows), 2_000L, "IMG_B"),
            Shot("a", page.frame(0, screenRows), 1_000L, "IMG_A"),
        )
        assertEquals(listOf("IMG_A", "IMG_B"), PostSession.order(shots).map { it.label })
    }

    @Test
    fun `natural key sorts numbered labels numerically`() {
        val labels = listOf("shot10", "shot9", "shot1")
        assertEquals(
            listOf("shot1", "shot9", "shot10"),
            labels.sortedBy { PostSession.naturalKey(it) },
        )
    }

    @Test
    fun `single shot produces no matches and no marker`() {
        val result = PostSession.stitch(shots(intArrayOf(0)))
        assertEquals(0, result.matches.size)
        assertEquals(1, result.screenCount)
        assertFalse(result.truncated)
        assertEquals(screenRows, result.stitched!!.contentRows)
    }
}
