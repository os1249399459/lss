// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/** Capture plan: how many screens to take, and with what step and overlap. */
data class CapturePlan(
    /** Content height of one screen, in rows. */
    val screenRows: Int,
    /** Scroll step: rows the content moves per screen. */
    val step: Int,
    /** Overlap between consecutive screens: screenRows - step. */
    val overlap: Int,
    val overlapMin: Int,
    /** Screens to capture, already capped at maxScreens. */
    val screens: Int,
    /** What the formula said before the cap. */
    val screensUncapped: Int,
    /** True when the cap is what limits us, i.e. the result must be marked. */
    val capApplies: Boolean,
    val totalRowsKnown: Int,
    val hintTolerance: Double,
) {
    /** Search band for the matcher, in rows. */
    val hintLow: Int get() = (step * (1 - hintTolerance)).toInt()
    val hintHigh: Int get() = (step * (1 + hintTolerance)).toInt()
}

object Planner {

    /**
     * n = min(ceil((T - H) / S) + 1, maxScreens)
     *
     * With T unknown (no scroll-range API for a detail page), n is the cap and
     * the session stops earlier when matching fails or the content stops moving.
     *
     * @throws IllegalArgumentException when the requested step leaves less than
     *   the minimum overlap — a step that large cannot be matched reliably.
     */
    fun plan(
        screenRows: Int,
        cfg: CoreConfig = CoreConfig(),
        step: Int = 0,
        totalRowsKnown: Int = 0,
        maxScreens: Int = cfg.maxScreens,
    ): CapturePlan {
        val oMin = cfg.overlapMin(screenRows)
        // Default step: 40% of the screen, i.e. 60% overlap. Long enough to make
        // real progress, short enough that a nested scroller cannot eat it.
        val s = if (step > 0) step else screenRows - maxOf(oMin, (screenRows * 0.4).toInt())
        val o = screenRows - s
        require(o >= oMin) { "overlap $o < overlapMin $oMin for screenRows=$screenRows, step=$s" }
        require(s > 0) { "step must be positive, got $s" }

        val uncapped = if (totalRowsKnown > 0) {
            Math.ceil((totalRowsKnown - screenRows).toDouble() / s).toInt() + 1
        } else {
            maxScreens
        }
        val screens = minOf(uncapped, maxScreens)
        return CapturePlan(
            screenRows = screenRows,
            step = s,
            overlap = o,
            overlapMin = oMin,
            screens = screens,
            screensUncapped = uncapped,
            capApplies = uncapped > maxScreens,
            totalRowsKnown = totalRowsKnown,
            hintTolerance = cfg.hintTolerance,
        )
    }
}
