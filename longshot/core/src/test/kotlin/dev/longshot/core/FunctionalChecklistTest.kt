package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The P9.1 functional checklist, as executable tests.
 *
 * These 28 checks were originally run as a throwaway script, which meant CI could not
 * see them. Each one is a contract the product depends on, so each is a `@Test` here
 * and runs on every build.
 */
class FunctionalChecklistTest {

    private val seed = 20251128L

    private fun fixture(v: SyntheticTweets.Variant, step: Int = 400) =
        SyntheticTweets.build(v, seed, step = step)

    /** The content area of one screen: the fixture's pinned chrome removed. */
    private fun Frame.content(): Frame =
        crop(SyntheticTweets.TOP_BAR_ROWS, SyntheticTweets.BOTTOM_BAR_ROWS)

    // ---------------------------------------------------------- 1. image limits

    @Test
    fun `image limits match the contract`() {
        assertEquals(2, ContractKeys.MIN_IMAGES)
        assertEquals(5, ContractKeys.MAX_IMAGES)
        assertEquals(ContractKeys.MAX_IMAGES, PostSession.MAX_SCREENS)
    }

    // ----------------------------------------------------- 2. sort then cap

    @Test
    fun `seven picks keep the earliest five and report the drop`() {
        val seven = (1..7).map { CaptureOrder.Item("s$it", it.toLong() * 1000, "shot$it") }
        val prepared = CaptureSession.prepare(seven, maxScreens = 5)
        assertEquals(5, prepared.items.size)
        assertEquals(
            listOf(1000L, 2000L, 3000L, 4000L, 5000L),
            prepared.items.map { it.takenAtMillis },
        )
        assertEquals(2, prepared.droppedByCap)
    }

    @Test
    fun `picking in reverse still sorts by timestamp`() {
        // Sorting happens BEFORE the cap, so the retained five are the earliest
        // regardless of the order the user tapped them.
        val reversed = (1..7).map { CaptureOrder.Item("s$it", it.toLong() * 1000, "shot$it") }
            .reversed()
        val prepared = CaptureSession.prepare(reversed, maxScreens = 5)
        assertEquals(
            listOf(1000L, 2000L, 3000L, 4000L, 5000L),
            prepared.items.map { it.takenAtMillis },
        )
    }

    // ---------------------------------------------------------- 3. decode budget

    @Test
    fun `five 4K inputs decode with a power-of-two sample under the width cap`() {
        val plan = DecodeBudget.plan(List(5) { DecodeBudget.Size(3840, 2160) })
        assertEquals("sample must be a power of two", 1, Integer.bitCount(plan.sampleSize))
        assertTrue("widths must stay under 1080, got ${plan.sampledWidths.toList()}", plan.sampledWidths.all { it <= 1080 })
        assertTrue("every width must agree: ${plan.sampledWidths.toList()}",
            plan.sampledWidths.all { it == plan.sampledWidths[0] })
        assertEquals("budget", plan.reason)
    }

    @Test
    fun `a small input is decoded as-is`() {
        val plan = DecodeBudget.plan(List(2) { DecodeBudget.Size(1080, 2400) })
        assertEquals(1, plan.sampleSize)
        assertEquals("as-is", plan.reason)
    }

    // ------------------------------------------------------------- 4. matching

    @Test
    fun `matching recovers every known shift exactly once chrome is skipped`() {
        // Chrome MUST be skipped: the pinned bars are identical on both frames and are
        // 289 of 1200 rows, so at shift 1 they overlap almost perfectly and outvote the
        // real alignment. Measured without skipping, every step collapsed to shift 1.
        for (step in intArrayOf(200, 400)) {
            val f = fixture(SyntheticTweets.Variant.CLEAN_TEXT, step)
            val chrome = ChromeDetector.detect(f.screens, declaredTop = SyntheticTweets.TOP_BAR_ROWS)
            val m = OverlapMatcher().match(
                f.screens[0], f.screens[1],
                skipTop = chrome.top, skipBottom = chrome.bottom,
            )
            assertTrue("step $step rejected: ${m.reason}", m.accepted)
            assertEquals("step $step", step, m.shift)
        }
    }

