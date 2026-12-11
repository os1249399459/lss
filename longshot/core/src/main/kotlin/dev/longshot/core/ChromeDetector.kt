// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * Rows of pinned chrome at the top and bottom of a session.
 *
 * Pinned chrome (a nav bar, a reply box) is identical at the SAME row index in
 * consecutive frames: it does not move, so searching with the scroll shift
 * applied finds nothing. The threshold is relative to the pair's median row
 * difference — a real footer has a blurred backdrop and a counter that ticks, so
 * "identical" rows there differ by 1-3 luma levels while content rows differ by
 * 20-40. An absolute cut at 3 missed the reply box completely, which is exactly
 * how the same footer ended up copied into every seam.
 */
data class Chrome(
    val top: Int,
    val bottom: Int,
    val evidence: Map<String, Any> = emptyMap(),
    /**
     * How many distinct bottom heights the pairs actually measured, ignoring zeros.
     *
     * The bars the user sees are not always the same height: X hides its nav bar
     * while scrolling, so one capture shows reply box + nav and the next the reply
     * box alone. [bottom] is the MAX of those measurements (see [ChromeDetector.detect]),
     * which keeps the output clean; this tells the caller the crop was
     * conservative rather than exact.
     */
    val distinctBottoms: Int = 0,
    /** Largest measured bottom, or 0 when nothing was measured. */
    val maxBottom: Int = 0,
    /** Smallest NON-ZERO measured bottom, or 0 when nothing was measured. */
    val minBottom: Int = 0,
) {
    /**
     * True when the frames disagreed about how tall the bottom UI is.
     *
     * Conservative cropping is safe but destructive: the tall frame's inset is
     * applied to every frame, so the short frame loses that much real content. The
     * UI must say so instead of letting the user discover it in the preview.
     */
    val unevenBottom: Boolean
        get() = minBottom > 0 && maxBottom > minBottom * 3 / 2


    companion object {
        val NONE = Chrome(0, 0)
    }
}

object ChromeDetector {

    /** Rows shorter than this are noise, not a bar. */
    private const val MIN_BAR_ROWS = 40

    /**
     * Confirms that a candidate run is a real bar rather than a quiet stretch of
     * content, by checking the quiet is spread through the run and not confined
     * to one end.
     *
     * One flat gap row at the boundary of a reply box is normal and harmless
     * (excluding it costs nothing). A run whose rows are MOSTLY loud is content,
     * and excluding it would cut real text out of the page.
     */
    private fun confirmRun(diff: DoubleArray, run: Int, thr: Double, fromTop: Boolean): Int {
        if (run < MIN_BAR_ROWS) return run
        var quiet = 0
        for (i in 0 until run) {
            val idx = if (fromTop) i else diff.size - 1 - i
            if (diff[idx] <= thr * 2) quiet++
        }
        // A genuine bar is quiet throughout; if most of the run is loud, it is
        // content that merely starts flat, so refuse the whole run.
        return if (quiet * 2 >= run) run else 0
    }

