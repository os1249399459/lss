// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * Where a pair of frames may align, and which candidate won.
 *
 * The search range is the single most load-bearing decision in the matcher: too
 * narrow and the true shift is never considered, too wide and repetitive content
 * produces an alias a screen away. It is computed once, in one place, so both the
 * 2D and 1D paths obey exactly the same budget.
 */
internal data class SearchRange(
    /** Lowest legal shift in ROWS (always >= 1: a zero shift is "no movement"). */
    val lo: Int,
    /** Highest legal shift in ROWS. */
    val hi: Int,
) {
    val isEmpty: Boolean get() = hi < lo
    val span: Int get() = if (isEmpty) 0 else hi - lo + 1

    companion object {
        /**
         * Bounds imposed by the overlap budget and, when supplied, by the gesture hint.
         *
         * The overlap budget is a product rule: a shift that leaves fewer than
         * [overlapFloor] rows cannot be trusted for cropping, so it is not a
         * candidate at all. The hint narrows the search further, because the swipe is
         * the only thing moving content and its travel is known to within a margin.
         */
        fun of(
            frameRows: Int,
            overlapFloor: Int,
            hint: Int,
            hintTolerance: Double,
        ): SearchRange {
            var lo = 1
            var hi = frameRows - overlapFloor - 1
            if (hint > 0) {
                lo = maxOf(lo, (hint * (1 - hintTolerance)).toInt())
                hi = minOf(hi, (hint * (1 + hintTolerance)).toInt())
            }
            return SearchRange(lo, hi)
        }
    }
}

/**
 * One position in the shift landscape: how badly the frames disagree there.
 *
 * [score] is whatever the strategy measures (MAE for 2D, MAD over a profile for
 * 1D); only its ORDER matters to the search, so the two strategies share the code.
 */
internal data class Candidate(val shift: Int, val score: Double)

/**
 * The outcome of scanning a range: the best shift, its score, the baseline a wrong
 * shift would score, and the closest thing to a rival.
 *
 * Keeping [median] and [second] here rather than recomputing them in each strategy
 * is what lets one confidence/asymmetry rule cover both.
 */
internal data class ScanResult(
    val best: Candidate,
    /**
     * Median score across the whole scan. This is the "what a wrong shift looks
     * like" baseline, so `best.score / median` is a scale-free measure of whether
     * the winner is special. Taken before sorting.
     */
    val median: Double,
    /**
     * Best score among positions at least [rivalGap] rows away from the winner, or
     * +inf when the scan was too short to contain one. A rival nearly as good means
     * the content repeats and neither position can be trusted.
     */
    val rival: Candidate?,
    /** How many positions were scored. */
    val scanned: Int,
    /**
     * Every scored position, unsorted. Kept because the 2D path refines the strongest
     * few SEPARATE valleys to full resolution before judging ambiguity, and those
     * valleys are only knowable here.
     */
    val all: List<Candidate>,
) {
    /**
     * The [n] best positions that are at least [gap] rows apart, best first.
     *
     * The spacing requirement is the point: two positions 4 rows apart are the same
     * valley seen twice, not two competing explanations for the alignment.
     */
    fun topDistinct(n: Int, gap: Int): List<Int> {
        val out = ArrayList<Int>(n)
        for (c in all.sortedBy { it.score }) {
            if (out.size >= n) break
            if (out.all { Math.abs(it - c.shift) >= gap }) out.add(c.shift)
        }
        return out
    }

    val confidence: Double
        get() = if (median > 1e-6) best.score / median else Double.POSITIVE_INFINITY

    /** True when a far-away position scores nearly as well as the winner. */
    fun isAmbiguous(gapFactor: Double): Boolean {
        val r = rival ?: return false
        return r.score < best.score * gapFactor
    }

    /** Ratio of the rival's score to the winner's, for log lines. */
    fun rivalRatio(): Double =
        rival?.let { it.score / maxOf(best.score, 1e-9) } ?: Double.POSITIVE_INFINITY
}

/** Scans a shift range and returns the evidence behind its best candidate. */
internal object ShiftScanner {

    /**
     * @param step scan stride in rows; the winner is reported in real rows
     * @param score produces the disagreement at a candidate shift
     * @param rivalGap minimum row distance for a position to count as a rival
     *
     * Two passes on purpose. A single pass cannot identify the runner-up: it would
     * compare each new position against whatever the best is AT THAT MOMENT, so the
     * row next to the eventual winner gets recorded as a rival before the real
     * winner is seen. That made a perfect match (score 0 against a median of 41)
     * look ambiguous, and cost several rounds of debugging on the device.
     */
    fun scan(
        range: SearchRange,
        step: Int,
        rivalGap: Int,
        score: (shift: Int) -> Double,
    ): ScanResult? {
        if (range.isEmpty) return null
        val scored = ArrayList<Candidate>(range.span / step + 1)
        var s = range.lo
        while (s <= range.hi) {
            val v = score(s)
            if (v.isFinite()) scored.add(Candidate(s, v))
            s += step
        }
        if (scored.isEmpty()) return null

        val sortedScores = scored.map { it.score }.sorted()
        val median = sortedScores[sortedScores.size / 2]
        val best = scored.minByOrNull { it.score } ?: return null

        var rival: Candidate? = null
        for (c in scored) {
            if (Math.abs(c.shift - best.shift) < rivalGap) continue
            if (rival == null || c.score < rival.score) rival = c
        }
        return ScanResult(best, median, rival, scored.size, scored)
    }
}

/**
 * A 2D attempt: either a match, or the reason it did not produce one.
 *
 * The reason is carried instead of being logged inside the strategy, because the
 * caller is what decides whether the 1D fallback runs and what the final `Match`
 * says when it does not.
 */
internal data class PrimaryResult(val match: Match?, val reason: String?)
