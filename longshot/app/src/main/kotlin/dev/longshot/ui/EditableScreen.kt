// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.ui

import android.graphics.Bitmap
import dev.longshot.core.KeepRange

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

    /**
     * The bitmap-free view of this screen, for [EditorState].
     *
     * The state must not hold a Bitmap: that would drag `android.graphics` into a
     * file the UI logic is meant to be testable without.
     */
    fun toRow(): ScreenListRow = ScreenListRow(
        id = id,
        usedRows = usedRows,
        userEdited = userEdited,
    )
}
