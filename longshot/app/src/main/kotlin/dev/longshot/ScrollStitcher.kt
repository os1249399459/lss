package dev.longshot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Stitches successive screen frames into one tall image.
 *
 * The naive approach — "I scrolled by N pixels, so append the bottom N pixels
 * of the new frame" — does not work. An injected gesture moves content by an
 * amount that depends on the view, its fling behaviour, and how much content
 * is left; you cannot know it up front. So each new frame is *matched* against
 * the previous one: take a horizontal band from the bottom of the previous
 * frame, find where it landed in the new frame, and append only what is below
 * that.
 *
 * Matching is done on per-row luma signatures rather than full pixels — 160
 * samples per row is enough to identify a band and is fast enough to run on
 * every frame.
 */
class ScrollStitcher(
    screenWidth: Int,
    statusBarPx: Int,
    navBarPx: Int
) {
    private val targetW = min(MAX_WIDTH, screenWidth)
    private val scale = targetW.toFloat() / screenWidth
    private val topCrop = (statusBarPx * scale).roundToInt()
    private val bottomCrop = (navBarPx * scale).roundToInt()

    private val strips = ArrayList<Bitmap>()
    private var prevLuma: Array<IntArray>? = null

    /** Same grid rows but covering the full content height, kept for pinned-bar detection. */
    private var prevFullLuma: Array<IntArray>? = null

    /**
     * Height in content px of a bottom strip that does not scroll — a reply
     * box, input bar or pinned footer.
     *
     * The bug this exists for: every strip used to run to the bottom of the
     * content area, so a pinned bar was copied into each one and appeared once
     * per frame in the stitched image. Detected once from frame 2 and then
     * excluded from every strip.
     */
    private var pinnedBottomPx = 0

    var frameCount = 0
        private set

    var stitchedHeight = 0
        private set

    /**
     * How far the injected gesture asked the content to move, in screen px.
     *
     * Periodic content (chat rows, comment lists) matches equally well at
     * every repeat, so the pixel matcher alone cannot tell which match is
     * real. The gesture distance is the tiebreaker: injected swipes move the
     * content by roughly what was asked, so among equally scoring candidates
     * the one nearest this value is the correct one. Set to a negative value
     * to disable.
     */
    var expectedScrollPx: Int = -1

    val isFull: Boolean
        get() = stitchedHeight >= MAX_HEIGHT

    /**
     * Offers one captured frame. Returns true if it contributed new content.
     *
     * A false return is meaningful: it means the screen did not move, so the
     * caller should stop scrolling — either the content hit its bottom or the
     * view does not scroll at all.
     *
     * Does not take ownership of [frame]; the caller still recycles it.
     */
    fun offer(frame: Bitmap): Boolean {
        val scaled = if (frame.width != targetW) {
            Bitmap.createScaledBitmap(frame, targetW, (frame.height * scale).roundToInt(), true)
        } else {
            frame
        }
        try {
            val contentTop = topCrop
            val contentBottom = scaled.height - bottomCrop
            val ch = contentBottom - contentTop
            if (ch < TEMPLATE_H * 2) return false

            val luma = lumaGrid(scaled, contentTop, ch)
            val prev = prevLuma

            if (prev == null) {
                // First frame: keep the status bar so the top edge looks natural.
                strips.add(crop(scaled, 0, contentBottom))
                stitchedHeight += contentBottom
                prevLuma = luma
                prevFullLuma = lumaGrid(scaled, contentTop, ch)
                frameCount = 1
                return true
            }

            val ph = prev.size

            // A single band cut from the bottom is unreliable: it can land on a
            // pinned footer, an input bar, or a repeated list row. Scan bands
            // upward and take the first one that matches unambiguously, so a
            // static bottom element cannot abort an otherwise good capture.
            val match = findMatch(prev, luma, ch)
            if (match == null) {
                Log.d(TAG, "rejected: no confident unique match in any band")
                return false
            }

            // Row in the new frame that corresponds to the previous frame's bottom.
            val newStart = match.bestRow + (ph - match.templateStart)
            if (newStart >= ch) return false

            // Every strip ends at the same row, so anything pinned to the bottom
            // would be duplicated once per frame. Find that strip and stop the
            // strips above it.
            val full = lumaGrid(scaled, contentTop, ch)
            if (pinnedBottomPx == 0) {
                pinnedBottomPx = detectPinnedBottom(prevFullLuma, full, ch)
                if (pinnedBottomPx > 0) {
                    Log.d(TAG, "pinned bottom bar: ${pinnedBottomPx}px")
                    trimFirstStrip()
                }
            }
            prevFullLuma = full
            val usefulBottom = ch - pinnedBottomPx

            val piece = crop(scaled, contentTop + newStart, usefulBottom - newStart)
            if (piece.height <= 0) return false
            strips.add(piece)
            stitchedHeight += piece.height
            prevLuma = luma
            frameCount++
            return true
        } finally {
            if (scaled !== frame) scaled.recycle()
        }
    }

    /**
     * Removes the pinned bar from the first strip, which was taken before the
     * bar was known to be pinned (frame 1 keeps the status bar, so its strip is
     * taller than the content area).
     */
    private fun trimFirstStrip() {
        if (strips.isEmpty() || pinnedBottomPx <= 0) return
        val first = strips[0]
        val keep = first.height - pinnedBottomPx
        if (keep <= 0) return
        val trimmed = crop(first, 0, keep)
        strips[0] = trimmed
        first.recycle()
        stitchedHeight -= pinnedBottomPx
    }

    /**
     * Measures how much of the bottom of the frame did not move between two
     * frames, in content px.
     *
     * A reply box or input bar stays put while the list behind it scrolls, so
     * its rows are identical across frames. Walking up from the bottom, the
     * first row that differs marks the top of the pinned region. Requires a
     * run of identical rows to avoid treating a coincidental match as pinned.
     */
    private fun detectPinnedBottom(
        prevFull: Array<IntArray>?,
        full: Array<IntArray>,
        contentH: Int
    ): Int {
        if (prevFull == null || prevFull.size != full.size) return 0
        var same = 0
        var r = contentH - 1
        while (r >= 0) {
            val a = prevFull[r]
            val b = full[r]
            var diff = 0
            for (c in a.indices) diff += abs(a[c] - b[c])
            if (diff / COLS > PINNED_ROW_TOLERANCE) break
            same++
            r--
        }
        return if (same >= MIN_PINNED_ROWS) same else 0
    }

    /** Concatenates everything collected so far. Null if nothing was captured. */
    fun stitch(): Bitmap? {
        if (strips.isEmpty()) return null
        val height = min(stitchedHeight, MAX_HEIGHT)
        // ARGB_8888 keeps text crisp; RGB_565 caused visible colour banding on
        // grey UI text. The extra memory is fine for a single export bitmap.
        val result = Bitmap.createBitmap(targetW, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        var y = 0
        for (strip in strips) {
            if (y >= height) break
            canvas.drawBitmap(strip, 0f, y.toFloat(), null)
            y += strip.height
        }
        return result
    }

    fun recycle() {
        for (s in strips) s.recycle()
        strips.clear()
        prevLuma = null
        prevFullLuma = null
    }

    private fun crop(src: Bitmap, top: Int, height: Int): Bitmap {
        val out = Bitmap.createBitmap(targetW, height, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(src, 0f, -top.toFloat(), null)
        return out
    }

    /**
     * Finds a band of the previous frame that moved by a plausible amount in
     * [luma], and returns where it landed.
     *
     * Two failure modes are handled here rather than by bail-out:
     *  - a band pinned to the bottom (footer, input bar) never moves, so it is
     *    skipped instead of being read as "the screen is static";
     *  - periodic content gives several equally good matches, so a candidate
     *    is only accepted if the winner beats non-adjacent alternatives.
     *
     * The static test is positional (`bestRow` vs `templateStart`), not a
     * comparison of diff values: on repetitive content the self-position and
     * the true position can both score ~0, and comparing scores would reject
     * a perfectly good scroll.
     */
    private fun findMatch(
        prev: Array<IntArray>,
        luma: Array<IntArray>,
        contentH: Int
    ): Match? {
        var start = chooseTemplateStart(prev)
        var tries = 0
        while (start >= 0 && tries < MAX_BANDS) {
            tries++
            val searchMax = min(start + SEARCH_SLACK, contentH - TEMPLATE_H)
            if (searchMax >= 0) {
                val diffs = LongArray(searchMax + 1)
                var bestRow = -1
                var bestDiff = Long.MAX_VALUE
                for (r in 0..searchMax) {
                    var diff = 0L
                    var rows = 0
                    var y = 0
                    while (y < TEMPLATE_H) {
                        val a = prev[start + y]
                        val b = luma[r + y]
                        for (c in a.indices) diff += abs(a[c] - b[c])
                        rows++
                        y += ROW_STEP
                    }
                    val norm = diff / (rows * COLS)
                    diffs[r] = norm
                    if (norm < bestDiff) {
                        bestDiff = norm
                        bestRow = r
                    }
                }

                if (bestRow >= 0 && bestDiff <= MATCH_THRESHOLD) {
                    // Nothing moved *for this band*: it is pinned (footer/input
                    // bar). Try a band higher up instead of ending the capture.
                    val moved = abs(start - bestRow) >= MIN_SCROLL
                    if (moved) {
                        // Collect every candidate that is as good as the winner.
                        // On periodic content there are several; a single one
                        // means the match is already unique.
                        val rivals = ArrayList<Int>()
                        for (r in 0..searchMax) {
                            if (abs(r - bestRow) > ADJACENCY_PX &&
                                diffs[r] <= bestDiff + UNIQUENESS_MARGIN
                            ) {
                                rivals.add(r)
                            }
                        }
                        if (rivals.isEmpty()) return Match(start, bestRow)

                        // Ambiguous by pixels. Break the tie with the distance the
                        // gesture actually asked for, which repeat cycles cannot fake.
                        val expected = expectedScrollPx
                        if (expected > 0) {
                            val pick = rivals.minBy { abs((start - it) - expected) }
                            val err = abs((start - pick) - expected)
                            if (err <= EXPECTED_SCROLL_TOLERANCE) {
                                Log.d(TAG, "band@$start ambiguous, gesture tiebreak -> $pick")
                                return Match(start, pick)
                            }
                        }
                        Log.d(TAG, "band@$start ambiguous (${rivals.size} rivals, no tiebreak)")
                    }
                }
            }
            start -= TEMPLATE_H / 2
        }
        return null
    }

    private data class Match(val templateStart: Int, val bestRow: Int)

    /**
     * Picks the lowest band whose vertical luma activity is high enough to
     * identify a unique match — i.e. one containing text or edges rather than
     * a flat fill. Walks upward in half-band steps until it finds one.
     */
    private fun chooseTemplateStart(luma: Array<IntArray>): Int {
        val bottomMost = luma.size - TEMPLATE_H - BOTTOM_MARGIN
        var start = bottomMost
        while (start >= 0) {
            var activity = 0L
            var samples = 0
            var y = 0
            while (y < TEMPLATE_H - ROW_STEP) {
                val a = luma[start + y]
                val b = luma[start + y + ROW_STEP]
                for (c in a.indices) activity += abs(b[c] - a[c])
                samples += a.size
                y += ROW_STEP
            }
            if (activity / samples >= MIN_TEMPLATE_ACTIVITY) return start
            start -= TEMPLATE_H / 2
        }
        // Everything is flat; fall back to the bottom band and let the
        // ambiguity guards above reject the result if it is meaningless.
        return bottomMost
    }

    /** Per-row luma signatures, sampled every few columns. */
    private fun lumaGrid(bmp: Bitmap, top: Int, rows: Int): Array<IntArray> {
        val w = bmp.width
        val step = w / COLS
        val rowPixels = IntArray(w)
        return Array(rows) { r ->
            bmp.getPixels(rowPixels, 0, w, 0, top + r, w, 1)
            IntArray(COLS) { c ->
                val p = rowPixels[min(c * step, w - 1)]
                // Integer luma: 0.299R + 0.587G + 0.114B, scaled by 256.
                (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 151 + (p and 0xFF) * 28) shr 8
            }
        }
    }

    companion object {
        private const val TAG = "ScrollStitcher"

        /** Frames are downscaled to this width before matching — cheaper, and plenty for a screenshot. */
        private const val MAX_WIDTH = 1080

        /** Height of the band matched between frames, in scaled pixels. */
        private const val TEMPLATE_H = 120

        /** Rows nearest the bottom edge are skipped: they often hold a partially drawn item. */
        private const val BOTTOM_MARGIN = 16

        /** Luma samples per row. */
        private const val COLS = 160

        /** Compare every Nth row — 3x fewer comparisons, no measurable accuracy loss. */
        private const val ROW_STEP = 3

        /** How far below its old position the band may still be found (overscroll slack). */
        private const val SEARCH_SLACK = 32

        /** Mean per-sample luma difference above which a match is not trusted. */
        private const val MATCH_THRESHOLD = 6L

        /** The winner must beat non-adjacent alternatives by at least this. */
        private const val UNIQUENESS_MARGIN = 3L

        /** How far the real movement may differ from the requested gesture distance. */
        private const val EXPECTED_SCROLL_TOLERANCE = 120

        /** Matches within this many pixels of the winner count as the same match. */
        private const val ADJACENCY_PX = 16

        /** Below this, treat the movement as noise rather than a scroll. */
        private const val MIN_SCROLL = 8

        /** How many bands to try before giving up on a frame. */
        private const val MAX_BANDS = 8

        /** Per-sample luma difference under which two rows count as identical. */
        private const val PINNED_ROW_TOLERANCE = 2

        /** A run at least this tall at the bottom is treated as a pinned bar, not noise. */
        private const val MIN_PINNED_ROWS = 40

        private const val MIN_TEMPLATE_ACTIVITY = 4L

        /** Safety cap on the stitched image. */
        private const val MAX_HEIGHT = 16000
    }
}
