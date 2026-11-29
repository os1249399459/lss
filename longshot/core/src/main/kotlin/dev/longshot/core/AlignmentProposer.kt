// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * Proposes the alignment at which the identity statistics are evaluated.
 *
 * The identity statistics answer "does content coincide AT A GIVEN SHIFT". They are
 * only as valid as the alignment they are handed, so this proposer is a load-bearing
 * dependency rather than a convenience: measured on variant (d), the identity scores
 * read 0.0000/1.0000 at the identity shift but an intermediate 0.2102/0.3813 one row
 * away. Both numbers are correct; only one answers the question.
 *
 * Two rules make it trustworthy, both forced by measurement:
 *
 * 1. **Vacuous shifts are excluded from the evidence, never scored as 0.** A shift
 *    whose overlap contains no ink anywhere compares nothing, and "no difference"
 *    there is not a match. Unguarded, variant (j) produced 685 "perfect" shifts, 684
 *    of them vacuous, drowning the single real one.
 * 2. **When every shift is vacuous the answer is "no identifiable alignment", never
 *    the argmin of an excluded set.** Variant (i)'s overlap is blank at every shift;
 *    emitting 599 as a valid proposal would present a number with no evidence behind
 *    it (Ruling 25.3).
 */
object AlignmentProposer {

    /** One evaluated shift and the evidence it carries. */
    data class Candidate(
        val shift: Int,
        /** Profile residual in the 1D signature metric; lower is better. */
        val residual: Double,
        /**
         * Occupied resolution units inside the compared band.
         *
         * Counted as ink-bearing 8x8 blocks plus ink-bearing column bins, NOT as raw
         * pixels: variant (i) carries one antialiased stray pixel in every overlap, and
         * a raw-pixel test treated that as evidence and proposed a shift for content
         * that has none in the band. A stray pixel is below the statistic's resolution,
         * so it is not evidence.
         */
        val inkUnits: Long,
    ) {
        val vacuous: Boolean get() = inkUnits == 0L
    }

    /** Outcome of a proposal: either a shift, or the reason there is none. */
    sealed interface Result {
        data class Proposed(val shift: Int, val residuals: List<Candidate>) : Result
        /** Every admissible shift was vacuous: nothing usable was compared. */
        data class NoIdentifiableAlignment(val reason: String) : Result
    }

    /**
     * Builds the full landscape, excluding vacuous shifts from the evidence.
     *
     * The landscape is computed over the WHOLE admissible range: a hint may order the
     * expensive refinement but may never prune candidates before adjudication
     * (Ruling 11.3).
     */
    fun landscape(a: Frame, b: Frame, oMin: Int): List<Candidate> {
        val left = (a.width * 0.15).toInt()
        val right = (a.width * 0.85).toInt()
        if (right - left < 8) return emptyList()
        val pa = profile(a, left, right)
        val pb = profile(b, left, right)
        val bgA = backgroundOf(a)
        val bgB = backgroundOf(b)
        val h = minOf(a.height, b.height)
        val out = ArrayList<Candidate>()
        for (s in 1 until h - oMin) {
            val rows = h - s
            if (rows < oMin) continue
            val units = occupiedUnits(a, b, s, rows, bgA, bgB)
            if (units == 0L) {
                // Recorded as vacuous so the caller can report HOW MANY were excluded,
                // but excluded from the argmin.
                out.add(Candidate(s, Double.NaN, 0L))
                continue
            }
            var sum = 0.0
            for (i in 0 until rows) sum += Math.abs(pa[s + i] - pb[i])
            out.add(Candidate(s, sum / rows, units))
        }
        return out
    }

    /** Proposes a shift, or reports that no shift is identifiable. */
    fun propose(a: Frame, b: Frame, oMin: Int): Result {
        // Frames that are byte-identical have one correct answer by construction.
        // Returning the identity shift here is not a shortcut around the search: it is
        // the only shift at which "the same picture" is a true statement.
        if (a.width == b.width && a.height == b.height && a.data.contentEquals(b.data)) {
            return Result.Proposed(0, emptyList())
        }
        val land = landscape(a, b, oMin)
        val usable = land.filter { !it.vacuous && it.residual.isFinite() }
        if (usable.isEmpty()) {
            return Result.NoIdentifiableAlignment(
                "all ${land.size} candidate shifts are vacuous (zero overlap ink)",
            )
        }
        val best = usable.minByOrNull { it.residual }!!
        return Result.Proposed(best.shift, usable)
    }

    /**
     * Ink-bearing resolution units in the compared band: blocks plus column bins.
     *
     * Stops counting early once anything is found, because the only question is
     * "is there evidence at this shift".
     */
    private fun occupiedUnits(
        a: Frame,
        b: Frame,
        shift: Int,
        rows: Int,
        bgA: Int,
        bgB: Int,
    ): Long {
        fun inkAt(x: Int, y: Int): Boolean {
            val va = a.data[(shift + y) * a.width + x].toInt() and 0xFF
            val vb = b.data[y * b.width + x].toInt() and 0xFF
            return Math.abs(va - bgA) > INK_DELTA || Math.abs(vb - bgB) > INK_DELTA
        }
        var count = 0L
        var y = 0
        while (y + BLOCK <= rows) {
            var x = 0
            while (x + BLOCK <= a.width) {
                var found = false
                var dy = 0
                while (dy < BLOCK && !found) {
                    var dx = 0
                    while (dx < BLOCK) {
                        if (inkAt(x + dx, y + dy)) {
                            found = true
                            break
                        }
                        dx++
                    }
                    dy++
                }
                if (found) count++
                x += BLOCK
            }
            y += BLOCK
        }
        return count
    }

    /** Row-mean profile over the central band, normalised to unit mean. */
    private fun profile(f: Frame, left: Int, right: Int): DoubleArray {
        val count = ((right - left + 1) / 2).coerceAtLeast(1)
        val raw = DoubleArray(f.height)
        for (y in 0 until f.height) {
            val base = y * f.width
            var sum = 0L
            var sumSq = 0L
            var saw = 0L
            var x = left
            while (x < right) {
                val v = f.data[base + x].toInt() and 0xFF
                sum += v
                sumSq += v.toLong() * v
                saw++
                x += 2
            }
            val mean = sum.toDouble() / count
            val variance = sumSq.toDouble() / count - mean * mean
            raw[y] = if (variance > 0) variance else 0.0
            if (saw == 0L) raw[y] = 0.0
        }
        var total = 0.0
        for (v in raw) total += v
        val mean = if (raw.isEmpty()) 0.0 else total / raw.size
        if (mean < 1e-9) return raw
        return DoubleArray(raw.size) { raw[it] / mean }
    }

    /** Most common luma in the frame: the page background. */
    fun backgroundOf(f: Frame): Int {
        val hist = IntArray(256)
        for (i in f.data.indices) hist[f.data[i].toInt() and 0xFF]++
        return hist.indices.maxByOrNull { hist[it] } ?: 0
    }

    /** A pixel this far from its frame's background counts as ink. */
    const val INK_DELTA = 12

    /** Block edge in pixels; the proposer and the score share one atom size. */
    const val BLOCK = 8

}