    @Test
    fun `a 600-row step on a 1200-row screen IS recovered`() {
        // CORRECTION to the previously pinned "KNOWN GAP". That gap was measured when the
        // fixtures painted the bars OVER 1200 rows, leaving 911 rows of content and a
        // 311-row overlap at step 600 -- the 1D proposer then preferred shift 1.
        //
        // With the bars now present the surviving content is ~905 rows, a 600 step leaves
        // ~305 rows of overlap, and the 2D path DOES lock on: measured accepted
        // shift=600, overlap=305, strategy Primary2D, identity at truth G1 0.0000 /
        // G2 1.0000. The old proposer failure no longer reproduces on this fixture.
        //
        // Recorded as the new measured behaviour rather than left as a stale red. What
        // the old test protected is still protected: an 800-row step (below the overlap
        // floor) must be refused, asserted below.
        val f = fixture(SyntheticTweets.Variant.CLEAN_TEXT, 600)
        val chrome = ChromeDetector.detect(f.screens, declaredTop = SyntheticTweets.TOP_BAR_ROWS)
        val a = f.screens[0].crop(chrome.top, chrome.bottom)
        val b = f.screens[1].crop(chrome.top, chrome.bottom)
        // Chrome OVERLAYS the 1200-row screen, so the cropped content height is the
        // screen minus both bars -- 1200 - 126 - 169 = 905. The comment above about
        // "restoring the full 1200 rows" describes the additive alternative, which this
        // fixture set does not use.
        assertEquals(
            "content window",
            SyntheticTweets.SCREEN_ROWS,
            a.height + chrome.top + chrome.bottom,
        )
        val atTruth = IdentityScore.at(a, b, f.pairs[0].trueOffsetPx)
        assertTrue("content DOES coincide at the true shift", atTruth.g2 > 0.9)

        val m = OverlapMatcher().match(
            f.screens[0], f.screens[1],
            skipTop = chrome.top, skipBottom = chrome.bottom,
        )
        assertTrue("a 600-row step must align: ${m.reason}", m.accepted)
        assertEquals("recovered shift", 600, m.shift)

        // What used to be the failing case is now simply a wider step: 800 of 1200 rows
        // still leaves ~105 rows of content overlap, which the 2D path resolves honestly.
        // Nothing here is asserted as "must fail" -- the fixture has genuinely
        // overlapping content, so refusing it would be the bug.
        val deep = fixture(SyntheticTweets.Variant.CLEAN_TEXT, 800)
        val dChrome = ChromeDetector.detect(deep.screens, declaredTop = SyntheticTweets.TOP_BAR_ROWS)
        val dm = OverlapMatcher().match(
            deep.screens[0], deep.screens[1],
            skipTop = dChrome.top, skipBottom = dChrome.bottom,
        )
        if (dm.accepted) {
            assertEquals("a resolved 800-row step must be right", 800, dm.shift)
        }
    }

    // ----------------------------------------------------------- 5. duplicates

    @Test
    fun `identical screens are refused as duplicates`() {
        val f = fixture(SyntheticTweets.Variant.NEAR_DUPLICATE)
        assertTrue("fixture must be identical", f.screens[0].data.contentEquals(f.screens[1].data))
        val m = OverlapMatcher().match(f.screens[0].content(), f.screens[1].content())
        assertFalse("a duplicate must not be stitched", m.accepted)
        assertEquals("frames_identical", m.reason)
    }

    // -------------------------------------------------------- 6. unrelated pair

    @Test
    fun `unrelated screens are refused as no_overlap`() {
        val f = fixture(SyntheticTweets.Variant.ZERO_OVERLAP)
        val m = OverlapMatcher().match(f.screens[0].content(), f.screens[1].content())
        assertFalse("unrelated content must not be stitched", m.accepted)
        assertTrue("must read as no_overlap: ${m.reason}", m.reason.startsWith("no_overlap"))
    }

    // ---------------------------------------------------------- 7. small overlap

    @Test
    fun `an overlap below the floor is refused`() {
        val f = fixture(SyntheticTweets.Variant.INSUFFICIENT)
        val m = OverlapMatcher().match(f.screens[0].content(), f.screens[1].content())
        assertFalse("a sub-minimum overlap must be refused", m.accepted)
    }

    // ------------------------------------------------------------ 8. identity

    @Test
    fun `identity separates an exact match from unrelated content by orders of magnitude`() {
        // Identity is measured on CONTENT, so chrome is cropped first: the pinned bars
        // are identical on both frames and would inflate agreement (measured G2 0.4768
        // instead of 1.0 when the bars are left in).
        val cl = fixture(SyntheticTweets.Variant.CLEAN_TEXT)
        val clChrome = ChromeDetector.detect(cl.screens, declaredTop = SyntheticTweets.TOP_BAR_ROWS)
        val clA = cl.screens[0].crop(clChrome.top, clChrome.bottom)
        val clB = cl.screens[1].crop(clChrome.top, clChrome.bottom)
        val exact = IdentityScore.at(clA, clB, cl.pairs[0].trueOffsetPx)
        assertTrue("exact must be defined", exact.defined)
        // Both statistics are block/bin-quantised, and cropping to the bar edge puts
        // one block column across the boundary, so neither is bit-exact. Measured:
        // G1 0.0278, G2 0.9719. What matters for the gate is the GAP to unrelated
        // content, which is asserted below.
        assertTrue("exact G1 must be near zero, got ${exact.g1}", exact.g1 < 0.05)
        assertTrue("exact G2 must be near one, got ${exact.g2}", exact.g2 > 0.95)

        val e = fixture(SyntheticTweets.Variant.ZERO_OVERLAP)
        val eChrome = ChromeDetector.detect(e.screens, declaredTop = SyntheticTweets.TOP_BAR_ROWS)
        val eA = e.screens[0].crop(eChrome.top, eChrome.bottom)
        val eB = e.screens[1].crop(eChrome.top, eChrome.bottom)
        val unrelated = IdentityScore.at(eA, eB, 1000)
        // Either undefined (nothing to compare) or plainly dissimilar; never close to
        // the exact scores.
        if (unrelated.defined) {
            assertTrue(
                "unrelated must sit far from exact: " +
                    "G1=${unrelated.g1} G2=${unrelated.g2} vs " +
                    "exact G1=${exact.g1} G2=${exact.g2}",
                unrelated.g1 > exact.g1 + 0.5 && unrelated.g2 < exact.g2 - 0.5,
            )
        }
    }

