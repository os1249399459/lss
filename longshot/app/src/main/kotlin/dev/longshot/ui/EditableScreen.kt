package dev.longshot.ui

import android.graphics.Bitmap
import dev.longshot.core.KeepRange
import dev.longshot.core.PairStatus

/**
 * One screenshot in the editor: the bitmap plus the user's keep range.
 *
 * The range is state the UI owns. Auto chrome detection only SEEDS it; once the
 * user drags a line the value is theirs and is never overwritten by a later
 * detection pass — that silent override is exactly what P8 forbids.
 */
data class EditableScreen(
    val id: String,
    val bitmap: Bitmap,
    val keep: KeepRange,
    /** True once the user changed the range by hand. */
    val userEdited: Boolean = false,
    /** MediaStore DATE_ADDED/DATE_MODIFIED in millis, or 0 when unavailable. */
    val takenAtMillis: Long = 0L,
    /** Display name, used for the filename-timestamp fallback when sorting. */
    val displayName: String = "",
) {
    val height: Int get() = bitmap.height
    val width: Int get() = bitmap.width

    /** Rows actually used when stitching. */
    val usedRows: Int get() = keep.rowsOf(height)

    /** Records a user edit. The range is no longer eligible for auto-detection. */
    fun withRange(range: KeepRange): EditableScreen = copy(keep = range, userEdited = true)
}

/** What the UI shows for one seam between two screens. */
data class SeamUi(
    val index: Int,
    /** Row in the composited preview. */
    val atRow: Int,
    val status: PairStatus,
    /** Overlap in rows, measured. */
    val overlap: Int,
    val overlapMin: Int,
    val detail: String,
) {
    /**
     * A seam is drawn in red when the pair could not be trusted. This is the only
     * signal a user needs to know which screen to re-capture or re-range.
     */
    val isProblem: Boolean get() = status != PairStatus.Ok

    val label: String
        get() = when (status) {
            PairStatus.Ok -> "seam $index: O=$overlap"
            PairStatus.OverlapTooSmall -> "seam $index: O=$overlap < $overlapMin"
            PairStatus.SuspectedMissingScreen -> "seam $index: screen may be missing"
            PairStatus.DuplicateFrame -> "seam $index: duplicate screen"
            PairStatus.Unreliable -> "seam $index: unreliable"
            PairStatus.LowTexture -> "seam $index: low texture"
            PairStatus.RangesLeaveNoOverlap -> "seam $index: crop removed the overlap"
        }
}
