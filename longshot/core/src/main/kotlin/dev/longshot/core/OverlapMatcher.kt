package dev.longshot.core

/** Which alignment strategy produced a [Match]. */
enum class MatchStrategy {
    /** Mean-absolute-error over the whole frame; the normal path. */
    Primary2D,

    /**
     * Horizontal-projection-profile correlation, used when 2D fails.
     *
     * A screen that is mostly one photograph or one quoted block has little
     * row-level structure to compare, but its rows still have distinct total
     * brightness, so a 1D profile survives what pixel-wise MAE cannot.
     */
    Fallback1D,
}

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
    /**
     * Which strategy produced this result.
     *
     * Kept as a value (not just a log line) so the caller can report it: a seam
     * recovered by the 1D fallback is a DIFFERENT situation from a clean 2D match,
     * and the UI has to be able to say so.
     */
    val strategy: MatchStrategy = MatchStrategy.Primary2D,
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
            // Nothing to align on. The 1D profile cannot rescue this either — a frame
            // with no edges has a flat profile — and reporting `low_texture` keeps the
            // remedy distinct: re-capture the screen, do not adjust the seam by hand.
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
        if (!ok) {
            // 2D could not decide. This is the case a screen dominated by a photo
            // or a quoted block produces: the content moved, but pixel-wise MAE has
            // nothing distinctive to lock onto. Try the 1D profile before giving up.
            val fallback = matchByProjection(a, b, oMin, hint)
            if (fallback != null) return fallback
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

    // ------------------------------------------------------------------ 1D fallback

    /**
     * Aligns two frames by correlating a row-wise HORIZONTAL VARIANCE profile.
     *
     * Why variance and not brightness: a screenshot that contains another
     * screenshot inside it (a quoted post, a chat capture, a photo of a feed) goes
     * through a second scaling pass, so its pixels are resampled and no longer
     * match the neighbouring screen pixel-for-pixel — 2D MAE fails on exactly the
     * content that is most worth stitching. The variance ACROSS a row survives that:
     * it says "this row is busy / this row is empty", which resampling barely
     * changes, while row brightness does change because it is an average of shifted
     * pixels.
     *
     * Returns null when the 1D evidence is too weak, which lets the caller tell a
     * complex seam (recoverable by hand) from a genuinely missing screen.
     */
    private fun matchByProjection(
        a: Frame,
        b: Frame,
        oMin: Int,
        hint: Int,
    ): Match? {
        val h = minOf(a.height, b.height)
        if (h <= oMin + 16) return null

        val paRaw = rowVarianceProfile(a) ?: return null
        val pbRaw = rowVarianceProfile(b) ?: return null
        // Normalise to unit mean: a nested screenshot re-rendered at a different
        // scale has the same row SHAPE but a different variance magnitude (measured
        // 1445 vs 1162 on the same content). Without this the MAD prefers a wrong
        // shift simply because the overall scale happens to be closer.
        val pa = normaliseProfile(paRaw)
        val pb = normaliseProfile(pbRaw)

        val lo = 1
        val hi = h - oMin - 1
        if (hi <= lo) return null
        val restrictLo = if (hint > 0) (hint * (1 - cfg.hintTolerance)).toInt() else lo
        val restrictHi = if (hint > 0) (hint * (1 + cfg.hintTolerance)).toInt() else hi
        if (restrictHi <= restrictLo) return null

        // Mean absolute difference of the two profiles, per shift. MAD is the right
        // statistic here: the profiles are on the same arbitrary scale (variance in
        // luma^2) and a systematic exposure difference shifts both equally in a
        // correlation but NOT here — which is why the two scores are checked
        // separately rather than folded into one number.
        var bestMad = Double.POSITIVE_INFINITY
        var bestShift = -1
        for (s in lo..hi) {
            if (s < restrictLo || s > restrictHi) continue
            val n = h - s
            if (n < oMin) continue
            var sum = 0.0
            for (i in 0 until n) sum += Math.abs(pa[s + i] - pb[i])
            val mad = sum / n
            if (mad < bestMad) {
                bestMad = mad
                bestShift = s
            }
        }
        if (bestShift < 1) return null

        // Runner-up must be a genuinely different alignment, not the row next door.
        var secondMad = Double.POSITIVE_INFINITY
        for (s in lo..hi) {
            if (s < restrictLo || s > restrictHi) continue
            if (Math.abs(s - bestShift) <= 8) continue
            val n = h - s
            if (n < oMin) continue
            var sum = 0.0
            for (i in 0 until n) sum += Math.abs(pa[s + i] - pb[i])
            val mad = sum / n
            if (mad < secondMad) secondMad = mad
        }

        // Two gates:
        //  - the winning MAD must be small in absolute terms relative to the profile's
        //    own spread (a flat profile would otherwise "match" everywhere);
        //  - it must beat any far-away rival by a clear margin, or repetitive content
        //    would pick an alias a screen away.
        // With unit-mean profiles, a flat profile has std ~0 and a structured one has
        // std >> 0; dividing by the std makes the MAD gate scale-free.
        val spread = profileStd(pa)
        // A profile with almost no spread is a flat screen: every shift matches
        // equally well, so a tiny MAD is EVIDENCE OF NOTHING, not evidence of a good
        // match. Measured on a synthetic photo band whose rows had identical
        // variance, an unguarded MAD reported "mad=0.00 rel=0.00" for a shift 38 rows
        // off the truth. This guard is what rejects that.
        if (spread < projectionMinSpread) {
            return Match(
                accepted = false,
                shift = 0,
                overlap = 0,
                mae = Double.POSITIVE_INFINITY,
                medianMae = Double.POSITIVE_INFINITY,
                confidence = Double.POSITIVE_INFINITY,
                reason = "complex_seam_unmatchable(1D flat profile std=%.4f)".format(spread),
                ambiguous = false,
                strategy = MatchStrategy.Fallback1D,
            )
        }
        val relative = bestMad / spread
        val ambiguous = secondMad < bestMad * projectionMinGap
        if (relative > projectionMaxRelativeMad || ambiguous) {
            return Match(
                accepted = false,
                shift = 0,
                overlap = 0,
                mae = Double.POSITIVE_INFINITY,
                medianMae = Double.POSITIVE_INFINITY,
                confidence = relative,
                reason = if (ambiguous) {
                    "complex_seam_unmatchable(1D ambiguous mad=%.2f)".format(bestMad)
                } else {
                    "complex_seam_unmatchable(1D mad=%.2f rel=%.2f)".format(bestMad, relative)
                },
                ambiguous = ambiguous,
                strategy = MatchStrategy.Fallback1D,
            )
        }

        // The profile is at full row resolution, so refine by one row either side.
        var refined = bestShift
        var refinedMad = bestMad
        for (s in intArrayOf(bestShift - 1, bestShift + 1)) {
            // Same overlap budget as the 2D path: a shift that leaves less than
            // O_MIN rows is not a legal answer, however well the profile correlates.
            if (s < 1 || s > h - oMin) continue
            val n = h - s
            var sum = 0.0
            for (i in 0 until n) sum += Math.abs(pa[s + i] - pb[i])
            val mad = sum / n
            if (mad < refinedMad) {
                refinedMad = mad
                refined = s
            }
        }

        // Require a MARGIN above O_MIN, not merely equality. At exactly O_MIN the 1D
        // profile is compared over the fewest possible rows, and a shift sitting on
        // the boundary was measured accepting a wrong answer that left 96 rows when
        // the true shift left 94. The 2D path can live on the boundary because its
        // evidence is pixel-exact; the 1D fallback needs the extra room.
        val fallbackFloor = oMin + minOf(48, oMin / 4)
        if (h - refined < fallbackFloor) {
            return Match(
                accepted = false,
                shift = 0,
                overlap = 0,
                mae = Double.POSITIVE_INFINITY,
                medianMae = Double.POSITIVE_INFINITY,
                confidence = relative,
                reason = "complex_seam_unmatchable(1D overlap ${h - refined} < $fallbackFloor)",
                ambiguous = false,
                strategy = MatchStrategy.Fallback1D,
            )
        }
        return Match(
            accepted = true,
            shift = refined,
            overlap = h - refined,
            mae = refinedMad,
            medianMae = Double.NaN,
            confidence = relative,
            reason = "accepted(1D-Profile mad=%.2f rel=%.2f)".format(refinedMad, relative),
            ambiguous = false,
            strategy = MatchStrategy.Fallback1D,
        )
    }

    /**
     * Per-row horizontal variance over the CENTRAL 70% of the width.
     *
     * The margins are skipped on purpose: on a real post those columns hold X's own
     * UI chrome and the rounded card edge, which are identical on every screen and
     * therefore contribute a constant to both profiles — noise that dilutes the
     * signal without ever helping the alignment. The central band is where the
     * nested screenshot and the text actually live.
     */
    private fun rowVarianceProfile(f: Frame): DoubleArray? {
        val left = (f.width * CENTER_MARGIN).toInt()
        val right = (f.width * (1.0 - CENTER_MARGIN)).toInt()
        if (right - left < 8) return null
        val out = DoubleArray(f.height)
        val n = right - left
        for (y in 0 until f.height) {
            val base = y * f.width
            var sum = 0L
            var sumSq = 0L
            var x = left
            // Sample every 2nd column: variance of a luma row is smooth, and this
            // halves the cost of the fallback.
            while (x < right) {
                val v = f.data[base + x].toInt() and 0xFF
                sum += v
                sumSq += v.toLong() * v
                x += 2
            }
            val cnt = ((n + 1) / 2).coerceAtLeast(1)
            val mean = sum.toDouble() / cnt
            val variance = sumSq.toDouble() / cnt - mean * mean
            out[y] = if (variance > 0) variance else 0.0
        }
        return out
    }

    /** Scales a profile so its mean is 1.0, leaving its shape untouched. */
    private fun normaliseProfile(p: DoubleArray): DoubleArray {
        var sum = 0.0
        for (v in p) sum += v
        val mean = if (p.isEmpty()) 0.0 else sum / p.size
        if (mean < 1e-9) return p
        return DoubleArray(p.size) { p[it] / mean }
    }

    /** Standard deviation of a unit-mean profile. */
    private fun profileStd(p: DoubleArray): Double {
        if (p.size < 2) return 0.0
        var sum = 0.0
        for (v in p) sum += v
        val mean = sum / p.size
        var acc = 0.0
        for (v in p) {
            val d = v - mean
            acc += d * d
        }
        return Math.sqrt(acc / p.size)
    }

    /**
     * Fraction of the width to drop at each side when building the profile.
     *
     * 0.15 leaves the central 70%: wide enough to contain a nested screenshot and
     * its text, narrow enough to exclude the app's own card edges and the scroll
     * indicator.
     */
    private val CENTER_MARGIN = 0.15

    /**
     * Maximum MAD, as a fraction of the profile's peak, for a fallback match.
     *
     * 0.35 rather than something like 0.05 because the two screenshots are separate
     * renders of a nested image: its row variances differ by a few percent even at
     * the correct alignment. A wrong shift on this content scores far above it.
     */
    private val projectionMaxRelativeMad = 0.35

    /**
     * A far-away rival must score at least this much WORSE (higher MAD) than the
     * winner, or the alignment is treated as ambiguous.
     *
     * 1.12 not 1.25: inside a nested screenshot the row variances are dominated by
     * dense texture, so a shift one line off scores only slightly worse. Demanding a
     * large margin rejected correct matches (measured: a 1.25 factor failed at
     * x-drift 1 and 3 px where the true shift was still recoverable). Wrong shifts
     * on real content are far beyond 1.12 because their MAD is several times the
     * winner's.
     */
    /**
     * Least profile spread (std of a unit-mean profile) that can carry a decision.
     *
     * 0.05 means the row variances must vary by ~5% around their mean across the
     * frame. A flat region is far below this; a screenshot with any text or image
     * structure is far above.
     */
    private val projectionMinSpread = 0.05

    private val projectionMinGap = 1.12
}
