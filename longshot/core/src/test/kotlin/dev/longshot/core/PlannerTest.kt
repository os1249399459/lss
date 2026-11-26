package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Planner contract: n / S / O, and the 5-screen cap.
 */
class PlannerTest {

    private val cfg = CoreConfig()

    @Test
    fun `default step leaves at least the minimum overlap`() {
        val p = Planner.plan(screenRows = 2200, cfg = cfg)
        assertTrue(p.overlap >= p.overlapMin)
        assertEquals(p.screenRows - p.step, p.overlap)
        // Default step is 60% of the screen, i.e. 40% overlap: 2200 -> 1320 + 880.
        assertEquals(1320, p.step)
        assertEquals(880, p.overlap)
    }

    @Test
    fun `n is derived from total height when known`() {
        // T = 10000, H = 2200, S = 1320 -> ceil(7800/1320)+1 = 7 -> capped at 5.
        val p = Planner.plan(screenRows = 2200, cfg = cfg, totalRowsKnown = 10_000)
        assertEquals(7, p.screensUncapped)
        assertEquals(5, p.screens)
        assertTrue(p.capApplies)
    }

    @Test
    fun `short page does not hit the cap`() {
        // T = 3000, H = 2200, S = 1320 -> ceil(800/1320)+1 = 2.
        val p = Planner.plan(screenRows = 2200, cfg = cfg, totalRowsKnown = 3_000)
        assertEquals(2, p.screensUncapped)
        assertEquals(2, p.screens)
        assertFalse(p.capApplies)
    }

    @Test
    fun `unknown total height plans the full cap`() {
        val p = Planner.plan(screenRows = 2200, cfg = cfg)
        assertEquals(5, p.screens)
    }

    @Test
    fun `step that erases the overlap is refused`() {
        try {
            Planner.plan(screenRows = 2200, cfg = cfg, step = 2150)
            throw AssertionError("expected the planner to refuse a 50px overlap")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("overlap"))
        }
    }

    @Test
    fun `hint band brackets the step`() {
        val p = Planner.plan(screenRows = 2200, cfg = cfg, step = 1320)
        assertTrue(p.hintLow < p.step)
        assertTrue(p.hintHigh > p.step)
        assertTrue(p.hintLow >= cfg.overlapMin(p.screenRows) - p.screenRows + p.step)
    }
}
