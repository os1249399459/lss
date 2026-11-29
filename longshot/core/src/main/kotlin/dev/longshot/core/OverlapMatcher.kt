// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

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

        // EVIDENCE MONOTONICITY (Ruling 11.3).
        //
        // The scan covers the FULL admissible range; the hint is NOT passed here. Passing
        // it truncated the evidence set, and a truncated set always looks unambiguous:
        // measured on variant (g) (300-row period) with hint=400, the window collapsed to
        // [340,460], one period fit inside it, `second` was null, and a genuinely
        // ambiguous alignment was accepted with confidence 0.0000.
        //
        // Also note `atUpperBound` below keys off the BUDGET bound, which is still what
        // coarse.hi is, so removing the hint from the range keeps that check correct.
        val coarse = SearchRange.of(
            frameRows = hd,
            overlapFloor = maxOf(4, oMin / d),
            hint = 0,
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
        // TWO triggers, OR-combined (Ruling 10.2, Layer 1).
        //
        // The multiplicative form alone degenerates at zero: with best = 0 it tests
        // `second < 0`, which a perfect tie (second = 0) never satisfies. Measured on a
        // 501-row pixel-perfect plateau, that silently accepted an arbitrary shift. The
        // additive epsilon covers the zero floor; the ratio still covers near-ties at
        // nonzero MAE, where epsilon alone would be too strict.
        val ambiguous = second != null && (
            second.score < best.score * cfg.minAmbiguityGap ||
                second.score - best.score <= ambiguityEpsilon
            )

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

        // UNIFIED ACCEPTANCE GATE (Ruling 10.2, Layer 2).
        //
        // The global checks above can still be blind to a NARROW plateau: if every tie
        // sits inside the exclusion zone, the rival scan never sees a competing peak
        // and the winner looks unique. Measured on variant (i): plateau P=501 was caught
        // by the epsilon trigger, but a plateau of 41..65 rows falls inside the zone and
        // would not be. So every acceptance -- 2D-first included -- now passes the same
        // local tree the 1D path uses. Same constants, no new logic.
        val cross = crossValidate(a, b, h, oMin, best.shift)
        when (cross.verdict) {
            CrossVerdict.NoContent -> return PrimaryResult(
                null,
                "no pixel-similar content in local window (best=%.2f)".format(cross.bestMae),
            )
            CrossVerdict.Ambiguous -> return PrimaryResult(
                null,
                "cross-ambiguous best=%.2f ratio=%.2f".format(cross.bestMae, cross.ratio),
            )
            CrossVerdict.Accepted -> Unit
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
        // Full range, for the same reason as the 2D path: the hint must not remove
        // candidates before the epsilon ambiguity check sees them.
        val range = SearchRange.of(h, floor, 0, cfg.hintTolerance)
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
        // Competing peak: a far-away shift scoring within the margin of the best means
        // the content repeats and neither position can be trusted. Expressed BOTH as a
        // ratio (works across scales) and as an absolute epsilon (needed when the best
        // score is ~0, where a ratio is meaningless: variant (g) ties at 0.0/0.0).
        val rival = scan.rival
        if (rival != null) {
            val ratioAmbiguous = rival.score < scan.best.score * projectionMinGap
            val epsilonAmbiguous =
                rival.score - scan.best.score <= ambiguityEpsilon
            if (ratioAmbiguous || epsilonAmbiguous) {
                return reject1D(
                    "ambiguous mad=%.2f rival=%.2f".format(scan.best.score, rival.score)
                )
            }
        }

        val relative = scan.best.score / spread
        if (relative > projectionMaxRelativeMad) {
            return reject1D("mad=%.2f rel=%.2f".format(scan.best.score, relative))
        }

        // 2D CROSS-VALIDATION (Ruling 6).
        //
        // Runs AFTER the global epsilon check above, deliberately: a local window
        // smaller than the repetition period of periodic content sees only one sharp
        // peak and would wrongly accept it. The global epsilon stays the authority for
        // periodicity, and nothing here may override its verdict.
        //
        // Why cross-validation is needed at all: a profile-based match can be
        // coincidental. Measured on two genuinely unrelated synthetic text pages, the
        // 1D path accepted shift=1060 with rel=0.23, row-mean correlation 0.883 and
        // pixel MAE 3.35 -- both look healthy, because two text pages share a line
        // RHYTHM. Rhythm is periodicity, not content identity, so no threshold on it
        // can separate them. The question that does separate them is whether the
        // alignment STANDS OUT in pixel space, which is exactly what the calibrated
        // best/median criterion answers.
        // METRIC-CONSISTENT CROSS-VALIDATION (Ruling 12.2).
        //
        // The fallback decided in the PROFILE metric, so it is corroborated in that
        // metric. Cross-examining it in pixel MAE was a category error: the fallback
        // exists for content whose pixels do not match, so a pixel gate rejects its
        // entire reason for being. Measured on a real drifted pair the pixel MAE is
        // 25.96 at the TRUE shift, i.e. every pixel contradicts a correct answer.
        //
        // What matters is whether the profile peak STANDS OUT locally: a genuine
        // alignment is sharp, an unrelated pair is flat. This is the same tree shape
        // the 2D path uses, evaluated on the 1D score.
        val localVerdict = crossValidateProfile(pa, pb, h, floor, scan)
        if (!localVerdict) {
            return reject1D("no prominent 1D peak (flat profile landscape)")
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

        // The cross-validation's own argmin is the accepted shift: it is the position
        // that best explains the PIXELS, and the ruling forbids adding a tolerance
        // constant on top of the profile's answer.
        // The +/-1 refinement can step below the accepted floor, and a shift that
        // leaves too few rows is not a legal crop however well it scores. Measured:
        // a hint leaving 60 rows was accepted until this check existed.
        if (h - refined < floor) {
            return reject1D("overlap ${h - refined} < $floor rows")
        }

        // The profile's own refined argmin is the answer: the ruling forbids adding a
        // pixel-derived tolerance on top of it.
        // IDENTITY ADJUDICATION of the 1D exit.
        //
        // Neither single metric suffices: a profile-only check accepts unrelated content
        // (measured: variant (e) accepted at shift 1060, rel=0.23), while a pixel-MAE
        // check rejects genuine content under drift (measured: MAE 25.96 at the TRUE
        // shift). The identity statistic is what the record established as the
        // discriminator, so it decides here.
        val identity = IdentityScore.at(a, b, refined)
        if (identity.defined) {
            val identical = identity.g1 <= IDENTITY_MAX_G1 && identity.g2 >= IDENTITY_MIN_G2
            if (!identical) {
                // Content inside the claimed overlap does not agree: the pair shares
                // nothing usable. Reported as no_overlap because the remedy is to
                // re-capture with overlap, not to wait for the page to settle.
                return reject1D(
                    "content does not coincide (G1=%.3f G2=%.3f) over %d blocks".format(
                        identity.g1, identity.g2, identity.occupiedBlocks,
                    ),
                    noContent = true,
                )
            }
        }

        return Match(
            accepted = true,
            shift = refined,
            overlap = h - refined,
            mae = refinedScore,
            medianMae = scan.median,
            confidence = relative,
            reason = "accepted(1D-Profile mad=%.2f rel=%.2f)".format(refinedScore, relative),
            ambiguous = false,
            strategy = MatchStrategy.Fallback1D,
        )
    }

    /**
     * Is the 1D winner a PROMINENT peak in its own metric?
     *
     * A local window around the winner is compared against the same window's median:
     * a genuine alignment scores far below its neighbours, an unrelated pair scores
     * the same everywhere. Uses the already-calibrated prominence ratio rather than a
     * new constant, and reuses epsilon for the zero-floor case.
     */
    private fun crossValidateProfile(
        pa: DoubleArray,
        pb: DoubleArray,
        h: Int,
        floor: Int,
        scan: ScanResult,
    ): Boolean {
        val lo = maxOf(1, scan.best.shift - crossRadius)
        val hi = minOf(h - floor, scan.best.shift + crossRadius)
        if (hi < lo) return true
        val scores = ArrayList<Double>(hi - lo + 1)
        for (s in lo..hi) {
            val rows = h - s
            if (rows < 1) continue
            scores.add(MatchSignals.profileMad(pa, pb, s, rows))
        }
        if (scores.size < 2) return true
        val sorted = scores.sorted()
        val median = sorted[sorted.size / 2]
        // Whole window perfect: no structure to judge by, do not veto.
        if (median <= ambiguityEpsilon) return true
        val ratio = scan.best.score / median
        return ratio < cfg.maxConfidenceRatio
    }

    /** What 2D cross-validation concluded about a 1D candidate. */
    private enum class CrossVerdict {
        /** Pixel-similar content was found and stands out: accept at its argmin. */
        Accepted,
        /** No pixel-similar content in the window: these screens share nothing. */
        NoContent,
        /** Similar content exists at several positions: position not knowable. */
        Ambiguous,
    }

    private data class CrossResult(
        val verdict: CrossVerdict,
        /** 2D argmin: the accepted shift when [verdict] is Accepted. */
        val shift: Int = 0,
        val bestMae: Double = Double.NaN,
        val medianMae: Double = Double.NaN,
        /** bestMae / medianMae over the local window. */
        val ratio: Double = Double.NaN,
        val detail: String = "",
    )

    /**
     * Re-checks a 1D candidate against pixels, over a window around it.
     *
     * The decision tree is Ruling 8's, which replaced the contradicted (a)/(b) split.
     * Two questions are asked of the same window, and BOTH use epsilon as their
     * resolution limit rather than any new constant:
     *
     * - Does a prominent peak exist?  -> ratio = best2d / median2d
     * - Is the best position pixel-IDENTICAL?  -> best2d <= epsilon
     *
     * The second question is what separates "shares nothing" from "shares a blank
     * region": in a blank overlap every position matches perfectly, so there is no
     * prominent peak, yet the content really is there. Calling that `no_overlap` would
     * tell the user to re-shoot with overlap when the overlap was never missing.
     */
    private fun crossValidate(a: Frame, b: Frame, h: Int, oMin: Int, centre: Int): CrossResult {
        val lo = maxOf(1, centre - crossRadius)
        val hi = minOf(h - oMin, centre + crossRadius)
        if (hi < lo) return CrossResult(CrossVerdict.NoContent, detail = "cross window empty")

        val scores = ArrayList<Candidate>(hi - lo + 1)
        for (s in lo..hi) {
            val rows = h - s
            if (rows < oMin) continue
            val v = MatchSignals.mae(a, s, b, 0, rows, subsample = 2)
            if (v.isFinite()) scores.add(Candidate(s, v))
        }
        if (scores.isEmpty()) return CrossResult(CrossVerdict.NoContent, detail = "cross no rows")

        val best = scores.minByOrNull { it.score }!!
        val sorted = scores.map { it.score }.sorted()
        val median = sorted[sorted.size / 2]
        // Whole window perfect: 0/0 would otherwise be NaN and fall through the
        // ratio test in an unspecified direction.
        val ratio = if (median <= ambiguityEpsilon) 1.0 else best.score / median

        val prominentPeak = ratio < cfg.maxConfidenceRatio
        val pixelIdentical = best.score <= ambiguityEpsilon

        return when {
            // Prominent peak AND within the failure level: a real, locatable overlap.
            prominentPeak && best.score < crossMaxMae -> CrossResult(
                CrossVerdict.Accepted,
                shift = best.shift, bestMae = best.score, medianMae = median, ratio = ratio,
            )
            // Prominent peak but above the failure level: paradoxically distinctive yet
            // not similar anywhere -- nothing to stitch.
            prominentPeak -> CrossResult(
                CrossVerdict.NoContent,
                bestMae = best.score, medianMae = median, ratio = ratio,
                detail = "no pixel-similar content (best=%.2f) in window".format(best.score),
            )
            // No prominent peak, but a perfect match exists: content is there, the
            // position is unresolvable (blank or uniform overlap).
            pixelIdentical -> CrossResult(
                CrossVerdict.Ambiguous,
                bestMae = best.score, medianMae = median, ratio = ratio,
                detail = "unresolvable position (best=%.3f<=%.2f ratio=%.2f)"
                    .format(best.score, ambiguityEpsilon, ratio),
            )
            // No prominent peak and nothing pixel-identical: shares nothing.
            else -> CrossResult(
                CrossVerdict.NoContent,
                bestMae = best.score, medianMae = median, ratio = ratio,
                detail = "no pixel-similar content (best=%.2f ratio=%.2f)"
                    .format(best.score, ratio),
            )
        }
    }

    /**
     * A 1D rejection.
     *
     * [noContent] marks the "these screens share nothing" case, which the contract
     * classifies as `no_overlap` rather than `unreliable`: the remedy is to re-shoot
     * with overlap, not to wait for the page to settle.
     */
    private fun reject1D(detail: String, noContent: Boolean = false) = Match(
        accepted = false,
        shift = 0,
        overlap = 0,
        mae = Double.POSITIVE_INFINITY,
        medianMae = Double.POSITIVE_INFINITY,
        confidence = Double.POSITIVE_INFINITY,
        reason = if (noContent) {
            "no_overlap(1D $detail)"
        } else {
            "complex_seam_unmatchable(1D $detail)"
        },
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

    /**
     * Absolute score margin under which a competing peak counts as indistinguishable.
     *
     * A ratio cannot decide this: variant (g) (a card repeated every 300 rows) ties the
     * true shift and truth+300 at exactly 0.0, and 0.0 < 0.0 * 1.12 is false. Any
     * rival this close means the same pixels appear at both offsets, so the alignment
     * is not knowable and the pair must be reported `unreliable` rather than cropped.
     */
    private val ambiguityEpsilon = 0.02

    /**
     * Radius, in rows, of the 2D cross-validation window around a 1D candidate.
     *
     * Geometric, not a decision threshold: it must be wide enough to contain the 2D
     * maes a real mis-refinement produces (a few rows) and narrow enough that the
     * median still describes "neighbouring positions" rather than the whole frame.
     * 40 rows is 3.3% of a 1200-row screen. Frozen after calibration on the synthetic
     * set, seed 20251128, step 400; see docs/HARNESS.md.
     */
    private val crossRadius = 40

    /**
     * MAE above which nothing in the cross-validation window counts as pixel-similar.
     *
     * This is the (a) branch of Ruling 6: it answers "do these screens share ANYTHING",
     * not "which shift is best". Reuses the calibrated failure level rather than
     * inventing one: [CoreConfig.maxMae] is the same value the 2D path treats as
     * "cannot match at all", so the two agree by construction.
     */
    private val crossMaxMae: Double = cfg.maxMae

    /**
     * Identity bounds for accepting a 1D result.
     *
     * Taken from the measured separation, not fitted: exact matches read G1 0.0000 /
     * G2 1.0000, unrelated content reads G1 0.78-0.83 / G2 0.000-0.003. These bounds
     * sit in the gap and are deliberately strict -- a drifted pair (G1 0.51, G2 0.035)
     * is therefore REFUSED, which is the exact-identity predicate the spec question Q1
     * is about. Loosening them is not a tuning decision.
     */
    private val IDENTITY_MAX_G1 = 0.30
    private val IDENTITY_MIN_G2 = 0.60

    private companion object {
        /** Rows that must remain beyond the overlap floor for a pair to be worth trying. */
        const val MIN_ROWS_SLACK = 16

        /** Positions closer than this to the winner cannot count as a rival. */
        const val RIVAL_GAP_DOWNSCALED = 8

        /** Most coarse valleys refined to full resolution per pair. */
        const val MAX_REFINED_CANDIDATES = 3

        /** Upper bound on the extra overlap the 1D path demands beyond O_MIN. */
        const val FALLBACK_MARGIN_MAX = 48

        /** Rows of the claimed overlap inspected by the 1D pixel corroboration. */
        const val VERIFY_MAX_ROWS = 240

        /** Reason used when neither strategy produced an answer. */
        const val RESULT_NO_MATCH = "complex_seam_unmatchable(no strategy produced a shift)"
    }
}
