// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * Rows of pinned chrome at the top and bottom of a session.
 *
 * Pinned chrome (a nav bar, a reply box) is identical at the SAME row index in
 * consecutive frames: it does not move, so searching with the scroll shift
 * applied finds nothing. The threshold is relative to the pair's median row
 * difference — a real footer has a blurred backdrop and a counter that ticks, so
 * "identical" rows there differ by 1-3 luma levels while content rows differ by
 * 20-40. An absolute cut at 3 missed the reply box completely, which is exactly
 * how the same footer ended up copied into every seam.
 */
data class Chrome(
    val top: Int,
    val bottom: Int,
    val evidence: Map<String, Any> = emptyMap(),
) {
    companion object {
        val NONE = Chrome(0, 0)
    }
}

/**
 * Marks APIs whose accuracy depends on pixel heuristics that are known to be
 * insufficient for dynamic UI, and therefore require semantic information.
 *
 * `ChromeDetector.detectPerFrame` is the only user. It measures the X nav bar,
 * which hides on scroll, so its height genuinely varies per frame -- but the
 * pixel heuristic cannot always separate a bar's flat opening rows from a
 * paragraph's blank gap. Measured case: 12 blank rows above the reply box were
 * absorbed into the bar (92 rows reported where the bar was 80).
 *
 * Treat results from an opt-in API as a best effort. The correct fix is semantic
 * UI data (an AccessibilityService node tree), not another threshold.
 */
@RequiresOptIn(
    message = "Pixel-based per-frame chrome detection is best-effort; a paragraph " +
        "blank and a bar's flat opening are not separable without semantic UI data.",
    level = RequiresOptIn.Level.WARNING,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS)
annotation class ExperimentalChromeDetection

object ChromeDetector {

    /** Rows shorter than this are noise, not a bar. */
    private const val MIN_BAR_ROWS = 40

    /**
     * Confirms that a candidate run is a real bar rather than a quiet stretch of
     * content, by checking the quiet is spread through the run and not confined
     * to one end.
     *
     * One flat gap row at the boundary of a reply box is normal and harmless
     * (excluding it costs nothing). A run whose rows are MOSTLY loud is content,
     * and excluding it would cut real text out of the page.
     */
    private fun confirmRun(diff: DoubleArray, run: Int, thr: Double, fromTop: Boolean): Int {
        if (run < MIN_BAR_ROWS) return run
        var quiet = 0
        for (i in 0 until run) {
            val idx = if (fromTop) i else diff.size - 1 - i
            if (diff[idx] <= thr * 2) quiet++
        }
        // A genuine bar is quiet throughout; if most of the run is loud, it is
        // content that merely starts flat, so refuse the whole run.
        return if (quiet * 2 >= run) run else 0
    }

    /**
     * Measures chrome PER FRAME, because the X bottom bar is not constant.
     *
     * The global navigation bar hides while scrolling, so frame 1 may carry
     * reply-box + nav (e.g. 180 rows) while frame 2 carries only the reply box
     * (80 rows). A single session-wide consensus is therefore wrong by
     * construction: whatever value it picks over-crops the short frames or
     * under-crops the tall ones, and an under-crop duplicates the bar into a seam.
     *
     * This scores each frame independently against its OWN neighbours, so the
     * measurement is local and the result is one [Chrome] per input frame.
     *
     * A frame with no usable neighbour pair (the first and last, in a two-frame
     * session) inherits the nearest measured bottom: a pinned bar is static UI,
     * so it does not depend on the scroll position, and refusing to measure it
     * would leave the bar in the output.
     *
     * ## Known limitation (why this is [ExperimentalChromeDetection])
     *
     * A bar's flat opening rows and a paragraph's blank gap are pixel-identical.
     * Measured on the synthetic fixture: 12 blank rows directly above the reply
     * box were absorbed into the bar, so a 80-row bar reports 92. Adding dither to
     * the gap does not help -- the resulting edge energy (409) sits far below the
     * bar-interior threshold (3349) either way. Separating them needs semantic
     * information (which region is UI), not a better threshold.
     *
     * A simple pinned-only reply box is measured correctly; the error appears only
     * when a blank gap happens to sit flush against the bar.
     *
     * ## Not wired to production
     *
     * The edge-density measurement was developed against a synthetic fixture that
     * is light-background with high-contrast glyphs. Real X in dark mode is the
     * opposite: the bottom bar is near-black with low-contrast icons, so its edge
     * energy is far weaker than the fixture's and the bar goes undetected. Verified
     * on a physical device against a real post: the nav bar AND the reply box both
     * survived into the stitched output.
     *
     * `PostSession` therefore uses the consensus [detect], which keys on "rows
     * identical between frames" -- a dark bar satisfies that just as well as a
     * light one. Wiring this function in requires either semantic UI data (an
     * AccessibilityService node tree) or an edge threshold calibrated on real dark
     * captures.
     */
    @ExperimentalChromeDetection
    fun detectPerFrame(
        frames: List<Frame>,
        cfg: CoreConfig = CoreConfig(),
        declaredTop: Int = 0,
    ): List<Chrome> {
        if (frames.isEmpty()) return emptyList()
        val top = maxOf(declaredTop, 0)
        if (frames.size < 2) return frames.map { Chrome(top = top, bottom = 0) }

        val measured = IntArray(frames.size) { i ->
            val neighbour = when {
                i < frames.size - 1 -> frames[i + 1]
                else -> frames[i - 1]
            }
            measureBar(frames[i], neighbour, cfg)
        }

        // A frame whose own edge measured nothing inherits the nearest measured
        // bar: pinned UI height does not depend on scroll position.
        val filled = IntArray(frames.size) { i -> maxOf(measured[i], 0) }
        var lastKnown = filled.firstOrNull { it > 0 } ?: 0
        for (i in filled.indices) {
            if (filled[i] > 0) lastKnown = filled[i] else filled[i] = lastKnown
        }
        var nextKnown = filled.lastOrNull { it > 0 } ?: 0
        for (i in filled.indices.reversed()) {
            if (filled[i] > 0) nextKnown = filled[i] else filled[i] = nextKnown
        }

        return filled.map { b ->
            Chrome(
                top = top,
                bottom = if (b >= MIN_BAR_ROWS) b else 0,
                evidence = mapOf("per_frame_bottom" to b),
            )
        }
    }

