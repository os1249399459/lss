// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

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
    /**
     * What the user can actually DO about this failure (P10.0).
     *
     * A named cause with no instruction is a dead end, so every failure maps to one
     * of these and the dialog renders the matching sentence as its recovery line.
     */
    @StringRes val recoveryRes: Int = R.string.seam_recovery_overlap,
    /**
     * True when both matchers failed on a nested-image seam.
     *
     * The dialog uses it to drop the "adjust the crop" advice: adjusting a crop cannot
     * help when there is no overlap to begin with, only a re-capture with more shared
     * content can.
     */
    val isComplexSeam: Boolean = false,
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
                // A seam where BOTH strategies failed gets its own message: the
                // matcher says why in `match.reason`, and that distinction is the
                // difference between "you scrolled too far" and "this screen is a
                // nested image, re-capture with more shared content". The status is
                // the same (Unreliable / SuspectedMissingScreen), so it has to be
                // read from the reason.
                if (p.match.reason.startsWith("complex_seam_unmatchable")) {
                    return SeamError(
                        screenFrom = p.index,
                        screenTo = p.index + 1,
                        reasonRes = R.string.seam_reason_complex,
                        recoveryRes = R.string.seam_recovery_overlap,
                        isComplexSeam = true,
                    )
                }
                // Reason AND remedy together: a status without a next step leaves the
                // user stuck in a blocking dialog, which is the P10.0 defect.
                val reason: Pair<Int, Int>? = when (p.status) {
                    PairStatus.Ok -> null
                    // Misaligned or a screen was skipped: both are cured by re-shooting
                    // with more shared content, so they share the overlap sentence.
                    PairStatus.OverlapTooSmall ->
                        R.string.seam_reason_overlap_too_small to R.string.seam_recovery_overlap
                    PairStatus.SuspectedMissingScreen ->
                        R.string.seam_reason_missing_screen to R.string.seam_recovery_overlap
                    PairStatus.Unreliable ->
                        R.string.seam_reason_unreliable to R.string.seam_recovery_overlap
                    PairStatus.DuplicateFrame ->
                        R.string.seam_reason_duplicate to R.string.seam_recovery_duplicate
                    PairStatus.LowTexture ->
                        R.string.seam_reason_low_texture to R.string.seam_recovery_overlap
                    PairStatus.RangesLeaveNoOverlap ->
                        R.string.seam_reason_crop_removed to R.string.seam_recovery_overlap
                }
                // Kotlin does not smart-cast `?: continue` across statements.
                val pair = reason ?: continue
                return SeamError(
                    screenFrom = p.index,
                    screenTo = p.index + 1,
                    reasonRes = pair.first,
                    recoveryRes = pair.second,
                )
            }
            return null
        }
    }
}
