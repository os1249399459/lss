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

object ChromeDetector {

    /** Rows shorter than this are noise, not a bar. */
    private const val MIN_BAR_ROWS = 40

    fun detect(frames: List<Frame>, cfg: CoreConfig = CoreConfig()): Chrome {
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
            tops.add(top)
            bottoms.add(bottom)
        }
        if (tops.isEmpty()) return Chrome.NONE
        // Largest chrome across the pairs, so no frame leaks a strip that only
        // one pair happened to expose.
        val top = if (tops.max() >= MIN_BAR_ROWS) tops.max() else 0
        val bottom = if (bottoms.max() >= MIN_BAR_ROWS) bottoms.max() else 0
        return Chrome(
            top = top,
            bottom = bottom,
            evidence = mapOf("runs_top" to tops, "runs_bottom" to bottoms),
        )
    }
}
