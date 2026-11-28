package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G1: the synthetic harness.
 *
 * This is the calibration authority for P4, so its own properties are gated before
 * any matcher change: the generator must be deterministic, the manifest must be the
 * only source of ground truth, and the eight variants must exist and behave as
 * designed against the CURRENT matcher.
 *
 * Expected failures are recorded, not fixed. P4 is what must flip them.
 */
class SyntheticHarnessTest {

    private val seed = 20251128L
    private val tolerance = 2   // SYNTH_TOLERANCE_PX

    // ------------------------------------------------------------ determinism

    @Test
    fun `same seed produces byte-identical fixtures`() {
        // Run the generator twice and compare every pixel. A harness that is not
        // deterministic cannot certify a threshold.
        for (v in SyntheticTweets.Variant.values()) {
            val a = SyntheticTweets.build(v, seed, step = 400, screens = 3)
            val b = SyntheticTweets.build(v, seed, step = 400, screens = 3)
            assertEquals("${v.tag} screen count", a.screens.size, b.screens.size)
            for ((i, fa) in a.screens.withIndex()) {
                val fb = b.screens[i]
                assertEquals("${v.tag} screen $i width", fa.width, fb.width)
                assertEquals("${v.tag} screen $i height", fa.height, fb.height)
                assertTrue(
                    "${v.tag} screen $i differs between runs",
                    fa.data.contentEquals(fb.data),
                )
            }
            assertEquals("${v.tag} manifest", a.manifestLines(), b.manifestLines())
        }
    }

    @Test
    fun `a different seed produces different fixtures`() {
        // Guards against the generator ignoring its seed, which would make the whole
        // determinism test above vacuous.
        val a = SyntheticTweets.build(SyntheticTweets.Variant.CLEAN_TEXT, 1L, step = 400)
        val b = SyntheticTweets.build(SyntheticTweets.Variant.CLEAN_TEXT, 2L, step = 400)
        assertNotEquals(
            "seed had no effect on the rendered page",
            a.screens[0].data.contentHashCode(),
            b.screens[0].data.contentHashCode(),
        )
    }

    // --------------------------------------------------------------- manifest

    @Test
    fun `the manifest carries the true offset for every pair`() {
        val step = 400
        val f = SyntheticTweets.build(SyntheticTweets.Variant.CLEAN_TEXT, seed, step, screens = 4)
        assertEquals(3, f.pairs.size)
        // Screen i starts at i*step, so every pair's offset is the step itself.
        for (p in f.pairs) {
            assertEquals(step, p.trueOffsetPx)
            assertEquals(SyntheticTweets.Variant.CLEAN_TEXT.tag, p.variantTag)
        }
        // And the manifest text is machine-readable, which is what the harness asserts
        // against instead of hardcoding numbers.
        assertEquals(
            listOf(
                "pair=1 offset=400 variant=a",
                "pair=2 offset=400 variant=a",
                "pair=3 offset=400 variant=a",
            ),
            f.manifestLines(),
        )
    }

    @Test
    fun `the duplicate variant records a zero offset truthfully`() {
        val f = SyntheticTweets.build(SyntheticTweets.Variant.NEAR_DUPLICATE, seed, step = 400)
        assertEquals("screens 1 and 2 are the same window", 0, f.pairs[0].trueOffsetPx)
        // And the frames really are the same picture.
        assertTrue(f.screens[0].data.contentEquals(f.screens[1].data))
    }

    @Test
    fun `the zero-overlap variant shares no rows`() {
        val f = SyntheticTweets.build(SyntheticTweets.Variant.ZERO_OVERLAP, seed, step = 400)
        // Offsets jump by two screens, so the later window starts past the earlier.
        assertEquals(SyntheticTweets.SCREEN_ROWS * 2, f.pairs[0].trueOffsetPx)
        assertTrue(
            "a zero-overlap pair must be farther apart than one screen",
            f.pairs[0].trueOffsetPx >= SyntheticTweets.SCREEN_ROWS,
        )
    }

    // -------------------------------------------------------- variant coverage

    @Test
    fun `all eight variants are present and buildable`() {
        assertEquals(8, SyntheticTweets.Variant.values().size)
        for (v in SyntheticTweets.Variant.values()) {
            val f = SyntheticTweets.build(v, seed, step = 400)
            assertEquals("${v.tag} screens", 3, f.screens.size)
            assertTrue("${v.tag} produced empty screens", f.screens.all { it.data.isNotEmpty() })
            assertEquals("${v.tag} pairs", 2, f.pairs.size)
        }
    }

