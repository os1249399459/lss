// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * Burns a "TRUNCATED AT N SCREENS" bar into the pixels of a truncated result.
 *
 * Deliberately not a toast, a log line or UI state: the marker has to survive
 * being saved, shared and re-openened, so it is part of the image. White bar,
 * black 5x7 bitmap text, black frame — no font resources, no Android types.
 */
object TruncationMarker {

    const val HEIGHT = 96

    class Bar(val rows: Int, val width: Int, val data: ByteArray)

    fun paint(width: Int, contentRows: Int, text: String): Bar {
        val data = ByteArray(width * HEIGHT) { 0xFF.toByte() }

        // 5x7 glyphs, one byte per column. Enough for A-Z, 0-9 and a space.
        val glyphs = HashMap<Char, IntArray>()
        // `cols` is already an IntArray (vararg), so it is stored as-is.
        fun g(c: Char, vararg cols: Int) { glyphs[c] = cols }
        g('A', 0x7E, 0x11, 0x11, 0x11, 0x7E); g('B', 0x7F, 0x49, 0x49, 0x49, 0x36)
        g('C', 0x3E, 0x41, 0x41, 0x41, 0x22); g('D', 0x7F, 0x41, 0x41, 0x22, 0x1C)
        g('E', 0x7F, 0x49, 0x49, 0x49, 0x41); g('F', 0x7F, 0x09, 0x09, 0x09, 0x01)
        g('G', 0x3E, 0x41, 0x49, 0x49, 0x7A); g('H', 0x7F, 0x08, 0x08, 0x08, 0x7F)
        g('I', 0x00, 0x41, 0x7F, 0x41, 0x00); g('J', 0x20, 0x40, 0x41, 0x3F, 0x01)
        g('K', 0x7F, 0x08, 0x14, 0x22, 0x41); g('L', 0x7F, 0x40, 0x40, 0x40, 0x40)
        g('M', 0x7F, 0x02, 0x0C, 0x02, 0x7F); g('N', 0x7F, 0x04, 0x08, 0x10, 0x7F)
        g('O', 0x3E, 0x41, 0x41, 0x41, 0x3E); g('P', 0x7F, 0x09, 0x09, 0x09, 0x06)
        g('Q', 0x3E, 0x41, 0x51, 0x21, 0x5E); g('R', 0x7F, 0x09, 0x19, 0x29, 0x46)
        g('S', 0x46, 0x49, 0x49, 0x49, 0x31); g('T', 0x01, 0x01, 0x7F, 0x01, 0x01)
        g('U', 0x3F, 0x40, 0x40, 0x40, 0x3F); g('V', 0x1F, 0x20, 0x40, 0x20, 0x1F)
        g('W', 0x3F, 0x40, 0x38, 0x40, 0x3F); g('X', 0x63, 0x14, 0x08, 0x14, 0x63)
        g('Y', 0x07, 0x08, 0x70, 0x08, 0x07); g('Z', 0x61, 0x51, 0x49, 0x45, 0x43)
        g('0', 0x3E, 0x51, 0x49, 0x45, 0x3E); g('1', 0x00, 0x42, 0x7F, 0x40, 0x00)
        g('2', 0x42, 0x61, 0x51, 0x49, 0x46); g('3', 0x21, 0x41, 0x45, 0x4B, 0x31)
        g('4', 0x18, 0x14, 0x12, 0x7F, 0x10); g('5', 0x27, 0x45, 0x45, 0x45, 0x39)
        g('6', 0x3C, 0x4A, 0x49, 0x49, 0x30); g('7', 0x01, 0x71, 0x09, 0x05, 0x03)
        g('8', 0x36, 0x49, 0x49, 0x49, 0x36); g('9', 0x06, 0x49, 0x49, 0x29, 0x1E)
        g(' ', 0x00, 0x00, 0x00, 0x00, 0x00)

        // Scale text to fill most of the bar width, then centre it.
        var scale = 10
        while (scale > 1) {
            val textW = text.length * 6 * scale - scale
            if (textW <= width * 0.9) break
            scale--
        }
        val textW = text.length * 6 * scale - scale
        val x0 = (width - textW) / 2
        val y0 = (HEIGHT - 7 * scale) / 2

        for ((idx, c) in text.withIndex()) {
            val cols = glyphs[c] ?: glyphs[' ']!!
            for ((cx, bits) in cols.withIndex()) {
                for (row in 0 until 7) {
                    if ((bits shr row) and 1 == 0) continue
                    val px = x0 + idx * 6 * scale + cx * scale
                    val py = y0 + row * scale
                    for (dy in 0 until scale) {
                        val off = (py + dy) * width
                        for (dx in 0 until scale) {
                            val x = px + dx
                            if (x in 0 until width) data[off + x] = 0
                        }
                    }
                }
            }
        }
        // A black rule along the top edge separates the bar from page content, so
        // it cannot be mistaken for the page's own background.
        for (y in 0 until 3) {
            val off = y * width
            for (x in 0 until width) data[off + x] = 0
        }
        return Bar(HEIGHT, width, data)
    }
}
