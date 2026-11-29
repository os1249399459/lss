// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * A grayscale frame in row-major order. Every length in this module is a row
 * count unless the name says otherwise.
 *
 * Grayscale, not ARGB: the matcher only ever compares luma, and one channel
 * keeps a 5-screen session at a few hundred MB instead of gigabytes on a phone.
 */
class Frame(
    val width: Int,
    val height: Int,
    val data: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "frame must be non-empty, got ${width}x$height" }
        require(data.size >= width * height) { "buffer ${data.size} < ${width * height}" }
    }

    fun at(x: Int, y: Int): Int = data[y * width + x].toInt() and 0xFF

    /** Row [y] as unsigned ints, for accumulation without per-pixel sign handling. */
    fun row(y: Int): IntArray {
        val off = y * width
        return IntArray(width) { data[off + it].toInt() and 0xFF }
    }

    companion object {
        /** Build from ARGB ints, the form `Bitmap.getPixels` hands back. */
        fun fromArgb(width: Int, height: Int, argb: IntArray): Frame {
            val out = ByteArray(width * height)
            for (i in 0 until width * height) {
                val c = argb[i]
                // BT.601, integer-only so JVM and ART agree bit for bit.
                val l = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 151 + (c and 0xFF) * 28) shr 8
                out[i] = l.toByte()
            }
            return Frame(width, height, out)
        }
    }

    /** Deep copy. Needed wherever a test must hold two objects with equal pixels. */
    fun copy(): Frame = Frame(width, height, data.copyOf())

    /** Crops to rows [top, height - bottom), sharing nothing. */
    fun crop(top: Int, bottom: Int): Frame {
        val t = top.coerceIn(0, height - 1)
        val b = (height - bottom).coerceIn(t + 1, height)
        val h = b - t
        val out = ByteArray(width * h)
        System.arraycopy(data, t * width, out, 0, out.size)
        return Frame(width, h, out)
    }
}
