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

    /**
     * The content area of one captured screen: the fixture's pinned chrome removed.
     *
     * Every match in this harness runs on CONTENT, because that is what the shipping
     * path does ([PostSession] detects chrome and passes it as skipTop/skipBottom). The
     * bars are identical on both frames, so leaving them in makes them overlap perfectly
     * at a near-zero shift and outvote the real alignment -- which is exactly the
     * `pair 1 off by -399` symptom.
     */
    private fun Frame.content(): Frame =
        crop(SyntheticTweets.TOP_BAR_ROWS, SyntheticTweets.BOTTOM_BAR_ROWS)

    /** Matches CONTENT to CONTENT, the way the product does. */
    private fun matchCropped(prev: Frame, next: Frame, hint: Int = 0): Match =
        OverlapMatcher().match(prev.content(), next.content(), hint = hint)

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
    fun `all variants are present and buildable`() {
        // The eight originally specified, plus (c2) for fallback coverage, (i) for the
        // blank-overlap branch, (j) sparse, (k) contaminated-unrelated, (l) speck.
        assertEquals(13, SyntheticTweets.Variant.values().size)
        for (v in SyntheticTweets.Variant.values()) {
            val f = SyntheticTweets.build(v, seed, step = 400)
            // (i) is deliberately two screens: a third lands back on a text phase and
            // stops testing a blank overlap.
            val expectedScreens = if (v == SyntheticTweets.Variant.BLANK_OVERLAP) 2 else 3
            assertEquals("${v.tag} screens", expectedScreens, f.screens.size)
            assertTrue("${v.tag} produced empty screens", f.screens.all { it.data.isNotEmpty() })
            assertEquals("${v.tag} pairs", expectedScreens - 1, f.pairs.size)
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
                val m = matchCropped(a, b, hint = 400)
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
     * This is LIVE on the shipping path, not latent: G-R deleted the accessibility
     * capture service that used to supply the hint, and `PostSession.stitch` calls
     * `match()` with no hint at all. A user who picks two unrelated screenshots can
     * therefore get a fabricated long image today.
     */
    @Test
    fun `baseline - zero overlap is refused when a hint is supplied`() {
        val f = SyntheticTweets.build(SyntheticTweets.Variant.ZERO_OVERLAP, seed, step = 400)
        for (p in f.pairs) {
            val m = matchCropped(
                f.screens[p.pairIndex - 1], f.screens[p.pairIndex], hint = 400,
            )
            assertTrue(
                "a zero-overlap pair must not align, got shift=${m.shift} (${m.reason})",
                !m.accepted,
            )
        }
    }

    @Test
    fun `REGRESSION - zero overlap is never accepted without a hint`() {
        // LIVE DEFECT #1, fixed in P4 and kept as a permanent guard: the 1D fallback used
        // to accept a shift on two genuinely unrelated screens because a text page's
        // row-variance profile is itself periodic. Cross-validation now refuses it.
        val f = SyntheticTweets.build(SyntheticTweets.Variant.ZERO_OVERLAP, seed, step = 400)
        for (i in 1 until f.screens.size) {
            val m = matchCropped(f.screens[i - 1], f.screens[i])
            assertTrue(
                "unrelated screens must never be stitched (got shift=${m.shift} ${m.reason})",
                !m.accepted,
            )
            assertTrue(
                "and it must read as no_overlap, not unreliable: ${m.reason}",
                m.reason.startsWith("no_overlap"),
            )
        }
    }

    @Test
    fun `baseline - the duplicate pair is identical or a zero shift`() {
        val f = SyntheticTweets.build(SyntheticTweets.Variant.NEAR_DUPLICATE, seed, step = 400)
        val m = matchCropped(f.screens[0], f.screens[1])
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
            val m = matchCropped(f.screens[p.pairIndex - 1], f.screens[p.pairIndex])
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
        // Cropped: the pinned bars are identical on both frames, so their zero row
        // variance would flatten the profiles and destroy the competing peak this
        // variant exists to create (measured: at-truth 1246 raw, 0.36 cropped).
        val a = f.screens[0].content()
        val b = f.screens[1].content()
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

    /**
     * Ruling 4.3: a hint is an optimisation, never a correctness dependency.
     *
     * The search window may narrow for speed, but the accept/reject decision and the
     * reported shift must not change. If a hint could rescue a pair that hintless
     * matching rejects, the shipping path (which has no hint) and the tested path
     * would differ -- which is exactly how the zero-overlap false-accept escaped
     * notice until now.
     */
    /**
     * LIVE DEFECT #3 (Ruling 11.1): red regression test.
     *
     * The hint must not change a verdict, but on variant (g) it does: with hint=400 the
     * coarse window shrinks to about [340,460], one 300-row period fits inside it, so
     * at most one copy of the repeated peak is visible, `second` is null and the global
     * ambiguity check cannot fire. The local tree then sees median 3.721 > epsilon and
     * a ratio of 0.000, reads that as a prominent peak, and accepts.
     *
     * Written to fail honestly, as #1 and #2 were: the assertion states the contract,
     * not the current behaviour.
     */
    @Test
    fun `LIVE DEFECT 3 - variant g must be unreliable with or without a hint`() {
        val f = SyntheticTweets.build(SyntheticTweets.Variant.AMBIGUOUS, seed, step = 400)
        val truth = f.pairs[0].trueOffsetPx
        for (hint in intArrayOf(0, truth, truth + 300, truth - 300)) {
            val m = matchCropped(f.screens[0], f.screens[1], hint = hint)
            assertTrue(
                "variant g with hint=$hint must be refused as unreliable, " +
                    "got accepted=${m.accepted} shift=${m.shift} (${m.reason})",
                !m.accepted,
            )
        }
    }

    @Test
    fun `hint never changes the decision for any fixture`() {
        val mismatches = ArrayList<String>()
        for (v in SyntheticTweets.Variant.values()) {
            val f = SyntheticTweets.build(v, seed, step = 400)
            for (p in f.pairs) {
                val a = f.screens[p.pairIndex - 1]
                val b = f.screens[p.pairIndex]
                val hintless = matchCropped(a, b)
                val hinted = matchCropped(a, b, hint = p.trueOffsetPx)
                if (hintless.accepted != hinted.accepted) {
                    mismatches.add(
                        "variant=${v.tag} pair=${p.pairIndex} " +
                            "hintless=${hintless.accepted}(${hintless.reason}) " +
                            "hinted=${hinted.accepted}(${hinted.reason})",
                    )
                } else if (hintless.accepted && hinted.accepted &&
                    hintless.shift != hinted.shift
                ) {
                    mismatches.add(
                        "variant=${v.tag} pair=${p.pairIndex} " +
                            "shift differs: hintless=${hintless.shift} hinted=${hinted.shift}",
                    )
                }
            }
        }
        assertTrue(
            "a hint changed a decision, so the shipping path differs from the tested one:\n" +
                mismatches.joinToString("\n"),
            mismatches.isEmpty(),
        )
    }

    /**
     * Ruling 11.4: hint invariance as a SWEEP, not a spot-check.
     *
     * The spot-check version passed hint=0 and missed hint=400, because at 400 the
     * coarse window happened to fit exactly one period of periodic content. The matrix
     * below therefore includes the period-offset hints, the radius offsets, and a value
     * outside the legal range -- the cells most likely to expose truncation.
     */
    @Test
    fun `hint invariance sweep - verdict, shift and confidence are identical`() {
        val mismatches = ArrayList<String>()
        for (v in SyntheticTweets.Variant.values()) {
            val f = SyntheticTweets.build(v, seed, step = 400)
            val period = 300          // (g)'s card pitch; harmless for other variants
            val radius = 40
            for (p in f.pairs) {
                val a = f.screens[p.pairIndex - 1]
                val b = f.screens[p.pairIndex]
                val base = matchCropped(a, b)
                val hints = intArrayOf(
                    0,
                    p.trueOffsetPx,
                    p.trueOffsetPx + period,
                    p.trueOffsetPx - period,
                    p.trueOffsetPx + radius,
                    p.trueOffsetPx - radius,
                    400,
                    5000,          // outside any legal range
                )
                for (h in hints) {
                    val m = matchCropped(a, b, hint = h)
                    if (m.accepted != base.accepted) {
                        mismatches.add(
                            "${v.tag} pair=${p.pairIndex} hint=$h verdict " +
                                "${base.accepted} -> ${m.accepted} (${m.reason})",
                        )
                    } else if (base.accepted && m.shift != base.shift) {
                        mismatches.add(
                            "${v.tag} pair=${p.pairIndex} hint=$h shift " +
                                "${base.shift} -> ${m.shift}",
                        )
                    } else if (base.accepted && Math.abs(m.confidence - base.confidence) > 1e-9) {
                        mismatches.add(
                            "${v.tag} pair=${p.pairIndex} hint=$h confidence " +
                                "${base.confidence} -> ${m.confidence}",
                        )
                    }
                }
            }
        }
        assertTrue(
            "a hint changed a verdict, shift or confidence, so it is pruning evidence:\n" +
                mismatches.joinToString("\n"),
            mismatches.isEmpty(),
        )
    }

    /**
     * Ruling 10.3 / 9.4: branch totality as an explicit map.
     *
     * Every classification branch must be either fixture-reachable or
     * proven-unreachable-with-seam. No third state. This test states which fixture
     * exercises which branch, so a hollow branch (one no fixture can reach) fails here
     * rather than being discovered by a reader months later.
     */
    @Test
    fun `branch coverage map - every classification branch has an exercising fixture`() {
        data class Hit(val variant: SyntheticTweets.Variant, val classify: (Match) -> Boolean, val describe: String)

        val branches = listOf(
            // accept via 2D or 1D on genuine content
            Hit(SyntheticTweets.Variant.CLEAN_TEXT, classify = { it.accepted }, describe = "accept (clean text)"),
            Hit(SyntheticTweets.Variant.JITTER, classify = { it.accepted }, describe = "accept (jittered)"),
            // duplicate
            Hit(
                SyntheticTweets.Variant.NEAR_DUPLICATE,
                classify = {
                    it.reason == "frames_identical" || it.reason.startsWith("duplicate")
                },
                describe = "duplicate",
            ),
            // no_overlap: nothing pixel-identical and nothing prominent
            Hit(
                SyntheticTweets.Variant.ZERO_OVERLAP,
                classify = { it.reason.startsWith("no_overlap") },
                describe = "no_overlap",
            ),
            // unreliable via the GLOBAL epsilon check (wide plateau)
            Hit(
                SyntheticTweets.Variant.BLANK_OVERLAP,
                classify = { !it.accepted && it.reason.contains("ambiguous") },
                describe = "unreliable via global epsilon (wide blank plateau)",
            ),
            // unreliable via periodic ties on a hinted or unhinted path
            Hit(
                SyntheticTweets.Variant.AMBIGUOUS,
                classify = { !it.accepted && it.reason.contains("ambiguous") },
                describe = "unreliable via periodic ties",
            ),
            // insufficient overlap
            Hit(
                SyntheticTweets.Variant.INSUFFICIENT,
                classify = { !it.accepted },
                describe = "insufficient_overlap",
            ),
        )

        for (b in branches) {
            val f = SyntheticTweets.build(b.variant, seed, step = 400)
            val results = (1 until f.screens.size).map { i ->
                matchCropped(f.screens[i - 1], f.screens[i])
            }
            assertTrue(
                "branch '${b.describe}' has no fixture that reaches it",
                results.any { b.classify(it) },
            )
        }

        // Report the full map so the CI log carries it.
        for (v in SyntheticTweets.Variant.values()) {
            val f = SyntheticTweets.build(v, seed, step = 400)
            for (p in f.pairs) {
                val m = matchCropped(f.screens[p.pairIndex - 1], f.screens[p.pairIndex])
                println(
                    "BRANCH variant=${v.tag} pair=${p.pairIndex} " +
                        "accepted=${m.accepted} shift=${m.shift} reason=${m.reason}",
                )
            }
        }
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
                val m = matchCropped(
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
        val expected = SyntheticTweets.Variant.values().sumOf {
            SyntheticTweets.build(it, seed, step = 400).pairs.size
        }
        assertEquals(expected, lines.size)
        lines.forEach { println("BASELINE $it") }
    }
}
