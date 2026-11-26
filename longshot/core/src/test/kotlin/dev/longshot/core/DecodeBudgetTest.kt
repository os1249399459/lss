package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P8.3 OOM protection. The budget is decided from header sizes BEFORE any decode,
 * so these assertions are the only thing standing between a 4K pick and an
 * OutOfMemoryError on a real phone.
 */
class DecodeBudgetTest {

    private fun s(w: Int, h: Int) = DecodeBudget.Size(w, h)

    @Test
    fun `five phone screenshots decode as-is`() {
        val plan = DecodeBudget.plan(List(5) { s(1080, 2400) })
        assertEquals(1, plan.sampleSize)
        assertFalse(plan.sampled)
        assertEquals("as-is", plan.reason)
    }

    @Test
    fun `five 4K screenshots are sampled until they fit the pixel budget`() {
        val plan = DecodeBudget.plan(List(5) { s(3840, 2160) })
        assertTrue("must downsample", plan.sampled)
        assertTrue(
            "estimated ${plan.estimatedPixels} must fit ${DecodeBudget.MAX_TOTAL_PIXELS}",
            plan.estimatedPixels <= DecodeBudget.MAX_TOTAL_PIXELS,
        )
        assertTrue(
            "sampled width ${3840 / plan.sampleSize} must fit the output width",
            3840 / plan.sampleSize <= DecodeBudget.MAX_OUTPUT_WIDTH,
        )
    }

    @Test
    fun `sample factor is a power of two because BitmapFactory only honours those`() {
        for (count in 1..5) {
            for (w in intArrayOf(1080, 1440, 2000, 3840, 8000)) {
                val plan = DecodeBudget.plan(List(count) { s(w, w * 2) })
                val p = plan.sampleSize
                assertTrue("sample $p for ${w}px x$count is not a power of two",
                    p > 0 && (p and (p - 1)) == 0)
            }
        }
    }

    @Test
    fun `one very wide image is sampled for width even inside the pixel budget`() {
        val plan = DecodeBudget.plan(listOf(s(8000, 1000)))
        assertTrue(plan.sampled)
        assertTrue(8000 / plan.sampleSize <= DecodeBudget.MAX_OUTPUT_WIDTH)
    }

    @Test
    fun `invalid sizes are handled without dividing by zero`() {
        val plan = DecodeBudget.plan(listOf(s(0, 0), s(-1, 5)))
        assertEquals(1, plan.sampleSize)
        assertEquals(0L, plan.estimatedPixels)
    }

    @Test
    fun `an empty pick produces a no-op plan`() {
        val plan = DecodeBudget.plan(emptyList())
        assertEquals(1, plan.sampleSize)
        assertEquals(0L, plan.estimatedPixels)
    }

    @Test
    fun `the plan reports one width per input so the caller can verify a common width`() {
        val plan = DecodeBudget.plan(listOf(s(3840, 2160), s(1080, 2400)))
        assertEquals(2, plan.sampledWidths.size)
        assertTrue(plan.sampledWidths[0] > 0)
        // Different source widths stay different: the stitcher normalises them, this
        // function only decides the decode factor.
        assertTrue(plan.sampledWidths[0] != plan.sampledWidths[1])
    }
}
