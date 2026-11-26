package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8.3 auto-sort. The failure this prevents is silent: a 3-1-2 pick produces a
 * stitched image whose middle screen sits above the first, which looks like a
 * matcher bug rather than an ordering bug.
 */
class CaptureOrderTest {

    private fun item(id: String, t: Long = 0L, name: String = "") =
        CaptureOrder.Item(id = id, takenAtMillis = t, displayName = name)

    @Test
    fun `reverse selection is reordered chronologically`() {
        val picked = listOf(item("3", 3000), item("1", 1000), item("2", 2000))
        val sorted = CaptureOrder.sort(picked)
        assertEquals(listOf("1", "2", "3"), sorted.items.map { it.id })
        assertEquals(CaptureOrder.Source.Timestamp, sorted.source)
        assertTrue(sorted.notes.isEmpty())
    }

    @Test
    fun `a partial timeline falls back to filenames instead of pinning unknowns to one end`() {
        // Two shots have a timestamp, one does not. Sorting by time alone would put
        // the untimed one either first or last, which is worse than a name sort.
        val picked = listOf(
            item("b", t = 2000, name = "Screenshot_20251126-100200.png"),
            item("a", t = 0, name = "Screenshot_20251126-100100.png"),
            item("c", t = 3000, name = "Screenshot_20251126-100300.png"),
        )
        val sorted = CaptureOrder.sort(picked)
        assertEquals(listOf("a", "b", "c"), sorted.items.map { it.id })
        assertEquals(CaptureOrder.Source.Filename, sorted.source)
        assertTrue(sorted.notes.any { it.startsWith("timestamp_partial") })
    }

    @Test
    fun `no timestamps and no filename times keeps the selected order and says so`() {
        val picked = listOf(item("x", name = "IMG_B"), item("y", name = "IMG_A"))
        val sorted = CaptureOrder.sort(picked)
        assertEquals(listOf("x", "y"), sorted.items.map { it.id })
        assertEquals(CaptureOrder.Source.Input, sorted.source)
        assertTrue(sorted.notes.any { it.contains("order_kept_as_selected") })
    }

    @Test
    fun `user order is respected over timestamps`() {
        val picked = listOf(item("2", 2000), item("1", 1000))
        val sorted = CaptureOrder.sort(picked, respectUserOrder = true)
        assertEquals(listOf("2", "1"), sorted.items.map { it.id })
        assertEquals(CaptureOrder.Source.UserOrder, sorted.source)
    }

    @Test
    fun `filename timestamps are parsed from the shapes that actually occur`() {
        assertEquals(
            CaptureOrder.filenameMillis("Screenshot_20251126-171900.png"),
            CaptureOrder.filenameMillis("截图_20251126_171900.png"),
        )
        assertEquals(
            CaptureOrder.filenameMillis("20251126_171900"),
            CaptureOrder.filenameMillis("Screenshot_20251126-171900"),
        )
        assertNull(CaptureOrder.filenameMillis("IMG_0001.png"))
        assertNull(CaptureOrder.filenameMillis("Screenshot_20251399-999999.png"))
    }

    @Test
    fun `ordering is stable for equal timestamps`() {
        val picked = listOf(
            item("shot10", 1000, "shot10.png"),
            item("shot9", 1000, "shot9.png"),
        )
        // Natural order, so shot9 precedes shot10 rather than the other way round.
        assertEquals(listOf("shot9", "shot10"), CaptureOrder.sort(picked).items.map { it.id })
    }
}