    /**
     * The trailing UI bar height of ONE frame, or 0.
     *
     * A UI bar is a region that is (a) attached to the frame edge, (b) STATIC
     * between frames, and (c) STRUCTURED (icons, separator rules, small text).
     *
     * Two signals, because neither is sufficient:
     *
     *  - **Pinned-ness** (row difference vs the neighbour): the reply box is
     *    identical in both frames, so it reads as a zero-difference tail.
     *  - **Edge density** (sum of |px[x] - px[x+1]| per row): the X nav bar exists
     *    in only ONE frame because it hides on scroll, so pinned-ness cannot see
     *    it -- but its icons and separator rules carry real horizontal edge
     *    energy while a paragraph blank carries none.
     *
     * The bar's TOP is the highest STRUCTURED row inside the static run. Rows
     * above it are page paper that merely happens to precede the bar; including
     * them would delete content (measured: 136 rows cropped where the bar was 120).
     */
    private fun measureBar(target: Frame, neighbour: Frame, cfg: CoreConfig): Int {
        if (target.width <= 0 || target.height <= 0) return 0
        val h = target.height
        val limit = (h * cfg.chromeMaxFraction).toInt()

        val sameShape = target.width == neighbour.width &&
            target.height == neighbour.height
        val diff = if (sameShape) rowDiff(target, neighbour) else DoubleArray(h)
        val diffThr = if (sameShape) threshold(diff, cfg) else 0.0
        fun pinned(y: Int): Boolean = sameShape && diffThr > 0.0 && diff[y] < diffThr

        // Edge energy per row: how much luma changes ACROSS the frame.
        val edge = DoubleArray(h) { edgeDensity(target, it) }
        val nonZero = edge.filter { it > 0.0 }.sorted()
        if (nonZero.isEmpty()) return 0
        // Upper quartile of the structured population ≈ where text/UI detail lives.
        val textEdge = nonZero[(nonZero.size * 3) / 4]
        // A row carrying far less than text-level detail is bar interior: either
        // platen (exactly 0) or an isolated icon shoulder.
        val interiorThr = textEdge * BAR_INTERIOR_FRACTION

        // Grow upward from the edge while the row is static or bar-interior.
        var run = 0
        while (run < limit && (pinned(h - 1 - run) || edge[h - 1 - run] < interiorThr)) {
            run++
        }
        if (run < MIN_BAR_ROWS) return 0

        // The TOP of the bar is the highest row of its own FLAT OPENING: a bar may
        // begin with a couple of zero-edge separator rows (real chrome does), and
        // those belong to the bar. They are absorbed only when the run continues
        // into genuine structure below -- otherwise a pure blank tail would be
        // classed as a bar.
        val start = h - run
        var firstStructured = -1
        for (y in start until h) {
            if (edge[y] > 0.0) { firstStructured = y; break }
        }
        if (firstStructured < 0) return 0
        // Absorb the flat opening directly above that row, but never cross a row
        // that carries structure (that would be content).
        var barTop = firstStructured
        while (barTop - 1 >= start && edge[barTop - 1] == 0.0) barTop--
        val topStructured = barTop

        val height = h - topStructured
        if (height < MIN_BAR_ROWS) return 0
        // A bar must be STRUCTURED throughout, not one stray icon row followed by
        // flat paper: require at least a quarter of its rows to carry detail.
        val structuredRows = (topStructured until h).count { edge[it] > 0.0 }
        if (structuredRows * 4 < height) return 0
        return height
    }

    /** Mean absolute per-row difference between two same-shaped frames. */
    private fun rowDiff(a: Frame, b: Frame): DoubleArray {
        val diff = DoubleArray(a.height)
        for (y in 0 until a.height) {
            val off = y * a.width
            var sum = 0L
            for (x in 0 until a.width) {
                sum += Math.abs(
                    (a.data[off + x].toInt() and 0xFF) - (b.data[off + x].toInt() and 0xFF)
                )
            }
            diff[y] = sum.toDouble() / a.width
        }
        return diff
    }

