package dev.longshot.core

/** Outcome of aligning two consecutive frames. */
data class Match(
    val accepted: Boolean,
    /** Rows the content moved up between the two frames. Valid only if accepted. */
    val shift: Int,
    /** Overlap in rows: H - shift. */
    val overlap: Int,
    /** Full-resolution MAE at the winning shift. */
    val mae: Double,
    /** Median MAE of the whole shift landscape: the "wrong shift" baseline. */
    val medianMae: Double,
    /** mae / medianMae; lower means the shift is more distinctive. */
    val confidence: Double,
    val reason: String,
    /** A second, far-away shift is nearly as good: do not crop on this. */
    val ambiguous: Boolean,
) {
    val reliable: Boolean get() = accepted && !ambiguous

    companion object {
        fun reject(reason: String) = Match(
            accepted = false, shift = 0, overlap = 0,
            mae = Double.POSITIVE_INFINITY, medianMae = Double.POSITIVE_INFINITY,
            confidence = Double.POSITIVE_INFINITY, reason = reason, ambiguous = false,
        )
    }
}

/**
 * Aligns two consecutive frames of the same scroller.
 *
 * Signal: mean absolute luma error between `prev[shift:]` and `next[:h-shift]`,
 * scanned over every plausible shift on a box-downscaled copy, then refined at
 * full resolution.
 *
 * Why MAE and not row-gradient NCC: on a real X post detail page the NCC peaks
 * were noise (best 0.63 at a shift of 2188 for a true shift of 800), because the
 * profile is dominated by a few text rows while video frames and avatars add
 * broadband noise. MAE put the true shift at 0.05 against a median of 41.85 —
 * four orders of magnitude, no threshold tuning required.
 */
class OverlapMatcher(private val cfg: CoreConfig = CoreConfig()) {

    fun match(
        prev: Frame,
        next: Frame,
        skipTop: Int = 0,
        skipBottom: Int = 0,
        hint: Int = 0,
    ): Match {
        val a = prev.crop(skipTop, skipBottom)
        val b = next.crop(skipTop, skipBottom)
        val h = minOf(a.height, b.height)
        val oMin = cfg.overlapMin(h)
        if (h <= oMin + 16) return Match.reject("chrome_covers_frame")

        // The screen did not move. Re-matching the same pixels cannot help; the
        // caller must scroll again. Reporting "no match" here sends people
        // tuning thresholds for what is a capture bug.
        if (identical(a, b)) return Match.reject("frames_identical")

        if (edgeEnergy(a) < cfg.lowTextureEdge || edgeEnergy(b) < cfg.lowTextureEdge) {
            return Match.reject("low_texture_unreliable")
        }

        val d = cfg.downscale
        val ad = downsample(a, d)
        val bd = downsample(b, d)
        val hd = minOf(ad.height, bd.height)
        val minOvD = maxOf(4, oMin / d)

        var lo = 1
        var hi = hd - minOvD - 1
        if (hint > 0) {
            lo = maxOf(1, (hint * (1 - cfg.hintTolerance) / d).toInt())
            hi = minOf(hi, (hint * (1 + cfg.hintTolerance) / d).toInt())
        }
        if (hi <= lo) return Match.reject("no_candidate_shift")

        val raw = ArrayList<Pair<Double, Int>>(hi - lo + 1)
        for (s in lo..hi) raw.add(maeDown(ad, bd, s) to s)
        if (raw.isEmpty()) return Match.reject("no_candidate_shift")

        // Median BEFORE sorting: it is the baseline a wrong shift scores.
        val sorted = raw.map { it.first }.sorted()
        val median = sorted[sorted.size / 2]
        val ranked = raw.sortedBy { it.first }
        val bestCoarse = ranked.first()
        val conf = if (median > 1e-6) bestCoarse.first / median else Double.POSITIVE_INFINITY

        // Refine the strongest few coarse valleys at FULL resolution before
        // judging ambiguity. The coarse pass is quantised to multiples of d, so
        // a true shift of 806 lands at 804 and scores ~5 instead of ~0.01;
        // comparing that quantisation floor with a genuine repeated block 900
        // rows away would make every real pair look ambiguous.
        val gap = d * 2
        val candidates = ArrayList<Int>()
        candidates.add(bestCoarse.second)
        for ((_, s) in ranked.drop(1)) {
            if (candidates.size >= 3) break
            if (candidates.all { Math.abs(s - it) > gap }) candidates.add(s)
        }
        val refined = candidates.map { refine(a, b, it * d, oMin) }.sortedBy { it.first }
        val (bestFull, bestShift) = refined.first()
        val secondFull = refined.getOrNull(1)?.first ?: Double.POSITIVE_INFINITY
        val ambiguous = secondFull < bestFull * cfg.minAmbiguityGap

        // A winner sitting at the top of the legal search range means the REAL
        // shift is probably beyond the overlap budget (S so large that O < O_MIN).
        // Returning the best still-legal shift there produces a confident, wrong
        // answer and a 2-4 px seam, so it is reported as unreliable instead.
        // Only meaningful without a hint, where the bound is the budget itself.
        val atUpperBound = hint <= 0 && bestShift >= hi * d - d

        val ok = conf <= cfg.maxConfidenceRatio && !ambiguous && !atUpperBound
        val reason = when {
            ok -> "accepted"
            atUpperBound -> "shift_exceeds_overlap_budget(S>=${hi * d},O<${cfg.overlapMin(h)})"
            ambiguous -> "ambiguous(second/best=%.2f)".format(secondFull / maxOf(bestFull, 1e-9))
            else -> "weak_match(conf=%.2f>%.2f)".format(conf, cfg.maxConfidenceRatio)
        }
        return Match(
            accepted = ok,
            shift = if (ok) bestShift else 0,
            overlap = h - bestShift,
            mae = bestFull,
            medianMae = median,
            confidence = conf,
            reason = reason,
            ambiguous = ambiguous,
        )
    }

