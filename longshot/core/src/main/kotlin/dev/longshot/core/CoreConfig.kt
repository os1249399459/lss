// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * Tunables. Values are copied from `tools/stitchlab/core.py`, which is the
 * measured oracle — changing one here without re-running the oracle makes the
 * Kotlin core disagree with the tool that validated it.
 */
data class CoreConfig(
    /** Box-average downscale factor for the coarse MAE scan. */
    val downscale: Int = 4,
    /**
     * Max allowed (best MAE / median MAE). The landscape's median is what a
     * WRONG shift scores, so this is a dimensionless "is this shift special"
     * test that survives content differences (video posts vs text posts).
     */
    val maxConfidenceRatio: Double = 0.55,
    /**
     * Maximum mean absolute luma error for two rows to count as the same content.
     *
     * Shared by the matcher (as its acceptance gate) and by the tolerant
     * classifier (to decide whether two screens share content at all), so the two
     * cannot disagree about what "matching" means.
     */
    val maxMae: Double = 6.0,
    /** Best valley must beat the second, non-adjacent valley by this factor. */
    val minAmbiguityGap: Double = 1.25,
    val overlapMinAbs: Int = 96,
    val overlapMinFraction: Double = 0.08,
    /** Max screens per post, including the first. */
    val maxScreens: Int = 5,
    /** Rows tolerated as "the screen did not move". */
    val identicalMae: Double = 1.5,
    /** Mean |dLuma/dx| below this: no usable texture, refuse to match. */
    val lowTextureEdge: Double = 2.0,
    /** Pinned-chrome threshold as a fraction of the pair's median row delta. */
    val pinnedRelativeThreshold: Double = 0.35,
    /** Cap on chrome per side, to avoid classifying an unmoved frame as chrome. */
    val chromeMaxFraction: Double = 0.25,
    /** Search band around a supplied hint. */
    val hintTolerance: Double = 0.35,
    /** Hard ceiling on the composed image, to keep one PNG inside memory. */
    val maxOutputHeight: Int = 32_000,
) {
    /** Minimum overlap for a content height [h]. */
    fun overlapMin(h: Int): Int = maxOf(overlapMinAbs, Math.round(h * overlapMinFraction).toInt())
}