    /** The relative pinned-row threshold: what "static" means for this pair. */
    private fun threshold(diff: DoubleArray, cfg: CoreConfig): Double {
        val sorted = diff.sortedArray()
        return sorted[sorted.size / 2] * cfg.pinnedRelativeThreshold
    }

    /** Sum of horizontal luma gradients in one row: its "edge energy". */
    private fun edgeDensity(f: Frame, y: Int): Double {
        val off = y * f.width
        var sum = 0.0
        for (x in 0 until f.width - 1) {
            sum += Math.abs(
                (f.data[off + x].toInt() and 0xFF) - (f.data[off + x + 1].toInt() and 0xFF)
            )
        }
        return sum
    }

    /**
     * A bar-interior row carries less than this fraction of the page's text edge.
     *
     * Measured on the synthetic fixture: nav-bar rows peak at 2386 while text rows
     * bottom out at 3934, so the two populations are cleanly separated. 0.6 of the
     * text quartile sits between them with margin on both sides. A much smaller
     * factor (0.06) rejected the icons outright and stopped the scan at the reply
     * box, which is why the nav bar went undetected.
     */
    private const val BAR_INTERIOR_FRACTION = 0.6

    /**
     * Measures the BOTTOM pinned bar (a reply box).
     *
     * Only the bottom is measured, because only the bottom is measurable: the
     * frame edge IS the bar edge there. The top bar is not inferred from pixels —
     * a top bar is not flat inside (header block, icons, status strip), the row
     * beneath it can legitimately be a blank line, and row coverage cannot
     * separate a bar (0.86) from dense text (0.90). On a device the top inset is
     * known exactly from the window insets, so callers pass it via [declaredTop]
     * instead of accepting a guess: a wrong top crop costs rows on every screen.
     */
    fun detect(
        frames: List<Frame>,
        cfg: CoreConfig = CoreConfig(),
        declaredTop: Int = 0,
    ): Chrome {
        if (frames.size < 2) return Chrome.NONE
        val tops = ArrayList<Int>()
        val bottoms = ArrayList<Int>()
        for (i in 1 until minOf(frames.size, 3)) {
            val a = frames[i - 1]
            val b = frames[i]
            if (a.width != b.width || a.height != b.height) continue
            val diff = DoubleArray(a.height)
            for (y in 0 until a.height) {
                val off = y * a.width
                var sum = 0L
                for (x in 0 until a.width) {
                    sum += Math.abs(
                        (a.data[off + x].toInt() and 0xFF) - (b.data[off + x].toInt() and 0xFF)
                    )
                }
                diff[y] = sum.toDouble() / a.width
            }
            val sorted = diff.sortedArray()
            val median = sorted[sorted.size / 2]
            val thr = median * cfg.pinnedRelativeThreshold
            val limit = (a.height * cfg.chromeMaxFraction).toInt()

            var top = 0
            while (top < limit && diff[top] < thr) top++
            var bottom = 0
            while (bottom < limit && diff[a.height - 1 - bottom] < thr) bottom++

            // Confirm the run covers most of its own rows: a stretch of quiet
            // CONTENT must not be excluded as chrome, or real text is cut.
            bottom = confirmRun(diff, bottom, thr, fromTop = false)
            bottoms.add(bottom)
        }
        if (bottoms.isEmpty()) return Chrome.NONE
        // MEDIAN run across the pairs.
        //
        // Chrome is constant for the session, so every pair should measure the
        // same height; the disagreements are noise from quiet CONTENT rows next
        // to the bar. Measured on a real capture the four pairs were
        // [242, 240, 242, 242] — min() would leave 2 rows of the reply box inside
        // the content (a duplicated sliver at every seam) and max() would cut 2
        // rows of real text on a screen whose bar measured long. The median is
        // both robust to one bad pair and unbiased, which neither extreme is.
        // LOWER median on purpose: with two pairs an upper median picks the
        // larger measurement, which is exactly the over-crop this is guarding
        // against. On the real four-pair capture [242,240,242,242] the lower
        // median is still 242, so the correct case is unaffected.
        // A ZERO here means "this pair could not see the bar", not "the bar is zero
        // rows". Folding the two together and taking a lower median made a session-wide
        // zero out of [169, 0]: measured on a real X capture, pair 1 saw the 169-row
        // navigation bar and pair 2 did not, so the bar was never cut and the 27-luma
        // difference it contributes pushed the seam into a false rejection.
        //
        // Detection is per-pair and the bar is constant for the session, so the
        // session value is the consensus of the pairs that SAW something.
        val seen = bottoms.filter { it > 0 }
        fun consensus(xs: List<Int>): Int = xs.sorted()[(xs.size - 1) / 2]
        val bottomRun = if (seen.isEmpty()) 0 else consensus(seen)
        val top = declaredTop.coerceAtLeast(0)
        val bottom = if (bottomRun >= MIN_BAR_ROWS) bottomRun else 0
        return Chrome(
            top = top,
            bottom = bottom,
            evidence = mapOf("runs_bottom" to bottoms),
        )
    }
}
