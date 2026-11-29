// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * The one vocabulary for "what happened to this stitch".
 *
 * These strings are a CONTRACT, not display text:
 * - they appear in logcat, so a support log can be read without the app;
 * - they are the keys the UI maps to localized copy, so the code never hard-codes
 *   a sentence;
 * - they are stable across releases. Renaming one is a breaking change for any log
 *   analysis, so the names below are the only allowed spellings.
 *
 * They are deliberately English and never localized. Everything a user READS comes
 * from `strings.xml`; everything a developer READS comes from here.
 */
object ContractKeys {

    // --- session-level -----------------------------------------------------

    /** Fewer than [MIN_IMAGES] images were selected. Nothing was attempted. */
    const val TOO_FEW_IMAGES = "too_few_images"

    /** More images were offered than [MAX_IMAGES]; the extra ones were not used. */
    const val TRUNCATED = "truncated"

    // --- per-pair, matched -------------------------------------------------

    /** The pair aligned with the whole-frame MAE strategy. */
    const val MATCH_2D = "match_2d"

    /** The pair aligned only after the 1D profile fallback ran. */
    const val FALLBACK_1D = "fallback_1d"

    // --- per-pair, blocked -------------------------------------------------

    /**
     * The two screens are the same screen.
     *
     * Detected by the overlap pipeline (near-zero displacement), never by file
     * hash: a re-encoded but visually identical pair must still be caught, and a
     * hash would miss it.
     */
    const val DUPLICATE = "duplicate"

    /**
     * No trustworthy alignment exists: the screens do not share content, or the
     * content they share cannot be matched (a nested screenshot, a playing video).
     */
    const val NO_OVERLAP = "no_overlap"

    /**
     * An alignment exists but leaves too little overlap to crop against.
     *
     * Distinct from [NO_OVERLAP] because the remedy differs: this one can be fixed
     * by re-capturing that one screen with a smaller scroll, whereas no_overlap
     * means a screen is missing entirely.
     */
    const val INSUFFICIENT_OVERLAP = "insufficient_overlap"

    /**
     * An overlap candidate WAS found, but neither strategy reached confidence.
     *
     * Distinct from [NO_OVERLAP] because the remedy differs and the user must be
     * told which one applies: a candidate existed, so content was not skipped — the
     * page was probably still loading, a GIF/video frame moved, or the region is
     * visually ambiguous. The action is "re-shoot this pair after the page settles",
     * not "re-shoot with more overlap".
     */
    const val UNRELIABLE = "unreliable"

    /**
     * The frames carry so little structure that no strategy can align them.
     *
     * Never blocking on its own — it is reported alongside [NO_OVERLAP] — but the
     * distinction tells the user the screen was blank rather than mis-scrolled.
     */
    const val LOW_TEXTURE = "low_texture"

    /**
     * A keep range removed the region the neighbouring screen needed.
     *
     * Only reachable through an explicit crop range. v1.0.0 removes the manual crop
     * UI, so this is unreachable in the shipping path; it is kept as a status so an
     * older result cannot be misread as a matcher failure, but it is NOT one of the
     * nine canonical keys.
     */
    const val RANGES_LEAVE_NO_OVERLAP = "ranges_leave_no_overlap"

    // --- shape ------------------------------------------------------------

    /** Hard cap on images per stitch. A product limit, not a tuning knob. */
    const val MAX_IMAGES = 5

    /** Below this there is nothing to stitch: one screen is not a long image. */
    const val MIN_IMAGES = 2

    /**
     * Every key, so a test can assert the set rather than trusting prose.
     *
     * Adding a key here without a matching localization is what AC-02 is about.
     */
    /**
     * Keys that stop an export.
     *
     * Truncation is excluded on purpose: a truncated image is still correct for the
     * screens it holds, and the persistent banner keeps that honest. Low texture is
     * excluded too because it never appears alone.
     */
    val BLOCKING: Set<String> = setOf(
        DUPLICATE,
        NO_OVERLAP,
        INSUFFICIENT_OVERLAP,
        UNRELIABLE,
        LOW_TEXTURE,
    )

    /**
     * The NINE canonical keys.
     *
     * Low-texture and ranges-leave-no-overlap are intentionally excluded: neither is
     * independently actionable (low texture always accompanies a no_overlap or
     * insufficient_overlap verdict, and ranges are unreachable without a manual crop
     * UI), so promoting them to the external vocabulary would only add ambiguity.
     * They remain available as internal statuses.
     */
    val ALL: List<String> = listOf(
        TOO_FEW_IMAGES, TRUNCATED,
        MATCH_2D, FALLBACK_1D,
        DUPLICATE, NO_OVERLAP, INSUFFICIENT_OVERLAP, UNRELIABLE,
        LOW_TEXTURE,
    )

    /** Internal statuses that are not part of the external vocabulary. */
    val INTERNAL_ONLY: List<String> = listOf(RANGES_LEAVE_NO_OVERLAP)
}

/**
 * Maps the internal pair/flag vocabulary onto [ContractKeys].
 *
 * The internal names predate the contract and are used across the stitcher and its
 * tests; renaming them would churn five files to gain nothing. This object is the
 * single place where the two vocabularies meet, so a drift is a one-line fix here
 * rather than a hunt.
 */
object ContractMapping {

    /** Contract key for a pair result. */
    fun keyOf(status: PairStatus): String = when (status) {
        PairStatus.Ok -> ContractKeys.MATCH_2D
        PairStatus.DuplicateFrame -> ContractKeys.DUPLICATE
        PairStatus.SuspectedMissingScreen -> ContractKeys.NO_OVERLAP
        PairStatus.OverlapTooSmall -> ContractKeys.INSUFFICIENT_OVERLAP
        PairStatus.Unreliable -> ContractKeys.UNRELIABLE
        PairStatus.LowTexture -> ContractKeys.LOW_TEXTURE
        PairStatus.RangesLeaveNoOverlap -> ContractKeys.RANGES_LEAVE_NO_OVERLAP
    }

    /**
     * Contract key for a pair result, refined by HOW it was produced.
     *
     * A pair that only aligned after the fallback is `fallback_1d`, not `match_2d`:
     * the distinction is what tells a support log that the content was hostile,
     * even though the stitch succeeded.
     */
    fun keyOf(pair: PairResult): String = when (pair.status) {
        PairStatus.Ok -> when (pair.match.strategy) {
            MatchStrategy.Fallback1D -> ContractKeys.FALLBACK_1D
            MatchStrategy.Primary2D -> ContractKeys.MATCH_2D
        }
        else -> keyOf(pair.status)
    }

    /** True when the pair prevents a safe stitch (as opposed to merely warning). */
    fun isBlocking(status: PairStatus): Boolean = when (status) {
        PairStatus.Ok -> false
        // A duplicate is not a broken seam: the content is fine, it is just present
        // twice. v1.0.0 blocks on it so the user resolves it by re-selecting.
        PairStatus.DuplicateFrame -> true
        PairStatus.SuspectedMissingScreen -> true
        PairStatus.OverlapTooSmall -> true
        PairStatus.Unreliable -> true
        PairStatus.LowTexture -> true
        PairStatus.RangesLeaveNoOverlap -> true
    }
}