    @Test
    fun `theme pairs render in both light and dark`() {
        // P5's crop heuristics must be theme-agnostic, so the fixtures that exercise
        // cropping must exist in both.
        for (v in listOf(SyntheticTweets.Variant.CLEAN_TEXT, SyntheticTweets.Variant.IMAGE_HEAVY)) {
            val (dark, light) = SyntheticTweets.buildThemePair(v, seed, step = 400)
            assertTrue("${v.tag} dark name", dark.name.endsWith("_dark"))
            assertTrue("${v.tag} light name", light.name.endsWith("_light"))
            assertNotEquals(
                "${v.tag} light and dark rendered identically, so theme is ignored",
                dark.screens[0].data.contentHashCode(),
                light.screens[0].data.contentHashCode(),
            )
        }
    }

    // ------------------------------------------------- baseline on real matcher

    /**
     * Runs the CURRENT matcher across every variant and reports, per pair, what it
     * did. This is the baseline P4 must improve; it asserts only the invariants that
     * already hold, so a red P4 is visible as a change here.
     */
    @Test
    fun `baseline - clean text and jitter align within tolerance`() {
        for (v in listOf(SyntheticTweets.Variant.CLEAN_TEXT, SyntheticTweets.Variant.JITTER)) {
            val f = SyntheticTweets.build(v, seed, step = 400)
            for (p in f.pairs) {
                val a = f.screens[p.pairIndex - 1]
                val b = f.screens[p.pairIndex]
                val m = OverlapMatcher().match(a, b, hint = 400)
                assertTrue("${v.tag} pair ${p.pairIndex} rejected: ${m.reason}", m.accepted)
                assertTrue(
                    "${v.tag} pair ${p.pairIndex} off by ${m.shift - p.trueOffsetPx}",
                    Math.abs(m.shift - p.trueOffsetPx) <= tolerance,
                )
            }
        }
    }

    /**
     * KNOWN DEFECT, recorded as the P1 baseline rather than fixed here.
     *
     * With no gesture hint, the 1D fallback accepts a shift on a genuinely zero-overlap
     * pair (measured: pair 2 of variant (e) accepted shift=902, overlap=298, MAD 0.17).
     * The cause is that a text page's row-variance profile is itself strongly periodic,
     * so an unrelated window can still find a low-MAD shift; the `relative` gate scales
     * by profile spread but nothing checks that the overlap is real.
     *
     * With a plausible hint (400, the true step) the same pair is correctly refused,
     * which is why this never showed up on the device: capture always supplies a hint.
     * P4 must fix the unhinted path; this test documents the current truth so the fix
     * is visible as a change of expectation.
     */
    @Test
    fun `baseline - zero overlap is refused when a hint is supplied`() {
        val f = SyntheticTweets.build(SyntheticTweets.Variant.ZERO_OVERLAP, seed, step = 400)
        for (p in f.pairs) {
            val m = OverlapMatcher().match(
                f.screens[p.pairIndex - 1], f.screens[p.pairIndex], hint = 400,
            )
            assertTrue(
                "a zero-overlap pair must not align, got shift=${m.shift} (${m.reason})",
                !m.accepted,
            )
        }
    }

    @Test
    fun `KNOWN DEFECT - zero overlap without a hint is currently accepted by 1D`() {
        // Pinned so P4 flips it. If this starts passing, the defect was fixed: delete
        // this test and tighten the one above.
        val f = SyntheticTweets.build(SyntheticTweets.Variant.ZERO_OVERLAP, seed, step = 400)
        val accepted = (1 until f.screens.size).count { i ->
            OverlapMatcher().match(f.screens[i - 1], f.screens[i]).accepted
        }
        assertTrue(
            "the unhinted 1D false-accept has been fixed - update the baseline",
            accepted > 0,
        )
    }

    @Test
    fun `baseline - the duplicate pair is identical or a zero shift`() {
        val f = SyntheticTweets.build(SyntheticTweets.Variant.NEAR_DUPLICATE, seed, step = 400)
        val m = OverlapMatcher().match(f.screens[0], f.screens[1])
        // Either outcome is honest; what must NOT happen is a confident large shift.
        assertTrue(
            "duplicate pair produced a confident shift ${m.shift}",
            !m.accepted || Math.abs(m.shift) <= tolerance,
        )
    }

