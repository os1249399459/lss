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

    var frameCount = 0
        private set

    var stitchedHeight = 0
        private set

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
                frameCount = 1
                return true
            }

            val ph = prev.size

            // A band cut blindly from the very bottom can land on a solid
            // background, which matches everywhere and yields a garbage
            // offset. Pick the lowest band that actually has some texture.
            val templateStart = chooseTemplateStart(prev)
            if (templateStart < 0) return false

            // Content moves up when scrolling down, so the band can only be at
            // or above its previous position. A little slack absorbs overscroll.
            val searchMax = min(templateStart + SEARCH_SLACK, ch - TEMPLATE_H)
            var bestRow = -1
            var bestDiff = Long.MAX_VALUE
            val diffs = LongArray(searchMax + 1)

            for (r in 0..searchMax) {
                var diff = 0L
                var rows = 0
                var y = 0
                while (y < TEMPLATE_H) {
                    val a = prev[templateStart + y]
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

            if (bestRow < 0 || bestDiff > MATCH_THRESHOLD) {
                Log.d(TAG, "rejected: no confident match (bestDiff=$bestDiff)")
                return false
            }

            // The band still matches its own old position => nothing moved.
            if (templateStart <= searchMax && diffs[templateStart] <= bestDiff + STATIC_MARGIN) {
                Log.d(TAG, "rejected: screen is static")
                return false
            }

            // Repetitive content (chat bubbles, list rows) can match in many
            // places. Demand that the winner clearly beats every alternative
            // that is not adjacent to it.
            var secondBest = Long.MAX_VALUE
            for (r in 0..searchMax) {
                if (abs(r - bestRow) > ADJACENCY_PX && diffs[r] < secondBest) secondBest = diffs[r]
            }
            if (secondBest != Long.MAX_VALUE && secondBest - bestDiff < UNIQUENESS_MARGIN) {
                Log.d(TAG, "rejected: ambiguous match on repetitive content")
                return false
            }

            val scrolled = templateStart - bestRow
            if (scrolled < MIN_SCROLL) {
                Log.d(TAG, "rejected: scrolled only $scrolled px")
                return false
            }

            // Row in the new frame that corresponds to the previous frame's bottom.
            val newStart = bestRow + (ph - templateStart)
            if (newStart >= ch) return false

            val piece = crop(scaled, contentTop + newStart, ch - newStart)
            strips.add(piece)
            stitchedHeight += piece.height
            prevLuma = luma
            frameCount++
            return true
        } finally {
            if (scaled !== frame) scaled.recycle()
        }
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
    }

    private fun crop(src: Bitmap, top: Int, height: Int): Bitmap {
        val out = Bitmap.createBitmap(targetW, height, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(src, 0f, -top.toFloat(), null)
        return out
    }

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

        /** If the self-position is within this of the best, nothing moved. */
        private const val STATIC_MARGIN = 2L

        /** The winner must beat non-adjacent alternatives by at least this. */
        private const val UNIQUENESS_MARGIN = 3L

        /** Matches within this many pixels of the winner count as the same match. */
        private const val ADJACENCY_PX = 16

        /** Below this, treat the movement as noise rather than a scroll. */
        private const val MIN_SCROLL = 8

        private const val MIN_TEMPLATE_ACTIVITY = 4L

        /** Safety cap on the stitched image. */
        private const val MAX_HEIGHT = 16000
    }
}
