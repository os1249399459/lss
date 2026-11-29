// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * What one stitching attempt produced, in the form the UI and the logs both need.
 *
 * The single place a caller looks: it either has an image, or a contract key saying
 * why not, plus the per-pair evidence behind either answer. Nothing in the UI should
 * have to re-derive a status from flags.
 */
data class StitchResult(
    /** The composed image, or null when the attempt was blocked or produced nothing. */
    val image: Stitched?,

    /**
     * Contract keys for this attempt, always non-empty.
     *
     * Contains [ContractKeys.MATCH_2D] / [ContractKeys.FALLBACK_1D] for a successful
     * session, and the blocking key (plus any warnings) otherwise. A caller that
     * wants "did it work" checks [blockedOn] rather than guessing from the list.
     */
    val statusKeys: List<String>,

    /** One entry per adjacent pair, in final order. Empty for a single image. */
    val perPairDiagnostics: List<PairDiagnostic>,

    /** How many images were offered, before the cap. */
    val imagesOffered: Int,

    /** How many images actually took part. */
    val imagesUsed: Int,
) {
    /**
     * The key that stops this result being exported, or null when it is usable.
     *
     * Truncation is NOT blocking: a truncated image is still a correct image of the
     * screens it contains, and the persistent banner is what makes it honest.
     */
    val blockedOn: String?
        get() = statusKeys.firstOrNull { it in ContractKeys.BLOCKING }

    val blocked: Boolean get() = blockedOn != null

    /** True when any pair needed the 1D fallback, even though the result is usable. */
    val usedFallback: Boolean get() = statusKeys.contains(ContractKeys.FALLBACK_1D)

    /** True when the 5-image cap discarded something. */
    val truncated: Boolean get() = statusKeys.contains(ContractKeys.TRUNCATED)

    companion object {
        /** A blocked attempt: no image, one or more keys, and the evidence. */
        fun blocked(
            key: String,
            diagnostics: List<PairDiagnostic> = emptyList(),
            offered: Int = 0,
            used: Int = 0,
            extraKeys: List<String> = emptyList(),
        ) = StitchResult(
            image = null,
            statusKeys = (listOf(key) + extraKeys).distinct(),
            perPairDiagnostics = diagnostics,
            imagesOffered = offered,
            imagesUsed = used,
        )
    }
}

/**
 * The evidence for ONE adjacent pair, as a log line or a dialog needs it.
 *
 * [index] is the index of the LATER screen in the final queue, so "screen 3-4" in a
 * message maps directly to what the user sees in the list.
 */
data class PairDiagnostic(
    val index: Int,
    /** Contract key for this pair (never a localized sentence). */
    val key: String,
    /** Rows of overlap the matcher measured, 0 when it could not. */
    val overlap: Int,
    /** Rows the content moved, 0 when unmatched. */
    val shift: Int,
    /** Scale-free match quality, or +inf when there was no match. */
    val confidence: Double,
    /** Which strategy answered, for logs. */
    val strategy: MatchStrategy,
) {
    val blocking: Boolean get() = key in ContractKeys.BLOCKING

    /** One line, greppable, English only. */
    fun logLine(): String =
        "pair $index: key=$key strategy=${strategy.name} shift=$shift " +
            "overlap=$overlap confidence=${
                if (confidence.isFinite()) "%.3f".format(confidence) else "inf"
            }"
}
