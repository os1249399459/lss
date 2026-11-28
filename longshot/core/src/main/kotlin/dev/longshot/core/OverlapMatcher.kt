package dev.longshot.core

/** Which alignment strategy produced a [Match]. */
enum class MatchStrategy {
    /** Mean-absolute-error over the whole frame; the normal path. */
    Primary2D,

    /**
     * Row-variance profile correlation, used when 2D cannot decide.
     *
     * A screen that is mostly one photograph or one quoted block has little
     * row-level structure to compare, but its rows still differ in how busy they
     * are, so a 1D profile survives what pixel-wise MAE cannot.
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
    /** Full-resolution MAE at the winning shift (1D: profile residual instead). */
    val mae: Double,
    /** Median score of the whole shift landscape: the "wrong shift" baseline. */
    val medianMae: Double,
    /** For 2D, mae / median. For 1D, the normalised profile MAD. Lower is better. */
    val confidence: Double,
    val reason: String,
    /** A second, far-away shift is nearly as good: do not crop on this. */
    val ambiguous: Boolean,
    /** Which strategy produced this result, for logs and for the caller's report. */
    val strategy: MatchStrategy = MatchStrategy.Primary2D,
) {
    val reliable: Boolean get() = accepted && !ambiguous

    companion object {
        fun reject(reason: String) = Match(
            accepted = false, shift = 0, overlap = 0,
            mae = Double.POSITIVE_INFINITY, medianMae = Double.POSITIVE_INFINITY,
            confidence = Double.POSITIVE_INFINITY, reason = reason, ambiguous = false,
            strategy = MatchStrategy.Primary2D,
        )
    }
}

