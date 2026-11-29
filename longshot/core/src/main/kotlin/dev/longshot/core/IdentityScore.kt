// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * Whether two frames show the SAME CONTENT at a given alignment.
 *
 * This is the discriminator the record arrived at after five falsified candidates.
 * Aggregate residual magnitude was closed permanently (a genuine pair with drift reads
 * HIGHER than two unrelated pages, because ink-on-ink coincidence costs nothing while
 * ink-on-background costs everything), and landscape shape was killed as a criterion
 * (a true match scored below an unrelated pair). What survives is agreement measured
 * on INK ONLY.
 *
 * The domain rule is the part that took the longest to get right, so it is stated
 * once here and enforced identically by both statistics:
 *
 * - **Domain** = units occupied by ink in EITHER image inside the overlap (union).
 *   A block inked in one image and blank in the other is a MISMATCH and must count;
 *   an intersection would delete exactly the evidence.
 * - **Blank-blank units never count as agreement.** Crediting them is what produced
 *   four separate "vacuous perfect" results: a shift with ZERO ink still scored
 *   1.0000 because 6750 blank blocks "matched" 6750 blank blocks.
 * - **Zero occupied units -> undefined**, never a score. Both statistics, every shift.
 *
 * Verified behaviour on the fixture set (seed 20251128, step 400):
 *
 * | case | G1 | G2 | note |
 * |---|---|---|---|
 * | exact match | 0.0000 | 1.0000 | the separation the gate rests on |
 * | unrelated | 0.78-0.83 | 0.000-0.003 | 300-700x away from exact |
 * | blank overlap | undefined | undefined | nothing to compare |
 * | same content, 4px drift | 0.5094 | 0.0347 | correctly NOT identical |
 */
object IdentityScore {

    /**
     * One evaluation. Raw values only: definedness is a DOMAIN property and must never
     * be entangled with a verdict (Ruling 25.2). A caller that wants "unreliable"
     * decides that from [defined] plus its own rules.
     */
    data class Result(
        val shift: Int,
        /** Hamming distance over occupied profile columns; NaN when undefined. */
        val g1: Double,
        /** Fraction of occupied blocks whose ink pattern agrees; NaN when undefined. */
        val g2: Double,
        /** Blocks occupied by ink in either image. */
        val occupiedBlocks: Long,
        /** Blocks that agree, among the occupied ones. */
        val matchedBlocks: Long,
        /** Profile columns occupied by ink in either image, summed over rows. */
        val occupiedColumns: Long,
        /** Rows that carried at least one occupied column. */
        val rowsWithInk: Long,
    ) {
        /**
         * True when there was ink to compare.
         *
         * Both statistics share this one flag, so they can never disagree about
         * whether the domain is empty -- the (i)/(l) split that made one read a score
         * while the other read undefined.
         */
        val defined: Boolean get() = occupiedBlocks > 0L && occupiedColumns > 0L
    }

    /** Evaluates both statistics at [shift] on one shared domain. */
    fun at(
        a: Frame,
        b: Frame,
        shift: Int,
        blockSize: Int = BLOCK_SIZE,
        columns: Int = COLUMNS,
    ): Result {
        val bgA = AlignmentProposer.backgroundOf(a)
        val bgB = AlignmentProposer.backgroundOf(b)
        val rows = minOf(a.height, b.height) - shift
        if (rows <= 0) {
            return Result(shift, Double.NaN, Double.NaN, 0, 0, 0, 0)
        }

        // --- G2 over occupied-union blocks -------------------------------------
        var matchedBlocks = 0L
        var occupiedBlocks = 0L
        var y = 0
        while (y + blockSize <= rows) {
            var x = 0
            while (x + blockSize <= a.width) {
                var inkA = false
                var inkB = false
                var agrees = true
                for (dy in 0 until blockSize) {
                    for (dx in 0 until blockSize) {
                        val va = a.data[(shift + y + dy) * a.width + x + dx].toInt() and 0xFF
                        val vb = b.data[(y + dy) * b.width + x + dx].toInt() and 0xFF
                        val ka = Math.abs(va - bgA) > AlignmentProposer.INK_DELTA
                        val kb = Math.abs(vb - bgB) > AlignmentProposer.INK_DELTA
                        if (ka) inkA = true
                        if (kb) inkB = true
                        if (ka != kb) agrees = false
                    }
                }
                // Blank-blank: no evidence either way, and crediting it is what
                // produced the vacuous-perfect results.
                if (!inkA && !inkB) {
                    x += blockSize
                    continue
                }
                occupiedBlocks++
                if (agrees) matchedBlocks++
                x += blockSize
            }
            y += blockSize
        }

        // --- G1 over occupied-union profile columns ----------------------------
        var hammingSum = 0.0
        var rowsWithInk = 0L
        var occupiedColumns = 0L
        for (yy in 0 until rows) {
            val profileA = BooleanArray(columns)
            val profileB = BooleanArray(columns)
            for (c in 0 until columns) {
                val x0 = c * a.width / columns
                val x1 = ((c + 1) * a.width / columns).coerceAtMost(a.width)
                var inkA = 0
                var inkB = 0
                var count = 0
                for (x in x0 until maxOf(x0 + 1, x1)) {
                    if (Math.abs((a.data[(shift + yy) * a.width + x].toInt() and 0xFF) - bgA) >
                        AlignmentProposer.INK_DELTA
                    ) {
                        inkA++
                    }
                    if (Math.abs((b.data[yy * b.width + x].toInt() and 0xFF) - bgB) >
                        AlignmentProposer.INK_DELTA
                    ) {
                        inkB++
                    }
                    count++
                }
                profileA[c] = count > 0 && inkA * 2 >= count
                profileB[c] = count > 0 && inkB * 2 >= count
            }
            var differing = 0
            var occupiedHere = 0
            for (c in 0 until columns) {
                if (profileA[c] || profileB[c]) {
                    occupiedHere++
                    if (profileA[c] != profileB[c]) differing++
                }
            }
            if (occupiedHere == 0) continue
            occupiedColumns += occupiedHere
            rowsWithInk++
            hammingSum += differing.toDouble() / occupiedHere
        }

        // Definedness is decided ONCE, from the shared domain, so G1 and G2 can never
        // disagree about it. A statistic whose own domain happens to be empty reports
        // NaN, but the pair-level [defined] flag above stays authoritative.
        val g2 = if (occupiedBlocks == 0L) Double.NaN else matchedBlocks.toDouble() / occupiedBlocks
        val g1 = if (rowsWithInk == 0L) Double.NaN else hammingSum / rowsWithInk
        return Result(
            shift, g1, g2, occupiedBlocks, matchedBlocks, occupiedColumns, rowsWithInk,
        )
    }

    /** Block edge in pixels. Declared a priori and reused as the degeneracy atom. */
    const val BLOCK_SIZE = 8

    /** Profile bins across the width. 64 bins at width 1200 is ~18.75 px per bin. */
    const val COLUMNS = 64
}
