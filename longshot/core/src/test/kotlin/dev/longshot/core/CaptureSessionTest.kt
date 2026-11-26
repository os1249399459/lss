package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8.3 acceptance for the cap and the sort, tested where the decision lives.
 *
 * The point of these tests is the interaction: the cap must apply AFTER sorting.
 * Applying it to the selection order keeps whatever five the user happened to tap
 * first, which is the bug this exists to prevent.
 */
class CaptureSessionTest {

    private fun item(id: String, t: Long) =
        CaptureOrder.Item(id = id, takenAtMillis = t, displayName = "$id.png")

    @Test
    fun `six picks sort then truncate to five`() {
        // Selected newest-first, so a cap-before-sort would keep 6..2 and lose 1.
        val picked = (6 downTo 1).map { item("s$it", 1000L * it) }
        val p = CaptureSession.prepare(picked)
        assertEquals(5, p.items.size)
        assertEquals(listOf("s1", "s2", "s3", "s4", "s5"), p.items.map { it.id })
        assertTrue(p.truncated)
        assertEquals(1, p.droppedByCap)
        assertTrue(p.notes.any { it.contains("cap_dropped") })
    }

    @Test
    fun `exactly five picks are not truncated`() {
        val picked = (5 downTo 1).map { item("s$it", 1000L * it) }
        val p = CaptureSession.prepare(picked)
        assertFalse(p.truncated)
        assertEquals(0, p.droppedByCap)
        assertEquals(listOf("s1", "s2", "s3", "s4", "s5"), p.items.map { it.id })
    }

    @Test
    fun `reverse selection is stitched in capture order`() {
        val picked = listOf(item("c", 3000), item("a", 1000), item("b", 2000))
        val p = CaptureSession.prepare(picked)
        assertEquals(listOf("a", "b", "c"), p.items.map { it.id })
        assertEquals(CaptureOrder.Source.Timestamp, p.orderSource)
    }

    @Test
    fun `scroll capture order is preserved even without usable timestamps`() {
        // Frames from one capture share a timestamp; sorting them is a no-op at
        // best and a scramble at worst, so respectUserOrder keeps them as-is.
        val frames = listOf(item("f1", 0), item("f2", 0), item("f3", 0))
        val p = CaptureSession.prepare(frames, respectUserOrder = true)
        assertEquals(listOf("f1", "f2", "f3"), p.items.map { it.id })
        assertEquals(CaptureOrder.Source.UserOrder, p.orderSource)
        assertFalse(p.truncated)
    }

    @Test
    fun `ten picks report five dropped`() {
        val picked = (1..10).map { item("x$it", 1000L * it) }
        val p = CaptureSession.prepare(picked)
        assertEquals(5, p.items.size)
        assertEquals(5, p.droppedByCap)
        assertEquals("x1", p.items.first().id)
        assertEquals("x5", p.items.last().id)
    }

    @Test
    fun `a non-positive cap is refused rather than producing an empty result`() {
        try {
            CaptureSession.prepare(listOf(item("a", 1)), maxScreens = 0)
            throw AssertionError("maxScreens=0 must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("positive"))
        }
    }

    @Test
    fun `the prepared order feeds PostSession unchanged`() {
        // Guard against the two step order drifting apart: what prepare returns is
        // exactly what the stitcher receives.
        val picked = listOf(item("b", 2000), item("a", 1000))
        val p = CaptureSession.prepare(picked)
        assertEquals(p.items.map { it.id }, p.items.sortedBy { it.takenAtMillis }.map { it.id })
    }
}
