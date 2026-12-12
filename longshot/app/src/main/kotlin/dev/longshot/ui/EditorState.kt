// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.ui

import androidx.annotation.StringRes
import dev.longshot.R
import dev.longshot.core.EditResult
import dev.longshot.core.PostSession
import dev.longshot.core.StitchFlags
import dev.longshot.core.policy.PolicyDecision
import dev.longshot.core.policy.PolicyResult

/**
 * The editor's state and the rules that derive a decision from it.
 *
 * Kept in its OWN file, free of `android.*` classes, so the real state machine can
 * be unit-tested on a plain JVM -- or under Robolectric when a test needs the actual
 * ViewModel. `EditorViewModel` (which owns the coroutines and the bitmap handling)
 * imports this and does nothing but drive it.
 *
 * Everything here is a pure function of the fields: no clocks, no I/O, no
 * side effects. That is what makes [EditorState.exportBlocked] and
 * [EditorState.exportNeedsConfirm] assertable without a device.
 */

/**
 * Why the full-screen image view was opened.
 *
 * The image view itself is shared; this is the only thing that differs between the
 * two entry points. Keeping it an enum (rather than a boolean plus a boolean) makes
 * the two states mutually exclusive by construction.
 */
enum class PreviewPurpose {
    /** Opened from the Export button: the bottom button confirms and opens SAF. */
    EXPORT,

    /** Opened by tapping the thumbnail: read-only, the bottom button just closes. */
    INSPECT,
}

/**
 * What the UI needs to know about one screen, with NO Bitmap.
 *
 * The bitmaps live in [EditorViewModel]; the state only carries what the list rows
 * render. Keeping the pixels out of the state is what makes this file free of
 * `android.*` types, so the state machine can be reasoned about (and unit-tested)
 * without an Android runtime.
 */
data class ScreenListRow(
    val id: String,
    /** Rows actually used when stitching. */
    val usedRows: Int,
    /** True once the user changed the crop by hand. */
    val userEdited: Boolean = false,
) {
    /** True when this row was removed and is still shown struck out. */
    val removedForUi: Boolean get() = id.endsWith(REMOVED_SUFFIX)

    companion object {
        /** Marker appended to an id to keep a removed row visible in the list. */
        const val REMOVED_SUFFIX = "#removed"
    }
}

/** What the editor screen is showing right now. */
data class EditorState(
    val screens: List<ScreenListRow> = emptyList(),
    val result: EditResult? = null,
    val policy: PolicyDecision? = null,
    val policyOverridden: Boolean = false,
    val busy: Boolean = false,
    /** String resource id shown in a snackbar, or 0 for none. */
    @androidx.annotation.StringRes val message: Int = 0,
    /** String resource id for the crop warning snackbar, or 0 for none. */
    @androidx.annotation.StringRes val cropWarning: Int = 0,
    /**
     * Blocking seam failure. P8.2 replaces red seam lines with a dialog: the same
     * information, delivered where it cannot be scrolled past.
     */
    val seamError: SeamError? = null,
    /**
     * True when the CURRENT result contains a seam that could not be matched.
     *
     * Separate from [seamError] because dismissing the dialog must not unlock export:
     * the pixels are still wrong, and the dialog is a notification, not a repair. Only
     * a new recompute (after changing crops or screens) clears this.
     */
    val seamUnresolved: Boolean = false,
    /**
     * How many picked screenshots the 5-screen cap discarded.
     *
     * Kept in state (not a toast) because the acceptance rule is a PERSISTENT
     * banner: after a toast fades, a truncated result looks like the whole post.
     */
    val droppedByCap: Int = 0,
    /**
     * Why the full-screen image view is open, or null when it is closed.
     *
     * ONE flag with two meanings rather than two booleans: the image view is a single
     * component, and it must never be possible to be "previewing for export" and
     * "just looking" at the same time. [PreviewPurpose] decides what the bottom
     * button does, nothing else.
     *
     * It lives in the ViewModel, not the composable, so a rotation does not silently
     * drop the user back to the editor mid-inspection.
     */
    val preview: PreviewPurpose? = null,
    /**
     * Rows cropped from the TOP of the first screen.
     *
     * Only the first frame ever has a top crop: below it every capture starts in
     * the middle of the page, so cutting the top would delete real content.
     */
    val topCrop: Int = 0,
    /**
     * Rows cropped from the BOTTOM of every screen.
     *
     * One value for the whole session because the floating composer is redrawn at
     * the same screen rows on each capture. Exposed as a single slider, not a
     * per-screen list: the user only ever needs to trim the last screen and see it
     * applied everywhere.
     */
    val bottomCrop: Int = 0,
    /** Height in rows of the first screen, so the UI can bound the top slider. */
    val firstScreenRows: Int = 0,
    /** Height in rows of any screen, so the UI can bound the bottom slider. */
    val screenRows: Int = 0,
) {
    /**
     * Data for the persistent truncation banner, or null when nothing was cut.
     *
     * Numbers rather than a formatted sentence: the sentence lives in strings.xml so
     * it follows the device language, and the acceptance rule pins its wording in
     * both languages.
     */
    val truncationNotice: Pair<Int, Int>?
        get() = if (droppedByCap <= 0) null
        else PostSession.MAX_SCREENS to droppedByCap

    /**
     * True when the engine could not measure a bottom bar, so the bottom UI (if any)
     * is still in the image and must be trimmed by hand.
     *
     * Deliberately a HINT, not a gate: the engine cannot tell a floating composer
     * from a post that simply has no bottom UI, so export is not blocked. The banner
     * points at the crop controls instead.
     */
    val bottomUnmeasured: Boolean get() = result?.bottomUnmeasured == true
    val atCap: Boolean get() = screens.size >= PostSession.MAX_SCREENS
    val canRemove: Boolean get() = screens.count { !it.removedForUi } > 1

    val flags: StitchFlags get() = result?.flags ?: StitchFlags()

    /** Export needs an explicit confirmation when anything is marked. */
    val exportNeedsConfirm: Boolean
        get() {
            val f = flags
            val policyBlocks = policy?.unavailable?.isNotEmpty() == true && !policyOverridden
            val rejected = policy?.results?.any {
                it.second is PolicyResult.Rejected
            } == true
            return (f.anyFailure || policyBlocks) && !rejected
        }

    val exportBlocked: Boolean
        get() = seamUnresolved || rejectedByPolicy

    /** Why export is off, so the button text names the real cause. */
    // The annotation goes on the getter: a property without a backing field cannot
    // carry a target-restricted annotation.
    val exportBlockedReason: Int
        @androidx.annotation.StringRes get() = when {
            rejectedByPolicy -> dev.longshot.R.string.export_blocked
            seamUnresolved -> dev.longshot.R.string.export_blocked_seam
            else -> 0
        }

    /** Content policy said no: export stays off regardless of anything else. */
    val rejectedByPolicy: Boolean
        get() = policy?.results?.any {
            it.second is PolicyResult.Rejected
        } == true
}
