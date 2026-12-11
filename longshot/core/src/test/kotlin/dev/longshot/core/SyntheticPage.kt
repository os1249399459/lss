package dev.longshot.core

/**
 * Deterministic synthetic scroller, for tests that need frames without a device.
 *
 * Produces a tall "page" whose rows are reproducible from a seed, then renders a
 * window of it as a [Frame]. Text-like structure (horizontal luma runs) matters:
 * a page of uniform noise matches at no shift, and a page of flat colour matches
 * at every shift. Neither tests anything.
 */
class SyntheticPage(
    val width: Int = 240,
    val totalRows: Int = 12_000,
    seed: Long = 7L,
    /** Rows of pinned chrome rendered at the bottom of every frame. */
    val bottomChromeRows: Int = 0,
) {
    private val rows: IntArray

    init {
        val rnd = java.util.Random(seed)
        rows = IntArray(width * totalRows)
        var y = 0
        var lineHeight = 24
        var gap = 12
        while (y < totalRows) {
            // Line heights and gaps VARY. A fixed period would make the page
            // self-similar every ~36 rows, so several shifts would score almost
            // equally and "recover the exact shift" would be testing the fixture's
            // periodicity, not the matcher. Real text has no exact period.
            val isGap = y % (lineHeight + gap) >= lineHeight
            val runValues = IntArray(width)
            if (isGap) {
                java.util.Arrays.fill(runValues, 26)
            } else {
                var x = 0
                while (x < width) {
                    val runLen = 4 + rnd.nextInt(14)
                    val v = 40 + rnd.nextInt(190)
                    for (k in 0 until runLen) {
                        if (x + k < width) runValues[x + k] = v
                    }
                    x += runLen + 3
                }
            }
            System.arraycopy(runValues, 0, rows, y * width, width)
            y++
            if (y % (lineHeight + gap) == 0) {
                lineHeight = 20 + rnd.nextInt(11)      // 20..30
                gap = 8 + rnd.nextInt(11)              // 8..18
            }
        }
    }

    /** Luma at page row [y]; the page is unbounded below (returns a constant). */
    fun luma(x: Int, y: Int): Int =
        if (y in 0 until totalRows) rows[y * width + x] else 26

    /**
     * Renders the window starting at page row [offset] with height [screenRows].
     *
     * Bottom chrome is painted identically in every frame, exactly like a reply
     * box, so a test can verify it is not duplicated per screen.
     */
    /**
     * Renders the window starting at page row [offset] with height [screenRows].
     *
     * Bottom chrome is painted identically in every frame, exactly like a reply
     * box, so a test can verify it is not duplicated per screen.
     */
    fun frame(offset: Int, screenRows: Int): Frame {
        val data = ByteArray(width * screenRows)
        val contentRows = screenRows - bottomChromeRows
        for (y in 0 until screenRows) {
            for (x in 0 until width) {
                val v = if (y >= contentRows) chromeValue(x, y - contentRows) else luma(x, offset + y)
                data[y * width + x] = v.toByte()
            }
        }
        return Frame(width, screenRows, data)
    }

    /**
     * Content of the pinned bottom bar.
     *
     * Deliberately textured (a repeating gradient) rather than a flat fill: a
     * flat bar looks exactly like an inter-line gap in the page above it, so a
     * run-length detector cannot tell where the bar starts and the test would be
     * measuring the fixture's ambiguity rather than the detector. A real reply
     * box is textured too (icons, avatars, a blurred backdrop).
     */
    private fun chromeValue(x: Int, y: Int): Int {
        // Structure on EVERY row, including the first: real bar chrome has a top
        // separator rule, icons, a counter or a blurred backdrop, so an edge
        // detector sees energy throughout. A perfectly flat opening stretch is
        // pixel-indistinguishable from a paragraph blank, which leaves the bar
        // boundary unmeasurable (measured: 6 zero-edge rows at the top).
        //
        // This is the ONLY fixture realism fix that survived review. A per-frame
        // nav bar and anti-aliased glyph text were both attempted and removed: the
        // 180/80 case cannot be measured from pixels at all (see
        // ExperimentalChromeDetection), and rewriting the text generator changed
        // page layout enough to break unrelated match tests.
        // Amplitude stays BELOW text level on purpose. Bar detail is sparse (an
        // icon, a counter, a rule); text is dense. A bar whose every row out-edges
        // the body text poisons the detector's "text level" quartile and makes
        // content look flat by comparison (measured: a 120-row bar reported 225,
        // the whole scroll cap).
        return 84 + ((x * 5 + y * 3) % 9) * 5
    }
}