    @Test
    fun `insufficient overlap is refused, not silently cropped`() {
        // AC-12 needs a variant that genuinely reaches `insufficient_overlap`. Without
        // one the key would be a second entry with no fixture that can produce it.
        val f = SyntheticTweets.build(SyntheticTweets.Variant.INSUFFICIENT, seed, step = 400)
        assertEquals(
            "this variant must leave fewer rows than the overlap floor",
            SyntheticTweets.SCREEN_ROWS - 1140,
            SyntheticTweets.SCREEN_ROWS - f.pairs[0].trueOffsetPx,
        )
        for (p in f.pairs) {
            val m = OverlapMatcher().match(f.screens[p.pairIndex - 1], f.screens[p.pairIndex])
            assertTrue(
                "a sub-minimum overlap must not be accepted, got shift=${m.shift} (${m.reason})",
                !m.accepted,
            )
        }
    }

    @Test
    fun `the ambiguous variant really has a competing peak`() {
        // Variant (g) only means something if an alternative shift scores nearly as
        // well as the true one. Asserting that property directly is what stops this
        // fixture from silently degrading into "just another text page".
        val f = SyntheticTweets.build(SyntheticTweets.Variant.AMBIGUOUS, seed, step = 400)
        val a = f.screens[0]
        val b = f.screens[1]
        val profileA = rowProfile(a)
        val profileB = rowProfile(b)
        val truth = f.pairs[0].trueOffsetPx
        val atTruth = mad(profileA, profileB, truth)
        // The repeated card pitch is 300 rows, so truth +/- 300 is equally plausible.
        val rival = mad(profileA, profileB, truth + 300)
        assertTrue("truth must score well: $atTruth", atTruth.isFinite())
        // The card repeats every 300 rows, so the true shift and truth+300 are
        // INDISTINGUISHABLE -- both score 0. That is precisely the ambiguity this
        // variant exists to create, so the assertion is "comparably good", expressed
        // additively because the scores can both be exactly 0.
        assertTrue(
            "rival shift should score comparably (at=$atTruth rival=$rival)",
            rival <= atTruth + 1e-9,
        )
    }

    private fun rowProfile(f: Frame): DoubleArray {
        val L = (f.width * 0.15).toInt()
        val R = (f.width * 0.85).toInt()
        return DoubleArray(f.height) { y ->
            var s = 0L; var sq = 0L; var n = 0L; var x = L
            while (x < R) {
                val v = f.data[y * f.width + x].toInt() and 0xFF
                s += v; sq += v.toLong() * v; n++; x += 2
            }
            val m = s.toDouble() / n
            (sq.toDouble() / n - m * m).coerceAtLeast(0.0)
        }
    }

    private fun mad(a: DoubleArray, b: DoubleArray, shift: Int): Double {
        val rows = minOf(a.size, b.size) - shift
        if (rows <= 0) return Double.POSITIVE_INFINITY
        var s = 0.0
        for (i in 0 until rows) s += Math.abs(a[shift + i] - b[i])
        return s / rows
    }

    @Test
    fun `baseline report - every variant is measured, none crashes`() {
        // Not an assertion about correctness: it pins that the harness can run all
        // eight against the current matcher without throwing, and records what it saw
        // so the P4 baseline is visible in the CI log.
        val lines = ArrayList<String>()
        for (v in SyntheticTweets.Variant.values()) {
            val f = SyntheticTweets.build(v, seed, step = 400)
            for (p in f.pairs) {
                val m = OverlapMatcher().match(
                    f.screens[p.pairIndex - 1],
                    f.screens[p.pairIndex],
                    hint = 400,
                )
                val delta = if (m.accepted) m.shift - p.trueOffsetPx else Int.MIN_VALUE
                lines.add(
                    "variant=${v.tag} pair=${p.pairIndex} truth=${p.trueOffsetPx} " +
                        "accepted=${m.accepted} shift=${m.shift} delta=$delta " +
                        "strategy=${m.strategy.name} reason=${m.reason}",
                )
            }
        }
        assertEquals(8 * 2, lines.size)
        lines.forEach { println("BASELINE $it") }
    }
}