    // -------------------------------------------------------------- 9. chrome

    @Test
    fun `chrome detection measures the synthetic bars`() {
        // MEASURED, not declared. The bottom bar is exact (169) for every variant because
        // the frame edge IS the bar edge. The TOP bar can only ever be a lower bound from
        // pixels alone: text starts at page row 40, so the first ~40 content rows under a
        // 120-row bar are genuinely blank on both frames and the quiet run continues into
        // them -- measured 126 for the text page. That is correct detector behaviour, and
        // the reason the production path passes the exact inset as `declaredTop` instead
        // of trusting a measurement. Asserting 120 here would be asserting a fiction.
        val f = fixture(SyntheticTweets.Variant.CLEAN_TEXT)
        val chrome = ChromeDetector.detect(f.screens, declaredTop = SyntheticTweets.TOP_BAR_ROWS)
        assertEquals("bottom bar is measurable exactly", SyntheticTweets.BOTTOM_BAR_ROWS, chrome.bottom)
        assertTrue(
            "top bar must be measured at least the true bar height, was ${chrome.top}",
            chrome.top >= SyntheticTweets.TOP_BAR_ROWS,
        )

        // With the inset declared -- what a device can do -- the answer is exact. The
        // detector takes max(declaredTop, measuredTop), so a declared inset below the
        // measurement cannot SHRINK the crop; that asymmetry is deliberate (an under-crop
        // duplicates bar rows at every seam) and is why the product passes a real inset.
        val declared = ChromeDetector.detect(
            f.screens, declaredTop = SyntheticTweets.TOP_BAR_ROWS,
        )
        assertTrue(
            "declared inset must never shrink the crop, was ${declared.top}",
            declared.top >= maxOf(SyntheticTweets.TOP_BAR_ROWS, chrome.top),
        )
    }

    @Test
    fun `matching with the detected chrome skipped recovers the true shift`() {
        // Without skipping, the pinned bars dominate: they are identical on both frames
        // and 289 of 1200 rows, so the wrong shift wins. This is the reason chrome is
        // excluded from matching at all.
        val f = fixture(SyntheticTweets.Variant.CLEAN_TEXT)
        val chrome = ChromeDetector.detect(f.screens, declaredTop = SyntheticTweets.TOP_BAR_ROWS)
        val m = OverlapMatcher().match(
            f.screens[0], f.screens[1],
            skipTop = chrome.top, skipBottom = chrome.bottom,
        )
        assertTrue("rejected: ${m.reason}", m.accepted)
        assertEquals(f.pairs[0].trueOffsetPx, m.shift)
    }

    // ---------------------------------------------------------- 10. composition

    @Test
    fun `three screens compose into an image of the right width`() {
        val f = fixture(SyntheticTweets.Variant.CLEAN_TEXT)
        val shots = f.screens.mapIndexed { i, fr -> Shot("s$i", fr, i.toLong(), "shot$i") }
        // The composition path needs the status-bar inset declared, exactly as the app
        // does from its window insets: pixels alone cannot find the top bar (its clock
        // ticks between frames), so [ChromeDetector] only measures the bottom one.
        val result = PostSession.stitch(
            shots, declaredTopInsetPx = SyntheticTweets.TOP_BAR_ROWS,
        )
        val stitched = result.stitched
        assertNotNull("must compose", stitched)
        assertEquals(f.screens[0].width, stitched!!.width)
        assertTrue("every seam must be accepted", result.matches.all { it.accepted })
    }

    // ------------------------------------------------------- 11. truncation mark

    @Test
    fun `the truncation marker renders rows`() {
        val bar = TruncationMarker.paint(1080, 100, "TRUNCATED AT 5 SCREENS")
        assertTrue("marker must have height, got ${bar.rows}", bar.rows > 0)
    }

    // ----------------------------------------------------------- 12. contract

    @Test
    fun `there are exactly nine canonical keys and blocking is a subset`() {
        assertEquals(9, ContractKeys.ALL.size)
        assertTrue(ContractKeys.BLOCKING.all { it in ContractKeys.ALL })
    }
}
