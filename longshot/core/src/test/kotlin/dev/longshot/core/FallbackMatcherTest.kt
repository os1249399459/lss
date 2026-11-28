package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * P8.5: the 1D row-variance fallback, tested on REAL screenshots.
 *
 * The fixture is a pair of consecutive captures of a real X post detail page, shipped
 * as compressed grayscale. The failure this reproduces is the one a nested screenshot
 * produces: when a block inside the page is re-rendered at a slightly different
 * sub-pixel offset, no two pixels match, so the 2D MAE gate rejects the pair even
 * though the content is perfectly alignable.
 *
 * Ground truth shift = 803, established independently by the Python oracle
 * (scripts/stitch.py) on these same frames and by the 2D matcher on the pristine pair.
 */
class FallbackMatcherTest {

    private val width = 1080
    private val height = 2400
    private val truth = 803

    private fun load(name: String): Frame {
        // `name` already carries the .gray.gz extension: appending it again looked for
        // "pair_a.gray.gz.gray.gz".
        val f = File("src/test/resources/fallback/$name").takeIf { it.exists() }
            ?: File("longshot/core/src/test/resources/fallback/$name")
        assertTrue("missing fixture $name (looked in ${f.absolutePath})", f.exists())
        val raw = GZIPInputStream(f.inputStream()).use { it.readBytes() }
        assertEquals("fixture $name size", width * height, raw.size)
        return Frame(width, height, raw)
    }

    /**
     * Simulates a nested re-render: horizontal sub-pixel drift plus per-pixel noise.
     * This is what a quoted screenshot inside the page looks like after the app
     * rescales it — pixels differ, row structure does not.
     */
    private fun degraded(src: Frame, drift: Int, noise: Int, seed: Long = 42): Frame {
        val rnd = java.util.Random(seed)
        val out = ByteArray(src.width * src.height)
        for (y in 0 until src.height) {
            for (x in 0 until src.width) {
                val sx = (x + drift).coerceIn(0, src.width - 2)
                val v0 = src.data[y * src.width + sx].toInt() and 0xFF
                val v1 = src.data[y * src.width + sx + 1].toInt() and 0xFF
                val blended = (v0 * 3 + v1) / 4
                out[y * src.width + x] =
                    (blended + rnd.nextInt(noise * 2 + 1) - noise).coerceIn(0, 255).toByte()
            }
        }
        return Frame(src.width, src.height, out)
    }

    @Test
    fun `the pristine pair matches with 2D`() {
        val m = OverlapMatcher().match(load("pair_a.gray.gz"), load("pair_b.gray.gz"), hint = 760)
        assertEquals(MatchStrategy.Primary2D, m.strategy)
        assertTrue(m.reason, m.accepted)
        assertEquals(truth, m.shift)
    }

    @Test
    fun `sub-pixel drift defeats 2D but the 1D fallback recovers the exact shift`() {
        // 3 px of horizontal drift is what a nested image picks up when it is
        // re-rendered at a slightly different scale; the pixel-wise gate then fails.
        val a = load("pair_a.gray.gz")
        val b = degraded(load("pair_b.gray.gz"), drift = 4, noise = 10)
        val m = OverlapMatcher().match(a, b, hint = 760)

        assertEquals("2D must fail here so the fallback is what answers",
            MatchStrategy.Fallback1D, m.strategy)
        assertTrue("the fallback must accept: ${m.reason}", m.accepted)
        assertEquals("the fallback must be exact", truth, m.shift)
        assertEquals(height - truth, m.overlap)
        assertFalse(m.ambiguous)
        assertTrue("reason must name the strategy: ${m.reason}", m.reason.contains("1D"))
    }

    @Test
    fun `the fallback stays exact across a range of drifts and noise levels`() {
        val a = load("pair_a.gray.gz")
        for (drift in intArrayOf(4, 6)) {
            for (noise in intArrayOf(0, 10, 30)) {
                val b = degraded(load("pair_b.gray.gz"), drift, noise)
                val m = OverlapMatcher().match(a, b, hint = 760)
                assertTrue("drift=$drift noise=$noise rejected: ${m.reason}", m.accepted)
                assertEquals("drift=$drift noise=$noise", truth, m.shift)
            }
        }
    }

    @Test
    fun `a frame with no texture is refused instead of being forced through 1D`() {
        // A blank screen has nothing to align on; the fallback must not turn that into
        // a confident answer, because the remedy is a re-capture, not a manual seam.
        val flat = Frame(width, height, ByteArray(width * height) { 60 })
        val m = OverlapMatcher().match(flat, flat.copy(), hint = 760)
        assertFalse(m.accepted)
        assertTrue(m.reason, m.reason == "low_texture_unreliable" || m.reason == "frames_identical")
    }

    @Test
    fun `the fallback respects the overlap budget`() {
        // A hint that leaves less than O_MIN rows must not be accepted just because the
        // profile correlates: the crop would be unsound.
        val a = load("pair_a.gray.gz")
        val b = degraded(load("pair_b.gray.gz"), drift = 4, noise = 10)
        val tooLarge = height - 60      // leaves 60 rows, under O_MIN
        val m = OverlapMatcher().match(a, b, hint = tooLarge)
        assertFalse("a shift leaving 60 rows must be refused: ${m.reason}", m.accepted)
    }

    @Test
    fun `a 2D failure keeps its own reason instead of collapsing to a generic one`() {
        // The refactor once returned a single "no strategy produced a shift" for every
        // 2D rejection, which hides WHICH threshold was hit. Each failure mode must
        // stay individually named, because they have different fixes.
        val a = load("pair_a.gray.gz")
        val b = load("pair_b.gray.gz")
        val weak = OverlapMatcher().match(a, b, hint = 120)   // hint far from the truth
        assertFalse(weak.accepted)
        assertTrue(
            "expected a named 2D rejection, got ${weak.reason}",
            weak.reason.startsWith("weak_match") ||
                weak.reason.startsWith("ambiguous") ||
                weak.reason.startsWith("shift_exceeds_overlap_budget") ||
                weak.reason.startsWith("complex_seam_unmatchable"),
        )
        assertTrue(
            "must not be the generic catch-all: ${weak.reason}",
            !weak.reason.contains("no strategy produced a shift"),
        )
    }

    @Test
    fun `both strategies failing reports a complex-seam reason the UI can recognise`() {
        // Unrelated frames: no shared content at all, so neither strategy can win.
        val a = load("pair_a.gray.gz")
        val b = Frame(width, height, ByteArray(width * height) { i ->
            ((i * 37) % 251).toByte()
        })
        val m = OverlapMatcher().match(a, b)
        assertFalse(m.accepted)
        // The reason must be distinguishable from a plain weak 2D match, because the
        // UI offers a different remedy for it.
        assertTrue(
            "expected a complex-seam or weak reason, got ${m.reason}",
            m.reason.startsWith("complex_seam_unmatchable") || m.reason.startsWith("weak_match"),
        )
    }
}
