package dev.longshot.core

/**
 * Editor state and the recompute rules for manual ranges + seam preview.
 *
 * This lives in `:core` (not in the Compose layer) for one reason: the acceptance
 * rules for P8 are all about *what happens when a range changes*. "Adjusting the
 * top crop of screen 2 must recompute the overlap with screen 1, or report that no
 * overlap remains" is a decision, and decisions here are unit-tested rather than
 * verified by tapping a slider.
 *
 * Pure JVM: no Bitmap, no Android types.
 */
class RangeEditor(
    frames: List<Frame>,
    private val cfg: CoreConfig = CoreConfig(),
    private val maxScreens: Int = PostSession.MAX_SCREENS,
) {
    private val stitcher = TolerantStitcher(cfg)

    private val frames: List<Frame> = frames.take(maxScreens)

    /** Per-screen keep range. Auto-detected chrome seeds the ends only. */
    private val ranges: MutableList<KeepRange> =
        MutableList(this.frames.size) { KeepRange.FULL }

    /** Screens the user deleted (duplicates, out-of-order). */
    private val removed = BooleanArray(this.frames.size)

    /** Frames still in play, in order. */
    private val live: List<Int> get() = this.frames.indices.filter { !removed[it] }

    val screenCount: Int get() = live.size

    /** Current range of a live screen, in its original index order. */
    fun rangeOf(originalIndex: Int): KeepRange = ranges[originalIndex]

    /**
     * Seeds the ranges from measured chrome: only the bottom bar is measurable, so
     * only the bottom is seeded. The top inset comes from the caller (window
     * insets on a device) via [seedTop].
     */
    fun seed(topInset: Int = 0): Chrome {
        val chrome = ChromeDetector.detect(frames.filterIndexed { i, _ -> !removed[i] }, cfg)
        val top = topInset.coerceAtLeast(chrome.top)
        for (i in frames.indices) {
            // Never overwrite an edit the user made.
            if (ranges[i] == KeepRange.FULL) {
                ranges[i] = KeepRange(top = top, bottom = chrome.bottom)
            }
        }
        return chrome.copy(top = top)
    }

    /** Applies a manual crop. Returns false when the value was refused. */
    fun setRange(originalIndex: Int, range: KeepRange): Boolean {
        if (originalIndex !in frames.indices || removed[originalIndex]) return false
        val h = frames[originalIndex].height
        // A range that leaves no rows would silently drop the screen.
        if (range.rowsOf(h) < 1) return false
        ranges[originalIndex] = range
        return true
    }

    /** Nudges one bound by [delta] rows, clamped to a valid range. */
    fun nudge(originalIndex: Int, top: Boolean, delta: Int): KeepRange? {
        if (originalIndex !in frames.indices || removed[originalIndex]) return null
        val h = frames[originalIndex].height
        val cur = ranges[originalIndex]
        val next = if (top) {
            cur.copy(top = (cur.top + delta).coerceIn(0, h - cur.bottom - 1))
        } else {
            cur.copy(bottom = (cur.bottom + delta).coerceIn(0, h - cur.top - 1))
        }
        ranges[originalIndex] = next
        return next
    }

    /** Removes a screen (duplicate or out of order). Refuses to empty the session. */
    fun remove(originalIndex: Int): Boolean {
        if (originalIndex !in frames.indices || removed[originalIndex]) return false
        if (screenCount <= 1) return false
        removed[originalIndex] = true
        return true
    }

    /** Restores a removed screen at its original position. */
    fun restore(originalIndex: Int): Boolean {
        if (originalIndex !in frames.indices || !removed[originalIndex]) return false
        removed[originalIndex] = false
        return true
    }

    fun isRemoved(originalIndex: Int): Boolean =
        originalIndex in frames.indices && removed[originalIndex]

    /**
     * Recomputes everything from the current ranges.
     *
     * Returns the result AND, separately, whether the LAST range change broke the
     * overlap with the following screen — the condition the UI must surface as
     * "Crop breaks overlap with next screen".
     *
     * Recomputing from scratch (rather than patching one pair) is deliberate: a
     * range change on screen N affects the pair before it AND the pair after it,
     * and a local patch gets one of them wrong.
     */
    fun recompute(): EditResult {
        val order = live
        val liveFrames = order.map { frames[it] }
        val liveRanges = order.map { ranges[it] }
        val result = stitcher.stitch(
            frames = liveFrames,
            ranges = liveRanges,
            maxScreens = maxScreens,
        )
        // Map pair indices back to original screen indices for the UI.
        val pairs = result.pairs.mapIndexed { i, p ->
            p.copy(index = order.getOrElse(i + 1) { p.index })
        }
        val broken = pairs.filter {
            it.status == PairStatus.RangesLeaveNoOverlap || it.status == PairStatus.OverlapTooSmall
        }
        return EditResult(
            result = result.copy(pairs = pairs),
            /** True when a crop change removed the overlap a pair needed. */
            cropBreaksOverlap = broken.isNotEmpty(),
            firstBrokenScreen = broken.firstOrNull()?.index,
            liveScreenIndices = order,
        )
    }
}

/** Result of a recompute, with the UI-facing diagnostics. */
data class EditResult(
    val result: TolerantResult,
    val cropBreaksOverlap: Boolean,
    /** Original index of the screen whose pair broke, for the toast. */
    val firstBrokenScreen: Int?,
    val liveScreenIndices: List<Int>,
) {
    val flags: StitchFlags get() = result.flags
    val stitched: Stitched get() = result.stitched
}
