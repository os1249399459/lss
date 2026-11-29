// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * The measurable signals the matcher compares between two frames.
 *
 * Split out of [OverlapMatcher] because these are pure functions of a frame: they
 * carry no thresholds, make no decisions, and can be tested on their own. The
 * matcher's job is to turn these numbers into an accept/reject, and keeping that
 * separate is what makes the thresholds reviewable.
 */
internal object MatchSignals {

    /** Per-row mean luma, sampled every 4th column. Used by the 2D MAE path. */
    fun rowMeans(f: Frame): DoubleArray {
        val out = DoubleArray(f.height)
        for (y in 0 until f.height) {
            val base = y * f.width
            var sum = 0L
            var n = 0L
            var x = 0
            while (x < f.width) {
                sum += (f.data[base + x].toInt() and 0xFF)
                n++
                x += 4
            }
            out[y] = if (n == 0L) 0.0 else sum.toDouble() / n
        }
        return out
    }

    /**
     * Per-row HORIZONTAL VARIANCE over the central band, normalised to unit mean.
     *
     * Variance, not brightness: a nested screenshot (a quoted post, a chat capture)
     * is re-rendered at a slightly different scale, so pixels no longer match but
     * "this row is busy / this row is empty" survives. The margins are dropped
     * because they hold the app's own chrome, identical on every screen, which
     * dilutes the profile without ever helping the alignment.
     *
     * Normalisation matters: two renders of the same content differ in variance
     * SCALE (measured 1445 vs 1162), and an unnormalised MAD then prefers whichever
     * shift happens to have a closer overall scale.
     */
    fun rowVarianceProfile(f: Frame, centerMargin: Double): DoubleArray? {
        val left = (f.width * centerMargin).toInt()
        val right = (f.width * (1.0 - centerMargin)).toInt()
        if (right - left < 8) return null
        val count = right - left
        val samples = ((count + 1) / 2).coerceAtLeast(1)
        val raw = DoubleArray(f.height)
        for (y in 0 until f.height) {
            val base = y * f.width
            var sum = 0L
            var sumSq = 0L
            var x = left
            while (x < right) {
                val v = f.data[base + x].toInt() and 0xFF
                sum += v
                sumSq += v.toLong() * v
                x += 2
            }
            val mean = sum.toDouble() / samples
            val variance = sumSq.toDouble() / samples - mean * mean
            raw[y] = if (variance > 0) variance else 0.0
        }
        return normaliseToUnitMean(raw)
    }

    /** Scales a profile so its mean is 1.0, leaving its shape untouched. */
    fun normaliseToUnitMean(p: DoubleArray): DoubleArray {
        var sum = 0.0
        for (v in p) sum += v
        val mean = if (p.isEmpty()) 0.0 else sum / p.size
        if (mean < 1e-9) return p
        return DoubleArray(p.size) { p[it] / mean }
    }

    /** Standard deviation of a unit-mean profile: how much structure it carries. */
    fun profileStd(p: DoubleArray): Double {
        if (p.size < 2) return 0.0
        var sum = 0.0
        for (v in p) sum += v
        val mean = sum / p.size
        var acc = 0.0
        for (v in p) {
            val d = v - mean
            acc += d * d
        }
        return Math.sqrt(acc / p.size)
    }

    /**
     * Mean absolute difference of two profiles over a candidate shift.
     *
     * `a` is the EARLIER frame: its row `shift+i` must line up with `b` row `i`.
     */
    fun profileMad(a: DoubleArray, b: DoubleArray, shift: Int, rows: Int): Double {
        if (rows <= 0) return Double.POSITIVE_INFINITY
        var sum = 0.0
        for (i in 0 until rows) sum += Math.abs(a[shift + i] - b[i])
        return sum / rows
    }

