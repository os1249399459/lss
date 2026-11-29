// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * Decides how much to downsample before anything is decoded.
 *
 * The input is a set of screenshots the user picked; the output is one sample
 * factor that keeps the whole session inside a pixel budget. This is a decision,
 * so it lives in `:core` and is unit-tested — the alternative is finding out on a
 * phone with an OutOfMemoryError.
 *
 * The budget is expressed in PIXELS, not bytes: five 4K screenshots are 5 x
 * 3840x2160 x 4 B = 166 MB of ARGB, which no mid-range phone will hand out in one
 * allocation even though each individual bitmap fits.
 */
object DecodeBudget {

    /**
     * Total pixels allowed across all screenshots in one session.
     *
     * 30 MP is ~120 MB as ARGB_8888, which is the size that reliably survives on
     * this device class. Above it, sampling is applied.
     */
    const val MAX_TOTAL_PIXELS: Long = 30_000_000L

    /** Widest output we will produce; the composer is width-locked to the input. */
    const val MAX_OUTPUT_WIDTH: Int = 1080

    /** One screenshot's dimensions, read from the header without decoding pixels. */
    data class Size(val width: Int, val height: Int) {
        val pixels: Long get() = width.toLong() * height
        val isValid: Boolean get() = width > 0 && height > 0
    }

    /** What to do for one session. */
    data class Plan(
        /** Power-of-two factor for BitmapFactory.inSampleSize; 1 means decode as-is. */
        val sampleSize: Int,
        /** Why sampling was applied, for the log and the UI banner. */
        val reason: String,
        /** Resulting pixel count after sampling, estimated. */
        val estimatedPixels: Long,
        /** Per-image widths after sampling, in input order. */
        val sampledWidths: IntArray,
    ) {
        val sampled: Boolean get() = sampleSize > 1
        override fun equals(other: Any?): Boolean = this === other
        override fun hashCode(): Int = sampleSize
    }

    /**
     * Chooses a sample factor for the whole session.
     *
     * One factor for all screenshots, not per-image: the stitcher requires every
     * frame to share a width, and mixing scales would make one screen's text a
     * different size than the next.
     *
     * The factor also covers the width rule: a screenshot wider than
     * [MAX_OUTPUT_WIDTH] is sampled until it fits, so the exported image is never
     * silently wider than the preview.
     */
    fun plan(sizes: List<Size>, budgetPixels: Long = MAX_TOTAL_PIXELS): Plan {
        val valid = sizes.filter { it.isValid }
        if (valid.isEmpty()) {
            return Plan(1, "no valid sizes", 0L, IntArray(sizes.size) { 0 })
        }

        val total = valid.sumOf { it.pixels }
        val widest = valid.maxOf { it.width }

        var sample = 1
        // Sampling is a power of two: BitmapFactory only honours powers of two, and
        // an arbitrary factor is silently rounded down, which would break the width
        // guarantee this function promises.
        while (true) {
            val scaledWidth = widest / sample
            val scaledTotal = total / (sample.toLong() * sample)
            val fitsPixels = scaledTotal <= budgetPixels
            val fitsWidth = scaledWidth <= MAX_OUTPUT_WIDTH
            if (fitsPixels && fitsWidth) break
            if (sample >= 16) break
            sample *= 2
        }

        val reason = when {
            sample == 1 -> "as-is"
            total / (sample.toLong() * sample) > budgetPixels -> "budget"
            widest / sample > MAX_OUTPUT_WIDTH -> "width"
            else -> "budget"
        }
        val scaledTotal = total / (sample.toLong() * sample)
        val widths = IntArray(sizes.size) { i ->
            if (sizes[i].isValid) sizes[i].width / sample else 0
        }
        return Plan(sample, reason, scaledTotal, widths)
    }
}