/**
 * Aligns two consecutive frames of the same scroller.
 *
 * Two strategies, tried in order, sharing one search budget:
 *
 * 1. **2D MAE** — mean absolute luma difference between `prev[shift:]` and
 *    `next[:h-shift]`, scanned over the legal range, then refined to the row.
 * 2. **1D profile** — row-wise horizontal variance, compared by mean absolute
 *    difference. Used only when 2D cannot decide.
 *
 * Why MAE and not the row-gradient NCC that preceded it: on a real X post detail
 * page the NCC peaks were noise (best 0.63 at a shift of 2188 for a true shift of
 * 800), because a few text rows dominate the profile while video frames and avatars
 * add broadband noise. MAE put the true shift at 0.05 against a median of 41.85 —
 * four orders of magnitude, no threshold tuning required.
 *
 * Structure: signals live in [MatchSignals], range selection and winner selection in
 * [SearchRange] / [ShiftScanner]. This class only orchestrates and judges, so the
 * thresholds below are the only thing a reviewer has to agree with.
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

        // Cheap terminal checks first: each names a condition with its own remedy,
        // so the caller never has to guess whether to re-capture or to re-check.
        if (h <= oMin + MIN_ROWS_SLACK) return Match.reject("chrome_covers_frame")
        if (identical(a, b)) return Match.reject("frames_identical")
        if (MatchSignals.edgeEnergy(a) < cfg.lowTextureEdge ||
            MatchSignals.edgeEnergy(b) < cfg.lowTextureEdge
        ) {
            // Nothing to align on. The 1D profile cannot rescue this either — a frame
            // with no edges has a flat profile — and `low_texture` keeps the remedy
            // distinct: re-capture the screen.
            return Match.reject("low_texture_unreliable")
        }

        val primary = matchPrimary2D(a, b, h, oMin, hint)
        if (primary.match != null) return primary.match

        // 2D could not decide. Try the profile before giving up.
        return matchFallback1D(a, b, h, oMin, hint)
            ?: Match.reject(primary.reason ?: RESULT_NO_MATCH)
    }

    // -------------------------------------------------------------------- 2D path

    /**
     * The MAE strategy. Returns null when the pair needs the 1D fallback instead:
     * either no legal candidate existed, or the evidence was too weak to accept.
     */
    private fun matchPrimary2D(
        a: Frame,
        b: Frame,
        h: Int,
        oMin: Int,
        hint: Int,
    ): PrimaryResult {
        val d = cfg.downscale
        val ad = MatchSignals.downsample(a, d)
        val bd = MatchSignals.downsample(b, d)
        val hd = minOf(ad.height, bd.height)

        // The coarse scan works in downsampled rows, so the budget is expressed there.
        val coarse = SearchRange.of(
            frameRows = hd,
            overlapFloor = maxOf(4, oMin / d),
            hint = hint / d,
            hintTolerance = cfg.hintTolerance,
        )
        val scan = ShiftScanner.scan(
            range = coarse,
            step = 1,
            rivalGap = RIVAL_GAP_DOWNSCALED,
        ) { s -> MatchSignals.mae(ad, s, bd, 0, hd - s, subsample = 1) }
            ?: return PrimaryResult(null, "no_candidate_shift")

        // Refine the strongest few coarse valleys at FULL resolution before judging
        // ambiguity: the coarse grid is quantised to multiples of d, so a true shift
        // of 806 lands on 804 and scores ~5 instead of ~0.01. Comparing that
        // quantisation floor against a genuine repeated block 900 rows away would
        // make every real pair look ambiguous.
        val refined = refineCandidates(a, b, h, oMin, d, scan)
        val best = refined.first()
        val second = refined.getOrNull(1)
        val ambiguous = second != null && second.score < best.score * cfg.minAmbiguityGap

        // A winner at the TOP of the legal range means the real shift is probably
        // beyond the overlap budget. Returning the best still-legal shift there is a
        // confident, wrong answer with a 2-4 px seam, so it is reported instead.
        // Only meaningful without a hint, where the upper bound is the budget itself.
        val atUpperBound = hint <= 0 && best.shift >= coarse.hi * d - d

        val ok = scan.confidence <= cfg.maxConfidenceRatio && !ambiguous && !atUpperBound
        if (!ok) {
            // Each of these names a different tuning knob, which is why they are
            // distinct strings rather than one "failed".
            val why = when {
                atUpperBound ->
                    "shift_exceeds_overlap_budget(S>=${coarse.hi * d},O<${cfg.overlapMin(h)})"
                ambiguous -> "ambiguous(second/best=%.2f)".format(scan.rivalRatio())
                else -> "weak_match(conf=%.2f>%.2f)".format(scan.confidence, cfg.maxConfidenceRatio)
            }
            return PrimaryResult(null, why)
        }

        return PrimaryResult(Match(
            accepted = true,
            shift = best.shift,
            overlap = h - best.shift,
            mae = best.score,
            medianMae = scan.median,
            confidence = scan.confidence,
            reason = "accepted",
            ambiguous = false,
        ), null)
    }

    /**
     * Refines up to [MAX_REFINED_CANDIDATES] coarse valleys to the exact row and
     * returns them sorted by score.
     */
    private fun refineCandidates(
        a: Frame,
        b: Frame,
        h: Int,
        oMin: Int,
        d: Int,
        scan: ScanResult,
    ): List<Candidate> {
        val picks = scan.topDistinct(MAX_REFINED_CANDIDATES, gap = d * 2)
        return picks
            .map { centre -> refineAt(a, b, h, oMin, centre * d, d) }
            .sortedBy { it.score }
    }

    /** Full-resolution refinement around [centre], ±[d] rows. */
    private fun refineAt(a: Frame, b: Frame, h: Int, oMin: Int, centre: Int, d: Int): Candidate {
        var bestScore = Double.POSITIVE_INFINITY
        var bestShift = centre
        for (s in maxOf(1, centre - d)..(centre + d)) {
            val n = minOf(a.height, b.height) - s
            if (n < oMin) continue
            val v = MatchSignals.mae(a, s, b, 0, n, subsample = 2)
            if (v < bestScore) {
                bestScore = v
                bestShift = s
            }
        }
        return Candidate(bestShift, bestScore)
    }

    // ------------------------------------------------------------------ 1D fallback

    /**
     * The profile strategy. Returns null only when the frames are too small to
     * profile at all; a 1D failure IS a result (it carries `complex_seam_unmatchable`
     * so the UI can offer the nested-image message).
     */
    private fun matchFallback1D(a: Frame, b: Frame, h: Int, oMin: Int, hint: Int): Match? {
        if (h <= oMin + MIN_ROWS_SLACK) return null
        val pa = MatchSignals.rowVarianceProfile(a, centerMargin) ?: return null
        val pb = MatchSignals.rowVarianceProfile(b, centerMargin) ?: return null

        // The fallback needs a MARGIN above the overlap budget, not equality: at
        // exactly O_MIN it was measured accepting a wrong shift that left 96 rows
        // when the truth left 94. The 2D path can live on the boundary because its
        // evidence is pixel-exact.
        val floor = oMin + minOf(FALLBACK_MARGIN_MAX, oMin / 4)
        val range = SearchRange.of(h, floor, hint, cfg.hintTolerance)
        val scan = ShiftScanner.scan(
            range = range,
            step = 1,
            rivalGap = RIVAL_GAP_DOWNSCALED,
        ) { s -> MatchSignals.profileMad(pa, pb, s, h - s) } ?: return null

        // A profile with almost no spread is a flat screen: every shift matches
        // equally well, so a tiny MAD is evidence of NOTHING. Unguarded, a synthetic
        // photo band whose rows had identical variance reported mad 0.00 for a shift
        // 38 rows off the truth.
        val spread = MatchSignals.profileStd(pa)
        if (spread < projectionMinSpread) {
            return reject1D("flat profile std=%.4f".format(spread))
        }
        if (scan.isAmbiguous(projectionMinGap)) {
            return reject1D("ambiguous mad=%.2f".format(scan.best.score))
        }

        val relative = scan.best.score / spread
        if (relative > projectionMaxRelativeMad) {
            return reject1D("mad=%.2f rel=%.2f".format(scan.best.score, relative))
        }

        // One row either side: the profile is at full row resolution, so at most one
        // row of error remains, and the acceptance rule allows none.
        var refined = scan.best.shift
        var refinedScore = scan.best.score
        for (s in intArrayOf(scan.best.shift - 1, scan.best.shift + 1)) {
            if (s < 1 || s > h - floor) continue
            val v = MatchSignals.profileMad(pa, pb, s, h - s)
            if (v < refinedScore) {
                refinedScore = v
                refined = s
            }
        }

        return Match(
            accepted = true,
            shift = refined,
            overlap = h - refined,
            mae = refinedScore,
            medianMae = Double.NaN,
            confidence = relative,
            reason = "accepted(1D-Profile mad=%.2f rel=%.2f)".format(refinedScore, relative),
            ambiguous = false,
            strategy = MatchStrategy.Fallback1D,
        )
    }

    private fun reject1D(detail: String) = Match(
        accepted = false,
        shift = 0,
        overlap = 0,
        mae = Double.POSITIVE_INFINITY,
        medianMae = Double.POSITIVE_INFINITY,
        confidence = Double.POSITIVE_INFINITY,
        reason = "complex_seam_unmatchable(1D $detail)",
        ambiguous = false,
        strategy = MatchStrategy.Fallback1D,
    )

    // ------------------------------------------------------------------ predicates

    /** True when the two frames are the same picture: "nothing moved". */
    private fun identical(a: Frame, b: Frame): Boolean {
        if (a.width != b.width || a.height != b.height) return false
        var sum = 0L
        var n = 0L
        var y = 0
        while (y < a.height) {
            val off = y * a.width
            var x = 0
            while (x < a.width) {
                sum += Math.abs(
                    (a.data[off + x].toInt() and 0xFF) - (b.data[off + x].toInt() and 0xFF)
                )
                n++
                x += 4
            }
            y += 4
        }
        return n > 0 && sum.toDouble() / n < cfg.identicalMae
    }

    // ------------------------------------------------------------------- tunables

    /**
     * Fraction of the width dropped at each side when profiling.
     *
     * 0.15 leaves the central 70%: wide enough for a nested screenshot and its text,
     * narrow enough to exclude the app's own card edges and scroll indicator.
     */
    private val centerMargin = 0.15

    /**
     * Least profile spread (std of a unit-mean profile) that can carry a decision.
     * A flat region is far below this; any text or image structure is far above.
     */
    private val projectionMinSpread = 0.05

    /**
     * Maximum MAD as a fraction of the profile's spread.
     *
     * 0.35 because two renders of a nested image differ by a few percent even at the
     * correct alignment; a wrong shift scores far above it.
     */
    private val projectionMaxRelativeMad = 0.35

    /**
     * A far-away rival must score at least this much WORSE than the winner.
     *
     * 1.12 not 1.25: inside a nested screenshot the row variances are dominated by
     * dense texture, so a shift one line off scores only slightly worse. Demanding a
     * large margin rejected correct matches (measured at x-drift 1 and 3 px).
     */
    private val projectionMinGap = 1.12

    private companion object {
        /** Rows that must remain beyond the overlap floor for a pair to be worth trying. */
        const val MIN_ROWS_SLACK = 16

        /** Positions closer than this to the winner cannot count as a rival. */
        const val RIVAL_GAP_DOWNSCALED = 8

        /** Most coarse valleys refined to full resolution per pair. */
        const val MAX_REFINED_CANDIDATES = 3

        /** Upper bound on the extra overlap the 1D path demands beyond O_MIN. */
        const val FALLBACK_MARGIN_MAX = 48

        /** Reason used when neither strategy produced an answer. */
        const val RESULT_NO_MATCH = "complex_seam_unmatchable(no strategy produced a shift)"
    }
}