    /**
     * Mean luma difference between `a` starting at [aTop] and `b` at [bTop].
     *
     * [subsample] 1 compares every pixel, 2 skips every other one. The coarse pass
     * needs the cheaper variant; the full-resolution refinement needs the exact one.
     */
    fun mae(
        a: Frame,
        aTop: Int,
        b: Frame,
        bTop: Int,
        rows: Int,
        subsample: Int,
    ): Double {
        if (rows <= 0) return Double.POSITIVE_INFINITY
        var sum = 0L
        var n = 0L
        var y = 0
        while (y < rows) {
            val ra = (aTop + y) * a.width
            val rb = (bTop + y) * b.width
            var x = 0
            while (x < a.width) {
                sum += Math.abs(
                    (a.data[ra + x].toInt() and 0xFF) - (b.data[rb + x].toInt() and 0xFF)
                )
                n++
                x += subsample
            }
            y += subsample
        }
        return if (n == 0L) Double.POSITIVE_INFINITY else sum.toDouble() / n
    }

    /**
     * Box-average downsample. Averaging, not sampling: video frames and
     * anti-aliased text carry dither that a point sample turns into noise in the
     * MAE landscape, which is what made the earlier matcher unusable.
     */
    fun downsample(f: Frame, k: Int): Frame {
        val hh = f.height / k
        val ww = f.width / k
        if (hh < 4 || ww < 4) return f
        val out = ByteArray(ww * hh)
        for (y in 0 until hh) {
            for (x in 0 until ww) {
                var sum = 0
                for (dy in 0 until k) {
                    val off = (y * k + dy) * f.width + x * k
                    for (dx in 0 until k) sum += f.data[off + dx].toInt() and 0xFF
                }
                out[y * ww + x] = (sum / (k * k)).toByte()
            }
        }
        return Frame(ww, hh, out)
    }

    /**
     * Pearson correlation between the row means of two overlapping regions.
     *
     * Used to corroborate a 1D alignment against actual brightness: two unrelated
     * pages of similar average brightness have a low MAE but no correlation, so this
     * is what distinguishes a real overlap from a coincidental one.
     */
    fun rowMeanCorrelation(a: Frame, aTop: Int, b: Frame, rows: Int): Double {
        if (rows < 8) return 0.0
        val n = minOf(rows, a.height - aTop, b.height)
        if (n < 8) return 0.0
        var sa = 0.0
        var sb = 0.0
        val ra = DoubleArray(n)
        val rb = DoubleArray(n)
        for (i in 0 until n) {
            var x = 0
            var sumA = 0L
            var sumB = 0L
            var cnt = 0L
            val offA = (aTop + i) * a.width
            val offB = i * b.width
            while (x < a.width) {
                sumA += (a.data[offA + x].toInt() and 0xFF)
                sumB += (b.data[offB + x].toInt() and 0xFF)
                cnt++
                x += 8
            }
            ra[i] = sumA.toDouble() / cnt
            rb[i] = sumB.toDouble() / cnt
            sa += ra[i]
            sb += rb[i]
        }
        val ma = sa / n
        val mb = sb / n
        var num = 0.0
        var da = 0.0
        var db = 0.0
        for (i in 0 until n) {
            val x = ra[i] - ma
            val y = rb[i] - mb
            num += x * y
            da += x * x
            db += y * y
        }
        val den = Math.sqrt(da * db)
        return if (den < 1e-9) 0.0 else num / den
    }

    /** Mean |dLuma/dx|: refuses to match blank or near-blank screens. */
    fun edgeEnergy(f: Frame): Double {
        if (f.width < 4) return 0.0
        var sum = 0L
        var n = 0L
        var y = 0
        while (y < f.height) {
            val off = y * f.width
            for (x in 0 until f.width - 1) {
                sum += Math.abs(
                    (f.data[off + x].toInt() and 0xFF) - (f.data[off + x + 1].toInt() and 0xFF)
                )
                n++
            }
            y += 4
        }
        return if (n == 0L) 0.0 else sum.toDouble() / n
    }
}
