// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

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

    /**
     * Chrome measured by [seed], reused by every [recompute].
     *
     * Cached rather than re-measured: re-detecting after the user has cropped would
     * measure the CROPPED frames and could report a different bottom, so the hint
     * would flicker as the user drags. The bar is a property of the capture, not of
     * the current edit.
     */
    private var seededChrome: Chrome = Chrome.NONE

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
        // Ranges are the MATCHING domain and stay symmetric. Keeping the top on the
        // first frame here breaks the shift's frame of reference: with top=132 the
        // measured shift came out 1001 instead of 869, off by exactly the kept rows.
        // The chrome is put BACK at composition time instead -- see TolerantStitcher,
        // which prepends the first frame's top rows and appends the last frame's
        // bottom rows AFTER the stitch, where no measurement depends on them.
        val live = frames.filterIndexed { i, _ -> !removed[i] }
        val chrome = ChromeDetector.detect(live, cfg, declaredTop = topInset)
        val top = topInset.coerceAtLeast(chrome.top)
        for (i in frames.indices) {
            // Never overwrite an edit the user made.
            if (ranges[i] == KeepRange.FULL) {
                ranges[i] = KeepRange(top = top, bottom = chrome.bottom)
            }
        }
        val seeded = chrome.copy(top = top)
        seededChrome = seeded
        return seeded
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
    /**
     * Whether [recompute] re-attaches the first screen's top rows and the last
     * screen's bottom rows.
     *
     * Off by default: chrome is excluded from the matching ranges precisely because a
     * pinned bar does not move, and a caller that wants the raw content geometry (or a
     * test asserting it) gets that. The app turns it on for the finished image.
     */
    var restoreChromeInOutput: Boolean = false

    fun recompute(): EditResult {
        val order = live
        val liveFrames = order.map { frames[it] }
        val liveRanges = order.map { ranges[it] }
        val result = stitcher.stitch(
            frames = liveFrames,
            ranges = liveRanges,
            maxScreens = maxScreens,
        )
        // PUT THE CHROME BACK (the product wants the page, not just its content).
        //
        // Chrome is excluded from the MATCHING ranges because a pinned bar does not
        // move between screens and therefore corrupts the MAE landscape (measured on a
        // real X capture: SEAM rejected with bottom=0, accepted at shift=869 once the
        // 242-row reply bar was excluded). But the finished image must show the real
        // top and bottom of the page, so the first frame's top rows and the last
        // frame's bottom rows are re-attached HERE, after every measurement is done.
        // Doing it here cannot shift any measured value, which is why the ranges above
        // stay symmetric.
        val withChrome = if (!restoreChromeInOutput) result.stitched else restoreChrome(
            stitched = result.stitched,
            firstFrame = liveFrames.firstOrNull(),
            lastFrame = liveFrames.lastOrNull(),
            firstTop = liveRanges.firstOrNull()?.top ?: 0,
            lastBottom = liveRanges.lastOrNull()?.bottom ?: 0,
        )
        // Map pair indices back to original screen indices for the UI.
        val pairs = result.pairs.mapIndexed { i, p ->
            p.copy(index = order.getOrElse(i + 1) { p.index })
        }
        // All three mean "this pair has no usable overlap any more", and all three
        // must block the stitch:
        //   RangesLeaveNoOverlap  -- the user's ranges removed the shared rows
        //   OverlapTooSmall       -- a strip remains, too thin to crop on safely
        //   SuspectedMissingScreen-- nothing in the legal range matched at all
        //
        // Omitting the third was a real gap: after a crop that leaves no overlap the
        // matcher reports "a screen may be missing" rather than "ranges leave no
        // overlap", so the UI was told nothing was wrong and the seam silently
        // shipped. Measured on the synthetic fixture: the cropped pair classified as
        // SuspectedMissingScreen and cropBreaksOverlap stayed false.
        val broken = pairs.filter {
            it.status == PairStatus.RangesLeaveNoOverlap ||
                it.status == PairStatus.OverlapTooSmall ||
                it.status == PairStatus.SuspectedMissingScreen
        }
        return EditResult(
            result = result.copy(pairs = pairs, stitched = withChrome),
            /** True when a crop change removed the overlap a pair needed. */
            cropBreaksOverlap = broken.isNotEmpty(),
            firstBrokenScreen = broken.firstOrNull()?.index,
            liveScreenIndices = order,
            chrome = seededChrome,
            bottomUnmeasured = seededChrome.bottom == 0 && liveFrames.size >= 2,
        )
    }

/**
     * Re-attaches the top chrome of the first screen and the bottom chrome of the last.
     *
     * No measurement depends on the result: this runs after stitching, so it cannot
     * move a shift. It is also skipped when the top/bottom were not excluded from the
     * ranges in the first place, so a caller that wants the bare content still gets it.
     */
    private fun restoreChrome(
        stitched: Stitched,
        firstFrame: Frame?,
        lastFrame: Frame?,
        firstTop: Int,
        lastBottom: Int,
    ): Stitched {
        if (firstFrame == null || lastFrame == null) return stitched
        val head = listOfNotNull(firstFrame.takeIf { firstTop > 0 })
            .flatMap { f -> (0 until minOf(firstTop, f.height)).map { row -> row } }
        val tail = listOfNotNull(lastFrame.takeIf { lastBottom > 0 })
            .flatMap { f -> ((f.height - minOf(lastBottom, f.height)) until f.height).map { row -> row } }
        if (head.isEmpty() && tail.isEmpty()) return stitched

        val source = if (head.isNotEmpty()) firstFrame else lastFrame!!
        val extraRows = head.size + tail.size
        val out = ByteArray((stitched.contentRows + extraRows) * stitched.width)
        var outRow = 0
        // Top chrome from the first frame.
        for (r in head) {
            System.arraycopy(source.data, r * stitched.width, out, outRow * stitched.width, stitched.width)
            outRow++
        }
        // The stitched content.
        System.arraycopy(
            stitched.data, 0, out, outRow * stitched.width,
            stitched.contentRows * stitched.width,
        )
        outRow += stitched.contentRows
        // Bottom chrome from the last frame.
        for (r in tail) {
            System.arraycopy(
                lastFrame.data, r * stitched.width,
                out, outRow * stitched.width, stitched.width,
            )
            outRow++
        }
        return stitched.copy(
            data = out,
            height = outRow,
            contentRows = outRow,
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
    /**
     * The chrome the engine measured for this session.
     *
     * A zero [Chrome.bottom] means it found NO trustworthy bottom bar, which is the
     * normal outcome when a floating composer sits at the screen bottom: it is
     * pinned to the screen rather than the page, so consecutive frames disagree
     * about it and no height can be measured. The editor surfaces that as a
     * "trim the bottom by hand" hint rather than cropping on a guess.
     */
    val chrome: Chrome = Chrome.NONE,
    /**
     * True when the bottom UI is likely present but unmeasurable.
     *
     * Set when a session of 2+ frames yielded no bottom measurement. It is a HINT,
     * not a diagnosis: the engine cannot distinguish "there is a floating bar" from
     * "this post simply has no bottom UI", so the UI wording must stay advisory.
     */
    val bottomUnmeasured: Boolean = false,
) {
    val flags: StitchFlags get() = result.flags
    val stitched: Stitched get() = result.stitched
}