    /** Refines a coarse shift to full resolution over ±[downscale] rows. */
    private fun refine(a: Frame, b: Frame, centre: Int, oMin: Int): Pair<Double, Int> {
        var best = Double.POSITIVE_INFINITY
        var bestShift = centre
        val d = cfg.downscale
        for (s in maxOf(1, centre - d)..(centre + d)) {
            val n = minOf(a.height, b.height) - s
            if (n < oMin) continue
            val v = maeFull(a, b, s, n)
            if (v < best) {
                best = v
                bestShift = s
            }
        }
        return best to bestShift
    }

    /** Full-resolution MAE, subsampled 2x in both axes (noise-tolerant, cheap). */
    private fun maeFull(a: Frame, b: Frame, shift: Int, rows: Int): Double {
        var sum = 0L
        var n = 0L
        var y = 0
        while (y < rows) {
            val ra = (shift + y) * a.width
            val rb = y * b.width
            var x = 0
            while (x < a.width) {
                sum += Math.abs((a.data[ra + x].toInt() and 0xFF) - (b.data[rb + x].toInt() and 0xFF))
                n++
                x += 2
            }
            y += 2
        }
        return if (n == 0L) Double.POSITIVE_INFINITY else sum.toDouble() / n
    }

    /** MAE on downscaled frames: a[shift:] against b[:h-shift]. */
    private fun maeDown(a: Frame, b: Frame, shift: Int): Double {
        val h = minOf(a.height, b.height)
        val rows = h - shift
        if (rows <= 0) return Double.POSITIVE_INFINITY
        var sum = 0L
        var n = 0L
        for (y in 0 until rows) {
            val ra = (shift + y) * a.width
            val rb = y * b.width
            for (x in 0 until a.width) {
                sum += Math.abs((a.data[ra + x].toInt() and 0xFF) - (b.data[rb + x].toInt() and 0xFF))
                n++
            }
        }
        return if (n == 0L) Double.POSITIVE_INFINITY else sum.toDouble() / n
    }

    /**
     * Box-average downsample. Averaging, not sampling: video frames and
     * anti-aliased text carry dither that a point sample turns into noise in the
     * MAE landscape, which is what made the earlier matcher unusable.
     */
    private fun downsample(f: Frame, k: Int): Frame {
        val hh = f.height / k
        val ww = f.width / k
        if (hh < 4 || ww < 4) return f
        val out = ByteArray(ww * hh)
        for (y in 0 until hh) {
            for (x in 0 until ww) {
                var sum = 0
                for (dy in 0 until k) {
                    val off = (y * k + dy) * f.width + x * k
                    for (dx in 0 until k) sum += f.data[off + dx].toInt() and 0xFF
                }
                out[y * ww + x] = (sum / (k * k)).toByte()
            }
        }
        return Frame(ww, hh, out)
    }

    private fun identical(a: Frame, b: Frame): Boolean {
        if (a.width != b.width || a.height != b.height) return false
        var sum = 0L
        var n = 0L
        var y = 0
        while (y < a.height) {
            val off = y * a.width
            var x = 0
            while (x < a.width) {
                sum += Math.abs((a.data[off + x].toInt() and 0xFF) - (b.data[off + x].toInt() and 0xFF))
                n++
                x += 4
            }
            y += 4
        }
        return n > 0 && sum.toDouble() / n < cfg.identicalMae
    }

    /** Mean |dLuma/dx|: refuses to match blank or near-blank screens. */
    private fun edgeEnergy(f: Frame): Double {
        if (f.width < 4) return 0.0
        var sum = 0L
        var n = 0L
        var y = 0
        while (y < f.height) {
            val off = y * f.width
            for (x in 0 until f.width - 1) {
                sum += Math.abs(
                    (f.data[off + x].toInt() and 0xFF) - (f.data[off + x + 1].toInt() and 0xFF)
                )
                n++
            }
            y += 4
        }
        return if (n == 0L) 0.0 else sum.toDouble() / n
    }
}
