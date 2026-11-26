package dev.longshot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Stitches successive screen frames into one tall image.
 *
 * The approach is a port of the validated offline reference in this repo
 * (tools/stitchsim/stitchcheck.py, and its Java twin lss-xposed/FrameStitcher):
 * compared frames are aligned by normalised cross-correlation of a per-row
 * gradient profile, then refined at full resolution and accepted only if
 * **all three** gates pass — correlation, pixel MAE, and a minimum overlap.
 *
 * Why not the previous per-row luma-template matcher: on real content it kept
 * rejecting frames, because a template band matches at many offsets in a
 * comment list (every repeat scores ~0), and a single-band search cannot tell
 * a true match from a repeat. Correlation over the *whole* remaining frame
 * plus a pixel-level MAE check does not have that failure mode, and the
 * reference numbers for it are measured, not guessed.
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

    /** Fully composed output image, grown as frames arrive. */
    private var canvas: Bitmap? = null
    private var canvasRows = 0

    /** Previous frame, already cropped to the content area; reference for matching. */
    private var prev: Bitmap? = null

    /** Output row just past everything written so far; where new content goes. */
    private var nextFree = 0

    /**
     * Height in content px of a bottom strip that does not scroll — a reply
     * box, input bar or pinned footer. Excluded from every frame so it is not
     * repeated once per screen.
     */
    private var pinnedBottomPx = 0

    /**
     * Height in content px of a region pinned to the *top* — an app bar or a
     * sticky header.
     *
     * This one breaks correlation, not just duplication: a fixed band is
     * identical in every frame, so it contributes a constant to both row
     * profiles and drags the normalised correlation towards every candidate
     * equally, which is what produced "no confident unique match" on every
     * frame. The validated reference masks it for the same reason.
     */
    private var pinnedTopPx = 0

    /** Whether a top-bar measurement was accepted; stops re-measuring every frame. */
    private var pinnedTopChecked = false

    /**
     * How far the injected gesture asked the content to move, in content px.
     *
     * Periodic content (comment lists, chat) produces near-identical
     * correlation peaks one period apart, and both pass the corr+MAE gates —
     * the documented failure where a 1690px scroll is read as 845px. The
     * gesture distance does not decide the geometry, but among peaks that are
     * statistically tied it picks the right one. Negative disables the hint.
     */
    var expectedScrollPx: Int = -1

    var frameCount = 0
        private set

    var stitchedHeight = 0
        private set

    val isFull: Boolean
        get() = stitchedHeight >= MAX_HEIGHT

    /**
     * Offers one captured frame. Returns true if it contributed new content.
     *
     * A false return means no reliable overlap: the content hit its bottom, the
     * view does not scroll, or the frame was unusable. The caller decides
     * whether to retry or stop.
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
            val contentBottom = scaled.height - bottomCrop
            val ch = contentBottom - topCrop
            if (ch < MIN_OVERLAP_PX) return false

            val content = crop(scaled, topCrop, ch)
            val last = prev
            if (last == null) {
                // Frame 1: keep the status bar so the top edge looks natural.
                pinnedBottomPx = 0
                pinnedTopPx = 0
                pinnedTopChecked = false
                val head = crop(scaled, 0, contentBottom)
                allocIfNeeded(contentBottom)
                compose(head, 0, 0)
                head.recycle()
                nextFree = contentBottom
                prev = content
                frameCount = 1
                stitchedHeight = contentBottom
                return true
            }

            // A bar pinned to the top is identical in both frames, so it adds a
            // constant to every correlation candidate and swamps the signal.
            // Measure it before aligning and leave it out of the comparison.
            //
            // Only attempt this once, and only from a frame pair that actually
            // moved: comparing two identical frames would mark the whole screen
            // as pinned (see detectPinnedTop).
            // Nothing moved between the two frames: the scroll gesture did not
            // take effect. Report it as a rejection so the caller can retry the
            // gesture, instead of accepting a 0px shift as a real frame.
            if (framesIdentical(last, content)) {
                Log.d(TAG, "frames identical — scroll did not move content")
                content.recycle()
                return false
            }

            if (pinnedTopPx == 0 && !pinnedTopChecked) {
                val probe = detectPinnedTop(last, content)
                if (probe > 0) {
                    pinnedTopPx = probe
                    pinnedTopChecked = true
                    Log.d(TAG, "pinned top bar: ${probe}px")
                }
            }

            val m = align(last, content, pinnedTopPx)
            if (!m.ok) {
                Log.d(TAG, "frame rejected: shift=${m.shift} ${m.reason}")
                content.recycle()
                return false
            }
            Log.d(TAG, "frame ${frameCount + 1}: shift=${m.shift} overlap=${m.overlap} ${m.reason}")

            // A pinned bar does not move, so it survives the shift and lands in
            // every strip. Detect it once by asking which bottom rows are still
            // identical after the alignment shift.
            if (pinnedBottomPx == 0) {
                pinnedBottomPx = detectPinnedBottom(last, content, m.shift)
                if (pinnedBottomPx > 0) {
                    Log.d(TAG, "pinned bottom bar: ${pinnedBottomPx}px")
                    trimPinnedFromOutput()
                }
            }

            // The frame scrolled up by `shift`, so the top `shift` rows of it
            // duplicate what is already in the output. Append only the rows
            // below that, starting exactly where the previous frame ended, and
            // stop before the pinned bottom bar.
            val useful = content.height - pinnedBottomPx
            val take = min(m.shift, useful - m.shift)
            if (take <= 0) {
                Log.d(TAG, "frame added nothing: shift=${m.shift} useful=$useful")
                content.recycle()
                return false
            }
            grow(nextFree + take)

            // Source row of `content` that continues the output: the frame
            // scrolled up by `shift`, so the row that used to be at the bottom
            // of the previous frame is at (useful - shift) here.
            val srcTop = useful - m.shift
            composeTail(content, nextFree, srcTop, take)
            nextFree += take
            last.recycle()
            prev = content
            frameCount++
            stitchedHeight = nextFree
            return true
        } finally {
            if (scaled !== frame) scaled.recycle()
        }
    }

    /** Concatenated result. Null if nothing was captured. */
    fun stitch(): Bitmap? {
        val c = canvas ?: return null
        val h = min(canvasRows, MAX_HEIGHT)
        if (h <= 0) return null
        return if (h == c.height) c else Bitmap.createBitmap(c, 0, 0, targetW, h)
    }

    fun recycle() {
        canvas?.recycle()
        canvas = null
        canvasRows = 0
        prev?.recycle()
        prev = null
    }

    // ---------------------------------------------------------------- output

    private fun allocIfNeeded(rows: Int) {
        if (canvas != null) return
        canvas = Bitmap.createBitmap(targetW, min(maxOf(rows, 1024), MAX_HEIGHT), Bitmap.Config.ARGB_8888)
        canvasRows = 0
    }

    private fun grow(rowsNeeded: Int) {
        val c = canvas ?: run { allocIfNeeded(rowsNeeded); return }
        if (rowsNeeded <= c.height) return
        val newH = min(maxOf(rowsNeeded, c.height * 2), MAX_HEIGHT)
        if (newH <= c.height) return
        val bigger = Bitmap.createBitmap(targetW, newH, Bitmap.Config.ARGB_8888)
        Canvas(bigger).drawBitmap(c, 0f, 0f, null)
        c.recycle()
        canvas = bigger
    }

    private fun compose(src: Bitmap, dstTop: Int, rows: Int) {
        val c = canvas ?: return
        Canvas(c).drawBitmap(src, 0f, dstTop.toFloat(), null)
        canvasRows = maxOf(canvasRows, dstTop + rows)
    }

    /**
     * Appends [take] rows of [src], starting at source row [srcTop], to output
     * row [dstTop].
     *
     * The clip keeps the pinned bottom bar out of the output: rows past
     * `srcTop + take` are never drawn.
     */
    private fun composeTail(src: Bitmap, dstTop: Int, srcTop: Int, take: Int) {
        val c = canvas ?: return
        if (take <= 0) return
        val canvas = Canvas(c)
        canvas.save()
        canvas.clipRect(0, dstTop, targetW, dstTop + take)
        canvas.drawBitmap(src, 0f, (dstTop - srcTop).toFloat(), null)
        canvas.restore()
        canvasRows = maxOf(canvasRows, dstTop + take)
    }

    /**
     * Cheap check that two frames are the same picture. Used to distinguish
     * "the scroll did nothing" from "the frames overlap by a known amount".
     */
    private fun framesIdentical(a: Bitmap, b: Bitmap): Boolean {
        if (a.width != b.width || a.height != b.height) return false
        val w = a.width
        val pa = IntArray(w * a.height).also { a.getPixels(it, 0, w, 0, 0, w, a.height) }
        val pb = IntArray(w * b.height).also { b.getPixels(it, 0, w, 0, 0, w, b.height) }
        var diff = 0L
        var n = 0L
        var y = 0
        while (y < a.height) {
            val base = y * w
            var x = 0
            while (x < w) {
                diff += abs(luma(pa[base + x]) - luma(pb[base + x]))
                n++
                x += 4
            }
            y += 4
        }
        return n > 0 && diff.toDouble() / n < IDENTICAL_FRAME_MAE
    }

    /**
     * Height of a region pinned to the top: rows that are identical in both
     * frames starting at row 0. An app bar or sticky header sits there.
     *
     * Guarded against the case that produced `pinned top bar: 2151px`: if the
     * scroll had not started yet, both frames are identical, every row matches,
     * and the "pinned bar" swallows the whole screen — after which align() has
     * nothing left to compare and rejects every frame as too small. A pinned
     * band is therefore only accepted when it is a plausible fraction of the
     * frame, and never cached when it is not.
     */
    private fun detectPinnedTop(a: Bitmap, b: Bitmap): Int {
        val w = a.width
        val pa = IntArray(w * a.height).also { a.getPixels(it, 0, w, 0, 0, w, a.height) }
        val pb = IntArray(w * b.height).also { b.getPixels(it, 0, w, 0, 0, w, b.height) }
        val limit = min(a.height, b.height)
        var same = 0
        var y = 0
        while (y < limit) {
            val ia = y * w
            val ib = y * w
            var diff = 0
            for (x in 0 until w) diff += abs(luma(pa[ia + x]) - luma(pb[ib + x]))
            if (diff / w > PINNED_ROW_TOLERANCE) break
            same++
            y++
        }
        val cap = (limit * MAX_PINNED_TOP_FRACTION).toInt()
        return if (same >= MIN_PINNED_ROWS && same <= cap) same else 0
    }
    /**
     * The first frame was written before the pinned bar was known. Rebuild the
     * output without its bottom [pinnedBottomPx] rows.
     */
    /**
     * The first frame was written before the pinned bar was known, and it
     * included that bar at its bottom. Shorten the written region by the bar's
     * height and pull [nextFree] back so the next frame is appended to real
     * content rather than below the removed bar.
     *
     * No pixels need clearing: [stitch] only exports up to the written length,
     * so the stale rows at the tail are never read.
     */
    private fun trimPinnedFromOutput() {
        if (pinnedBottomPx <= 0) return
        val keep = nextFree - pinnedBottomPx
        if (keep <= 0) return
        nextFree = keep
        canvasRows = min(canvasRows, keep)
        stitchedHeight = keep
    }

    private fun crop(src: Bitmap, top: Int, height: Int): Bitmap {
        val out = Bitmap.createBitmap(targetW, height, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(src, 0f, -top.toFloat(), null)
        return out
    }

    // --------------------------------------------------------------- matching

    private class Match(
        val ok: Boolean,
        val shift: Int,
        val overlap: Int,
        val corr: Double,
        val mae: Double,
        val reason: String
    )

    /**
     * Align [next] against [prev].
     *
     * Both are content-area crops. next[0] corresponds to the row that was
     * [shift] rows below prev[0] — i.e. the page scrolled up by `shift`.
     */
    private fun align(a: Bitmap, b: Bitmap, skipTop: Int): Match {
        if (a.width != b.width) return Match(false, 0, 0, 0.0, 0.0, "width mismatch")
        val w = a.width
        val pa = IntArray(w * a.height).also { a.getPixels(it, 0, w, 0, 0, w, a.height) }
        val pb = IntArray(w * b.height).also { b.getPixels(it, 0, w, 0, 0, w, b.height) }

        val ra = rowProfile(pa, w, a.height, skipTop, DOWNSCALE)
            ?: return Match(false, 0, 0, 0.0, 0.0, "too small")
        val rb = rowProfile(pb, w, b.height, skipTop, DOWNSCALE)
            ?: return Match(false, 0, 0, 0.0, 0.0, "too small")

        val minOverlapDs = maxOf(4, MIN_OVERLAP_PX / DOWNSCALE)
        val rows = min(ra.size, rb.size)
        if (rows <= minOverlapDs + 1) return Match(false, 0, 0, 0.0, 0.0, "too small")

        // Coarse search at 1/DOWNSCALE resolution over the whole remaining frame.
        // Keep every strong peak, not just the tallest: on repetitive content
        // repeats one period apart score almost the same.
        //
        // The search range is bounded by the gesture that produced it. The
        // swipe is the only thing moving content, so the true shift cannot much
        // exceed what was asked, and it is often less (list resistance, or the
        // end of the list eating the drag). Bounding the range removes the
        // whole class of "matched an alias two screens away" errors that
        // periodic content invites.
        val hinted = expectedScrollPx
        val loDs: Int
        val hiDs: Int
        if (hinted > 0) {
            loDs = maxOf(1, (hinted * MIN_SCROLL_FRACTION / DOWNSCALE).toInt())
            hiDs = minOf(rows - minOverlapDs - 1, (hinted * MAX_SCROLL_FACTOR / DOWNSCALE).toInt())
        } else {
            loDs = 1
            hiDs = rows - minOverlapDs - 1
        }
        if (hiDs <= loDs) return Match(false, 0, 0, 0.0, 0.0, "no candidate shift in range")

        val peaks = ArrayList<DoubleArray>() // [corr, shiftDs]
        for (s in loDs..hiDs) {
            val c = ncc(ra, s, rb, 0, rows - s)
            peaks.add(doubleArrayOf(c, s.toDouble()))
        }
        if (peaks.isEmpty()) return Match(false, 0, 0, 0.0, 0.0, "no candidate shift")
        peaks.sortByDescending { it[0] }
        val bestCorr = peaks[0][0]

        // Candidates that are statistically tied with the winner, then broken by
        // the requested gesture distance. Without this the stitcher can lock on
        // a half-period shift.
        val tied = peaks.filter { it[0] >= bestCorr - PEAK_TIE_MARGIN }
        val chosen = if (hinted > 0 && tied.size > 1) {
            tied.minBy { abs(it[1] * DOWNSCALE - hinted) }
        } else {
            tied.first()
        }
        val bestShift = chosen[1].toInt()

        // Full-resolution refinement around the coarse estimate.
        val centre = bestShift * DOWNSCALE
        var bestShiftPx = centre
        var bestMae = Double.MAX_VALUE
        var bestLen = 0
        val lo = maxOf(1, centre - DOWNSCALE * 2)
        val hi = centre + DOWNSCALE * 2
        for (s in lo..hi) {
            val srcTop = skipTop + s
            val n = min(a.height - srcTop, b.height - skipTop)
            if (n < MIN_OVERLAP_PX) continue
            var diff = 0L
            var samples = 0L
            var y = 0
            while (y < n) {
                val ia = (srcTop + y) * w
                val ib = (skipTop + y) * w
                var x = 0
                while (x < w) {
                    diff += abs(luma(pa[ia + x]) - luma(pb[ib + x]))
                    samples++
                    x += 2
                }
                y += 2
            }
            val mae = if (samples == 0L) Double.MAX_VALUE else diff.toDouble() / samples
            if (mae < bestMae) {
                bestMae = mae
                bestShiftPx = s
                bestLen = n
            }
        }

        val ok = bestCorr >= MIN_CORR && bestMae <= MAX_MAE && bestLen >= MIN_OVERLAP_PX
        val reason = when {
            bestCorr < MIN_CORR -> "corr %.3f < %.2f".format(bestCorr, MIN_CORR)
            bestMae > MAX_MAE -> "mae %.2f > %.2f".format(bestMae, MAX_MAE)
            bestLen < MIN_OVERLAP_PX -> "overlap $bestLen < $MIN_OVERLAP_PX"
            else -> "accepted corr=%.3f mae=%.2f".format(bestCorr, bestMae)
        }
        return Match(ok, bestShiftPx, bestLen, bestCorr, bestMae, reason)
    }

    /**
     * Per-row gradient energy: mean |dLuma/dx| across the row, sampled every
     * [scale] px. Gradient energy survives large flat fills; a plain row mean
     * would match two frames on background colour alone.
     */
    private fun rowProfile(px: IntArray, w: Int, h: Int, skipTop: Int, scale: Int): DoubleArray? {
        val rows = (h - skipTop) / scale
        val cols = w / scale
        if (rows < 2 || cols < 2) return null
        val prof = DoubleArray(rows)
        for (ry in 0 until rows) {
            val base = (skipTop + ry * scale) * w
            var sum = 0
            for (cx in 0 until cols - 1) {
                val x = cx * scale
                sum += abs(luma(px[base + x]) - luma(px[base + x + scale]))
            }
            prof[ry] = sum.toDouble() / (cols - 1)
        }
        return prof
    }

    private fun ncc(x: DoubleArray, xo: Int, y: DoubleArray, yo: Int, len: Int): Double {
        var sx = 0.0
        var sy = 0.0
        for (i in 0 until len) {
            sx += x[xo + i]
            sy += y[yo + i]
        }
        val mx = sx / len
        val my = sy / len
        var num = 0.0
        var dx = 0.0
        var dy = 0.0
        for (i in 0 until len) {
            val a = x[xo + i] - mx
            val b = y[yo + i] - my
            num += a * b
            dx += a * a
            dy += b * b
        }
        val den = sqrt(dx * dy)
        return if (den < 1e-9) 0.0 else num / den
    }

    private fun luma(argb: Int): Int =
        (((argb shr 16) and 0xFF) * 77 + ((argb shr 8) and 0xFF) * 151 + (argb and 0xFF) * 28) shr 8

    /**
     * Height of a region pinned to the bottom, in content px.
     *
     * A pinned bar does not move, so it is identical at the SAME row index in
     * both frames — not shifted. Comparing with the scroll shift applied finds
     * nothing and was why the reply box kept being duplicated once per frame.
     *
     * The scan starts above the aligned overlap: everything below the shift
     * amount is new content, and only the region that stays put can coincide.
     */
    private fun detectPinnedBottom(a: Bitmap, b: Bitmap, shift: Int): Int {
        if (shift <= 0) return 0
        val w = a.width
        val pa = IntArray(w * a.height).also { a.getPixels(it, 0, w, 0, 0, w, a.height) }
        val pb = IntArray(w * b.height).also { b.getPixels(it, 0, w, 0, 0, w, b.height) }
        val limit = min(a.height, b.height)
        var same = 0
        var y = limit - 1
        while (y >= 0) {
            val row = y * w
            var diff = 0
            for (x in 0 until w) diff += abs(luma(pa[row + x]) - luma(pb[row + x]))
            if (diff / w > PINNED_ROW_TOLERANCE) break
            same++
            y--
        }
        val cap = (limit * MAX_PINNED_TOP_FRACTION).toInt()
        return if (same >= MIN_PINNED_ROWS && same <= cap) same else 0
    }

    companion object {
        private const val TAG = "ScrollStitcher"

        /** Frames wider than this are downscaled before matching. */
        private const val MAX_WIDTH = 1080

        /** Same acceptance thresholds as tools/stitchsim/stitchcheck.py. */
        private const val MIN_CORR = 0.85
        private const val MAX_MAE = 6.0
        private const val MIN_OVERLAP_PX = 200

        /** Correlation search resolution; 4 matches the validated reference. */
        private const val DOWNSCALE = 4

        /** Correlation peaks within this of the winner are treated as tied. */
        private const val PEAK_TIE_MARGIN = 0.02

        /**
         * Search bounds for the real shift, as a fraction of the requested
         * gesture distance. Below: a list can resist the drag or the end can
         * eat part of it. Above: momentum never adds much, since the gesture
         * ends with a hold that cancels the fling.
         */
        private const val MIN_SCROLL_FRACTION = 0.35
        private const val MAX_SCROLL_FACTOR = 1.6

        /** Per-pixel luma difference under which two rows count as identical. */
        private const val PINNED_ROW_TOLERANCE = 3

        /** A run at least this tall at the bottom is a pinned bar, not noise. */
        private const val MIN_PINNED_ROWS = 80

        /**
         * A "pinned" band larger than this fraction of the frame is not a bar:
         * the two frames were identical, so the detector matched everything.
         */
        private const val MAX_PINNED_TOP_FRACTION = 0.45f

        /** Mean luma difference under which two frames count as the same picture. */
        private const val IDENTICAL_FRAME_MAE = 1.5

        /** Safety cap on the stitched image. */
        private const val MAX_HEIGHT = 16000
    }
}
