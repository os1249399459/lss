// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * Per-screen keep range, in rows of that screen's original frame.
 *
 * The explicit range is the point of P8: auto detection is a default, never an
 * override. Once the user sets a bound it is honoured verbatim, so a reply bar the
 * detector missed (or a header it wrongly cut) is fixable by hand.
 */
data class KeepRange(val top: Int, val bottom: Int) {
    init {
        require(top >= 0) { "top must be >= 0, got $top" }
        require(bottom >= 0) { "bottom must be >= 0, got $bottom" }
    }

    /** Rows kept from a frame of [frameHeight]. */
    fun rowsOf(frameHeight: Int): Int = (frameHeight - top - bottom).coerceAtLeast(0)

    /** Applies to a frame; returns an empty frame rather than throwing. */
    fun apply(frame: Frame): Frame = frame.crop(top, bottom)

    companion object {
        val FULL = KeepRange(0, 0)

        /** Convenience for the common "crop only the top" edit. */
        fun top(rows: Int) = KeepRange(top = rows, bottom = 0)

        /** Convenience for the common "crop only the bottom" edit. */
        fun bottom(rows: Int) = KeepRange(top = 0, bottom = rows)

        /** Auto-detected bounds for one frame. */
        fun auto(frameHeight: Int, chrome: Chrome) = KeepRange(
            top = chrome.top.coerceIn(0, frameHeight - 1),
            bottom = chrome.bottom.coerceIn(0, frameHeight - 1),
        )
    }
}

/** Why a pair could not be stitched, or that it could. */
enum class PairStatus {
    /** Aligned within tolerance; the pair contributes new rows. */
    Ok,

    /** Overlap exists but is under O_MIN: keep whole, never crop. */
    OverlapTooSmall,

    /** No overlap at all: a screen is missing between these two. */
    SuspectedMissingScreen,

    /** Match scored but is not distinctive or is ambiguous: keep whole. */
    Unreliable,

    /** The two frames are the same screen: delete one. */
    DuplicateFrame,

    /** Not enough texture to align on (blank or near-blank). */
    LowTexture,

    /**
     * Not an alignment problem: the user's keep ranges removed the overlap
     * region, so there is nothing left to compare.
     */
    RangesLeaveNoOverlap,
}

/**
 * One adjacent pair, decoded into what the UI and the exporter need.
 *
 * [status] is the single source of truth for "may this pair be cropped". Any
 * status other than [PairStatus.Ok] means the following screen is kept whole.
 */
data class PairResult(
    val index: Int,
    val match: Match,
    val status: PairStatus,
    /** Overlap in rows, clamped to >= 0. */
    val overlap: Int,
    /** Rows this pair contributes when [status] is Ok. */
    val newRows: Int,
    /** Human-readable, non-leaking explanation. */
    val detail: String,
) {
    val contributes: Boolean get() = status == PairStatus.Ok && newRows > 0
}

/**
 * Everything a stitched session carries, including every failure mode P8 names.
 *
 * Flags are separate booleans rather than one enum because they are not
 * exclusive: a session can be truncated AND contain a duplicate AND an unreliable
 * pair, and the export metadata must say all three.
 */
data class StitchFlags(
    val truncated: Boolean = false,
    val unreliable: Boolean = false,
    val overlapTooSmall: Boolean = false,
    val suspectedMissingScreen: Boolean = false,
    val duplicateFrame: Boolean = false,
    val lowTexture: Boolean = false,
    val rangesLeaveNoOverlap: Boolean = false,
) {
    val anyFailure: Boolean
        get() = unreliable || overlapTooSmall || suspectedMissingScreen ||
            duplicateFrame || lowTexture || rangesLeaveNoOverlap

    /** Sorted, stable keys for log lines and export metadata. */
    fun activeKeys(): List<String> = buildList {
        if (truncated) add("truncated")
        if (unreliable) add("unreliable")
        if (overlapTooSmall) add("overlap_too_small")
        if (suspectedMissingScreen) add("suspected_missing_screen")
        if (duplicateFrame) add("duplicate_frame")
        if (lowTexture) add("low_texture")
        if (rangesLeaveNoOverlap) add("ranges_leave_no_overlap")
    }

    companion object {
        /** Maps a pair status onto the session flags it implies. */
        fun of(statuses: List<PairStatus>, truncated: Boolean): StitchFlags = StitchFlags(
            truncated = truncated,
            unreliable = statuses.any { it == PairStatus.Unreliable },
            overlapTooSmall = statuses.any { it == PairStatus.OverlapTooSmall },
            suspectedMissingScreen = statuses.any { it == PairStatus.SuspectedMissingScreen },
            duplicateFrame = statuses.any { it == PairStatus.DuplicateFrame },
            lowTexture = statuses.any { it == PairStatus.LowTexture },
            rangesLeaveNoOverlap = statuses.any { it == PairStatus.RangesLeaveNoOverlap },
        )
    }
}
