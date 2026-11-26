package dev.longshot.ui

import androidx.annotation.StringRes
import dev.longshot.R
import dev.longshot.core.EditResult
import dev.longshot.core.PairStatus

/**
 * A seam the user must fix before exporting.
 *
 * P8.2 replaces the red-line requirement with a blocking dialog: the same
 * information (which pair failed and why) is delivered where it cannot be scrolled
 * past. The reason is carried as a string RESOURCE, not text, so the dialog follows
 * the device language; assembling sentences here would freeze them in English.
 */
data class SeamError(
    /** Index of the earlier screen of the failing pair. */
    val screenFrom: Int,
    /** Index of the later screen, i.e. screenFrom + 1. */
    val screenTo: Int,
    /** Localizable reason; the dialog formats this id with `R.string.seam_error_message`. */
    @StringRes val reasonRes: Int,
) {
    companion object {
        /**
         * The first untrustworthy pair, or null when every seam aligns.
         *
         * "Untrustworthy" is exactly what the acceptance list names: an overlap
         * under the minimum, or a match the matcher could not distinguish.
         */
        fun from(result: EditResult): SeamError? {
            for (p in result.result.pairs) {
                val reason: Int? = when (p.status) {
                    PairStatus.Ok -> null
                    PairStatus.OverlapTooSmall -> R.string.seam_reason_overlap_too_small
                    PairStatus.SuspectedMissingScreen -> R.string.seam_reason_missing_screen
                    PairStatus.Unreliable -> R.string.seam_reason_unreliable
                    PairStatus.DuplicateFrame -> R.string.seam_reason_duplicate
                    PairStatus.LowTexture -> R.string.seam_reason_low_texture
                    PairStatus.RangesLeaveNoOverlap -> R.string.seam_reason_crop_removed
                }
                // Kotlin does not smart-cast `?: continue` across statements.
                val res = reason ?: continue
                return SeamError(
                    screenFrom = p.index,
                    screenTo = p.index + 1,
                    reasonRes = res,
                )
            }
            return null
        }
    }
}