    /**
     * Measures the BOTTOM pinned bar (a reply box).
     *
     * Only the bottom is measured, because only the bottom is measurable: the
     * frame edge IS the bar edge there. The top bar is not inferred from pixels —
     * a top bar is not flat inside (header block, icons, status strip), the row
     * beneath it can legitimately be a blank line, and row coverage cannot
     * separate a bar (0.86) from dense text (0.90). On a device the top inset is
     * known exactly from the window insets, so callers pass it via [declaredTop]
     * instead of accepting a guess: a wrong top crop costs rows on every screen.
     */
    fun detect(
        frames: List<Frame>,
        cfg: CoreConfig = CoreConfig(),
        declaredTop: Int = 0,
    ): Chrome {
        if (frames.size < 2) return Chrome.NONE
        val tops = ArrayList<Int>()
        val bottoms = ArrayList<Int>()
        for (i in 1 until minOf(frames.size, 3)) {
            val a = frames[i - 1]
            val b = frames[i]
            if (a.width != b.width || a.height != b.height) continue
            val diff = DoubleArray(a.height)
            for (y in 0 until a.height) {
                val off = y * a.width
                var sum = 0L
                for (x in 0 until a.width) {
                    sum += Math.abs(
                        (a.data[off + x].toInt() and 0xFF) - (b.data[off + x].toInt() and 0xFF)
                    )
                }
                diff[y] = sum.toDouble() / a.width
            }
            val sorted = diff.sortedArray()
            val median = sorted[sorted.size / 2]
            val thr = median * cfg.pinnedRelativeThreshold
            val limit = (a.height * cfg.chromeMaxFraction).toInt()

            var top = 0
            while (top < limit && diff[top] < thr) top++
            var bottom = 0
            while (bottom < limit && diff[a.height - 1 - bottom] < thr) bottom++

            // Confirm the run covers most of its own rows: a stretch of quiet
            // CONTENT must not be excluded as chrome, or real text is cut.
            bottom = confirmRun(diff, bottom, thr, fromTop = false)
            bottoms.add(bottom)
        }
        if (bottoms.isEmpty()) return Chrome.NONE
        // MEDIAN run across the pairs.
        //
        // Chrome is constant for the session, so every pair should measure the
        // same height; the disagreements are noise from quiet CONTENT rows next
        // to the bar. Measured on a real capture the four pairs were
        // [242, 240, 242, 242] — min() would leave 2 rows of the reply box inside
        // the content (a duplicated sliver at every seam) and max() would cut 2
        // rows of real text on a screen whose bar measured long. The median is
        // both robust to one bad pair and unbiased, which neither extreme is.
        // LOWER median on purpose: with two pairs an upper median picks the
        // larger measurement, which is exactly the over-crop this is guarding
        // against. On the real four-pair capture [242,240,242,242] the lower
        // median is still 242, so the correct case is unaffected.
        // A ZERO here means "this pair could not see the bar", not "the bar is zero
        // rows". Folding the two together and taking a lower median made a session-wide
        // zero out of [169, 0]: measured on a real X capture, pair 1 saw the 169-row
        // navigation bar and pair 2 did not, so the bar was never cut and the 27-luma
        // difference it contributes pushed the seam into a false rejection.
        //
        // Detection is per-pair and the bar is constant for the session, so the
        // session value is the consensus of the pairs that SAW something.
        val seen = bottoms.filter { it > 0 }
        // MAX, not median.
        //
        // The bottom UI is not constant across a real session: X hides its nav bar
        // while scrolling, so one pair measures reply box + nav and another the
        // reply box alone. A median picked the MUCH-LOWER value on a two-pair
        // session, so the tall frame's nav bar was never cut and survived into the
        // output at every seam.
        //
        // Taking the max guarantees no bar is left behind. The cost is explicit:
        // the shorter-bottomed frames lose rows of real content equal to the
        // difference, which [Chrome.unevenBottom] reports so the UI can warn and
        // the user can adjust the crop by hand.
        //
        // This deliberately overrides the earlier median choice, which was correct
        // for a session whose bar really is constant (four measured pairs agreed at
        // [242,240,242,242]) but wrong as soon as the bar is dynamic.
        // MAX when the frames GENUINELY disagree, median-ish otherwise.
        //
        // A pure max is not robust: on a session whose bar is constant the pairs
        // still disagree by a few rows, because one pair's trailing run can absorb
        // part of a paragraph gap. Measured: a constant 120-row bar produced
        // [120, 131], and a raw max cropped 11 rows of real content.
        //
        // So the spread decides. A difference of 1.5x or more means the bar itself
        // changed height (nav bar shown vs hidden) and no bar may be left behind --
        // take the max. A smaller spread is measurement noise on a constant bar --
        // take the lower value, which is the unbiased one and what shipped before.
        val maxSeen = seen.maxOrNull() ?: 0
        val minSeen = seen.minOrNull() ?: 0
        val genuinelyDifferent = minSeen > 0 && maxSeen > minSeen * 3 / 2
        val bottomRun = if (genuinelyDifferent) maxSeen else minSeen
        val top = declaredTop.coerceAtLeast(0)

        // DEFAULT TO ZERO when the measurement is not trustworthy.
        //
        // A wrong crop silently deletes real content, and on a real X capture it is
        // the common case: the floating composer is pinned to the SCREEN bottom, not
        // to the page, so it appears at different OVERLAP positions in the two frames
        // and the pair measures nothing (measured: runs_bottom=[0] on a real pair).
        // Forcing a crop out of that is guessing. Zero means "the engine did not find
        // a bar", and the UI then tells the user to trim by hand -- a wrong answer
        // here costs content, an absent answer costs a manual step.
        //
        // The floor below is what makes a measurement count at all: a run shorter
        // than MIN_BAR_ROWS is indistinguishable from an inter-line gap.
        val bottom = if (bottomRun >= MIN_BAR_ROWS) bottomRun else 0
        return Chrome(
            top = top,
            bottom = bottom,
            evidence = mapOf("runs_bottom" to bottoms),
            distinctBottoms = seen.distinct().size,
            maxBottom = bottomRun,
            minBottom = seen.minOrNull() ?: 0,
        )
    }
}
