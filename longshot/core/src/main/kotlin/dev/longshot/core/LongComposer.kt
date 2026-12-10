// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/** A composed long image: grayscale rows, plus how they were assembled. */
data class Stitched(
    val width: Int,
    val height: Int,
    val data: ByteArray,
    val rowsPerFrame: List<Int>,
    val notes: List<String>,
    /** Content rows only; excludes the truncation marker. */
    val contentRows: Int,
    val truncated: Boolean,
)

/**
 * Composes aligned frames into one tall image, capped at [maxScreens] screens.
 *
 * Geometry contract, which is where long-screenshot stitchers actually break:
 * - `nextFree` is the first output row not yet written — a cursor past written
 *   content, NOT the top of the last frame.
 * - An accepted frame contributes exactly `shift` new rows, taken from its
 *   bottom, and they are written at `nextFree` in page order.
 * - A REJECTED frame is kept whole and flagged. Cropping on a bad match yields
 *   an image that looks plausible and has a hole in it; a visible duplicate is
 *   recoverable, a silent omission is not.
 */
class LongComposer(
    private val width: Int,
    private val maxHeight: Int = 32_000,
) {
    private var target: ByteArray? = null
    private var capacityRows = 0
    private var nextFree = 0

    /**
     * Composes with PER-FRAME chrome.
     *
     * The X bottom bar hides while scrolling, so the bottom inset genuinely
     * differs between captures. Stripping one session-wide height would
     * under-crop the tall frames (leaving the nav bar inside the image) or
     * over-crop the short ones (cutting real content). Each frame is therefore
     * cropped by its OWN measurement.
     *
     * Top is the same for every frame (it is the status bar, declared from the
     * window insets); bottom is per frame.
     */
    fun compose(
        frames: List<Frame>,
        matches: List<Match>,
        chromePerFrame: List<Chrome>,
        maxScreens: Int = 5,
        forceMarker: Boolean = false,
        markerText: String = "TRUNCATED AT 5 SCREENS",
        contentContinues: Boolean = false,
    ): Stitched {
        require(frames.isNotEmpty()) { "no frames" }
        require(frames.all { it.width == width }) { "frames must share width $width" }

        val used = frames.take(maxScreens)
        val pairs = matches.take(maxScreens - 1)
        val truncated = frames.size > maxScreens ||
            (frames.size == maxScreens && contentContinues) ||
            forceMarker

        val notes = ArrayList<String>()
        val rowsPerFrame = ArrayList<Int>()

        /** Chrome for frame [i], falling back to the first entry / NONE. */
        fun chromeAt(i: Int): Chrome =
            chromePerFrame.getOrNull(i) ?: chromePerFrame.firstOrNull() ?: Chrome.NONE

        // First frame: keep its TOP (the finished image shows the real top of the
        // page), cut its OWN bottom (that region is the reply/nav bar and the next
        // frame supplies what is below it).
        val firstChrome = chromeAt(0)
        val first = used[0].crop(0, firstChrome.bottom)
        val firstRows = minOf(first.height, maxHeight)
        ensure(firstRows)
        System.arraycopy(first.data, 0, target!!, 0, firstRows * width)
        nextFree = firstRows
        rowsPerFrame.add(firstRows)

        for (i in 1 until used.size) {
            val m = pairs.getOrNull(i - 1)
            val isLastFrame = i == used.size - 1
            val keepBottomIfLast = isLastFrame && !truncated
            val own = chromeAt(i)
            // Only this frame's own insets are used here.
            val usable = if (keepBottomIfLast) {
                used[i].crop(own.top, 0)
            } else {
                used[i].crop(own.top, own.bottom)
            }

            if (m == null || !m.accepted) {
                val rows = minOf(usable.height, maxHeight - nextFree)
                if (rows > 0) {
                    ensure(nextFree + rows)
                    System.arraycopy(usable.data, 0, target!!, nextFree * width, rows * width)
                    nextFree += rows
                    rowsPerFrame.add(rows)
                    notes.add("frame $i: kept_whole (${m?.reason ?: "no_pair"})")
                } else {
                    rowsPerFrame.add(0)
                    notes.add("frame $i: dropped (height cap)")
                }
                continue
            }

            val take = minOf(m.shift, usable.height)
            val rows = minOf(take, maxHeight - nextFree)
            if (rows <= 0) {
                rowsPerFrame.add(0)
                notes.add("frame $i: nothing_new")
                continue
            }
            ensure(nextFree + rows)
            val srcTop = usable.height - take
            System.arraycopy(
                usable.data, srcTop * width,
                target!!, nextFree * width,
                rows * width,
            )
            nextFree += rows
            rowsPerFrame.add(rows)
        }

        val contentRows = nextFree
        var data = target!!.copyOf(nextFree * width)
        if (truncated) {
            val bar = TruncationMarker.paint(width, contentRows, markerText)
            val joined = ByteArray((contentRows + bar.rows) * width)
            System.arraycopy(data, 0, joined, 0, data.size)
            System.arraycopy(bar.data, 0, joined, contentRows * width, bar.data.size)
            data = joined
            notes.add("truncated: marker ${bar.rows}px appended")
        }
        return Stitched(
            width = width,
            height = if (truncated) contentRows + TruncationMarker.HEIGHT else contentRows,
            data = data,
            rowsPerFrame = rowsPerFrame,
            notes = notes,
            contentRows = contentRows,
            truncated = truncated,
        )
    }

    fun compose(
        frames: List<Frame>,
        matches: List<Match>,
        chrome: Chrome,
        maxScreens: Int = 5,
        forceMarker: Boolean = false,
        markerText: String = "TRUNCATED AT 5 SCREENS",
        /** True when the page visibly continues past the last captured screen. */
        contentContinues: Boolean = false,
    ): Stitched {
        require(frames.isNotEmpty()) { "no frames" }
        require(frames.all { it.width == width }) { "frames must share width $width" }

        val used = frames.take(maxScreens)
        val pairs = matches.take(maxScreens - 1)
        // Two different reasons to truncate, and both must mark:
        // 1. more captures existed than the cap allows;
        // 2. exactly `maxScreens` were captured and the page still had content —
        //    the cap, not the end of the post, is what stopped us. Without this
        //    the 5-screen limit would silently look like a complete post.
        val truncated = frames.size > maxScreens ||
            (frames.size == maxScreens && contentContinues) ||
            forceMarker

        val notes = ArrayList<String>()
        val rowsPerFrame = ArrayList<Int>()

        // The first frame keeps its TOP: chrome is skipped only for MATCHING (a pinned
        // bar does not move between screens, so it corrupts the MAE landscape), but the
        // finished image must show the real top of the page. Its bottom is still cut:
        // that region is the reply bar, and the next frame supplies everything below it.
        val first = used[0].crop(0, chrome.bottom)
        val firstRows = minOf(first.height, maxHeight)
        ensure(firstRows)
        System.arraycopy(first.data, 0, target!!, 0, firstRows * width)
        nextFree = firstRows
        rowsPerFrame.add(firstRows)

        for (i in 1 until used.size) {
            val m = pairs.getOrNull(i - 1)
            // The last frame in a truncated result has no pair: it is the 5th
            // screen and its content is complete up to itself, so it is kept
            // whole rather than guessed at.
            val isLastFrame = i == used.size - 1
            // The last frame of an UNTRUNCATED result keeps its bottom: that is the end
            // of the post in the real page, so the reply bar belongs in the output. On a
            // truncated result the cap ended the run mid-content, so the bar is not the
            // end of anything and is still cut.
            val keepBottomIfLast = isLastFrame && !truncated
            val usable = if (keepBottomIfLast) {
                used[i].crop(chrome.top, 0)
            } else {
                used[i].crop(chrome.top, chrome.bottom)
            }

            if (m == null || !m.accepted) {
                val rows = minOf(usable.height, maxHeight - nextFree)
                if (rows > 0) {
                    ensure(nextFree + rows)
                    System.arraycopy(usable.data, 0, target!!, nextFree * width, rows * width)
                    nextFree += rows
                    rowsPerFrame.add(rows)
                    notes.add("frame $i: kept_whole (${m?.reason ?: "no_pair"})")
                } else {
                    rowsPerFrame.add(0)
                    notes.add("frame $i: dropped (height cap)")
                }
                continue
            }

            val take = minOf(m.shift, usable.height)
            val rows = minOf(take, maxHeight - nextFree)
            if (rows <= 0) {
                rowsPerFrame.add(0)
                notes.add("frame $i: nothing_new")
                continue
            }
            ensure(nextFree + rows)
            // Source offset: the new rows are the BOTTOM `take` rows of the frame.
            val srcTop = usable.height - take
            System.arraycopy(
                usable.data, srcTop * width,
                target!!, nextFree * width,
                rows * width,
            )
            nextFree += rows
            rowsPerFrame.add(rows)
        }

        val contentRows = nextFree
        var data = target!!.copyOf(nextFree * width)
        if (truncated) {
            val bar = TruncationMarker.paint(width, contentRows, markerText)
            val joined = ByteArray((contentRows + bar.rows) * width)
            System.arraycopy(data, 0, joined, 0, data.size)
            System.arraycopy(bar.data, 0, joined, contentRows * width, bar.data.size)
            data = joined
            notes.add("truncated: marker ${bar.rows}px appended")
        }
        return Stitched(
            width = width,
            height = if (truncated) contentRows + TruncationMarker.HEIGHT else contentRows,
            data = data,
            rowsPerFrame = rowsPerFrame,
            notes = notes,
            contentRows = contentRows,
            truncated = truncated,
        )
    }

    private fun ensure(rows: Int) {
        if (target != null && capacityRows >= rows) return
        var cap = if (capacityRows == 0) 2048 else capacityRows
        while (cap < rows) cap *= 2
        cap = minOf(cap, maxHeight)
        val next = ByteArray(width * cap)
        target?.let { System.arraycopy(it, 0, next, 0, minOf(it.size, next.size)) }
        target = next
        capacityRows = cap
    }
}
