package dev.longshot.ui

import dev.longshot.core.EditResult
import dev.longshot.core.PairStatus

/**
 * A seam the user must fix before exporting.
 *
 * P8.2 replaces the red-line requirement: the same information (which pair failed
 * and why) is delivered as a blocking dialog, because a coloured line inside a
 * long preview is easy to scroll past and the export would still be wrong.
 */
data class SeamError(
    /** Index of the earlier screen of the failing pair. */
    val screenFrom: Int,
    /** Index of the later screen, i.e. screenFrom + 1. */
    val screenTo: Int,
    val reason: String,
) {
    val message: String
        get() = "Seam error between screen $screenFrom and screen $screenTo.\n" +
            "$reason\n" +
            "Please re-capture or adjust the crop."

    companion object {
        /**
         * The first untrustworthy pair, or null when every seam aligns.
         *
         * "Untrustworthy" is exactly what the acceptance list names: an overlap
         * under the minimum, or a match the matcher could not distinguish.
         */
        fun from(result: EditResult): SeamError? {
            for (p in result.result.pairs) {
                // `continue` cannot be used inside a when-expression, so a healthy
                // pair maps to null and the loop skips it.
                val reason: String? = when (p.status) {
                    PairStatus.Ok -> null
                    PairStatus.OverlapTooSmall -> "Overlap too small."
                    // P8.3: the message must name the likely cause, not just the
                    // state, because each cause has a different fix.
                    PairStatus.SuspectedMissingScreen ->
                        "No overlap found. You may have missed a screen."
                    PairStatus.Unreliable ->
                        "Overlap is too blurry. Ensure there are no videos/animated GIFs at the seam."
                    PairStatus.DuplicateFrame -> "Duplicate screen."
                    PairStatus.LowTexture -> "Too little texture to align."
                    PairStatus.RangesLeaveNoOverlap -> "The crop removed the overlap."
                }
                // Kotlin does not smart-cast a `?: continue` result to non-null
                // across the statement, so the value is taken explicitly.
                val text = reason ?: continue
                return SeamError(
                    screenFrom = p.index,
                    screenTo = p.index + 1,
                    reason = text,
                )
            }
            return null
        }
    }
}
