// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The four formal edge cases from the verification plan, as ONE focused class.
 *
 * These properties were previously covered only incidentally, scattered across
 * `IdentityGateTest` and `SyntheticHarnessTest`. Stating them explicitly means a
 * regression names the property that broke, instead of surfacing as "some fixture
 * moved by 3 px".
 *
 * Each test asserts a PROPERTY, not a recorded number: the sweep in
 * [hint invariance holds across a dense shift grid] holds for any correct hint
 * implementation, and [an empty input is rejected rather than crashing] survives
 * refactors because it asserts an exception type, not a message.
 */
class FormalEdgeCaseTest {

    private val seed = 20251128L

    private fun fixture(v: SyntheticTweets.Variant, step: Int = 400) =
        SyntheticTweets.build(v, seed, step = step)

    // =============================================================== 1. hint invariance
    //
    // Ruling 11.3: a hint is an OPTIMISATION, never a correctness dependency. The
    // shipping path calls match() with no hint at all, so if a hint could change a
    // verdict the tested path and the shipped path would differ.

    @Test
    fun `hint invariance holds across a dense shift grid`() {
        // The previous coverage was a spot-check plus a hand-picked matrix, which is
        // how the defect survived: at hint=400 the coarse window happened to fit
        // exactly one period of variant (g)'s repeated card, so `second` was null and
        // the ambiguity check could not fire.
        //
        // This sweeps EVERY plausible hint against the hintless baseline, for every
        // variant. A grid this dense cannot be satisfied by luck.
        val variants = listOf(
            SyntheticTweets.Variant.CLEAN_TEXT,
            SyntheticTweets.Variant.IMAGE_HEAVY,
            SyntheticTweets.Variant.AMBIGUOUS,
            SyntheticTweets.Variant.SPARSE,
        )

        val mismatches = ArrayList<String>()
        for (v in variants) {
            val f = fixture(v)
            for (p in f.pairs) {
                val a = f.screens[p.pairIndex - 1]
                val b = f.screens[p.pairIndex]
                val base = OverlapMatcher().match(a, b)

                // Legal range is 1..height-oMin; sweep it at a coarse stride plus the
                // exact truth and its neighbours, and include illegal values to prove
                // they are clamped rather than crashing.
                val hints = LinkedHashSet<Int>()
                hints.add(0)                    // "no hint" sentinel
                hints.add(p.trueOffsetPx)       // exact
                hints.add(p.trueOffsetPx + 1)
                hints.add(p.trueOffsetPx - 1)
                hints.add(400)                  // the cell that historically broke (g)
                hints.add(a.height / 2)         // middle of range
                hints.add(-500)                 // illegal, negative
                hints.add(99_999)               // illegal, past the end
                var h = 0
                while (h < a.height) {          // dense sweep
                    hints.add(h)
                    h += 137                    // prime stride: avoids period aliasing
                }

                for (h in hints) {
                    val m = OverlapMatcher().match(a, b, hint = h)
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
            "a hint changed a verdict, shift or confidence on ${mismatches.size} " +
                "combination(s), so the tested path differs from the shipped path:\n" +
                mismatches.take(20).joinToString("\n"),
            mismatches.isEmpty(),
        )
    }

    // ====================================================== 2. undefined domain rejection
    //
    // A shift whose overlap carries no ink compares nothing. Reporting 0.0/1.0 there
    // would be a confident verdict on an empty domain -- the "vacuous perfect" defect
    // that took four separate fixes.

    @Test
    fun `an ink-free overlap is undefined and never scores`() {
        // Variant (i): both screens are text-then-blank, and the step puts the shared
        // band entirely inside the blank region.
        val f = fixture(SyntheticTweets.Variant.BLANK_OVERLAP)
        val a = f.screens[0].crop(SyntheticTweets.TOP_BAR_ROWS, SyntheticTweets.BOTTOM_BAR_ROWS)
        val b = f.screens[1].crop(SyntheticTweets.TOP_BAR_ROWS, SyntheticTweets.BOTTOM_BAR_ROWS)
        val truth = f.pairs[0].trueOffsetPx

        val r = IdentityScore.at(a, b, truth)
        assertFalse("an ink-free overlap must be undefined", r.defined)
        assertTrue("G1 must be NaN, was ${r.g1}", r.g1.isNaN())
        assertTrue("G2 must be NaN, was ${r.g2}", r.g2.isNaN())
        assertEquals("no block may be credited", 0L, r.occupiedBlocks)
        assertEquals("no block may match", 0L, r.matchedBlocks)

        // The two statistics must agree about the empty domain. Their disagreeing is
        // the (i)/(l) split that let one report a score while the other reported NaN.
        val anyNaN = r.g1.isNaN() || r.g2.isNaN()
        assertEquals("definedness must be one shared flag", !r.defined, anyNaN)
    }

    @Test
    fun `every shift of a blank pair is undefined, not just the truth`() {
        // Guards the general property: it is not that ONE shift is empty, it is that
        // no shift over this pair can invent agreement from blank rows.
        val f = fixture(SyntheticTweets.Variant.BLANK_OVERLAP)
        val a = f.screens[0].crop(SyntheticTweets.TOP_BAR_ROWS, SyntheticTweets.BOTTOM_BAR_ROWS)
        val b = f.screens[1].crop(SyntheticTweets.TOP_BAR_ROWS, SyntheticTweets.BOTTOM_BAR_ROWS)
        val scored = ArrayList<Int>()
        var s = 1
        while (s < minOf(a.height, b.height) - 96) {
            val r = IdentityScore.at(a, b, s)
            // A shift may be DEFINED where sliding really does bring text against
            // blank (that is genuine ink-vs-blank evidence). What may never happen is
            // an undefined shift carrying a score, or a defined shift with no blocks.
            if (!r.defined) {
                if (!r.g1.isNaN() || !r.g2.isNaN()) scored.add(s)
            } else {
                assertTrue("defined shift $s must have blocks", r.occupiedBlocks > 0L)
            }
            s += 37
        }
        assertTrue("undefined shifts carried a score: $scored", scored.isEmpty())
    }

    // ========================================================== 3. blank platform reject
    //
    // A near-featureless frame has no edges to align on. The matcher must say
    // "low texture" and refuse, rather than aligning noise into a plausible crop.

    @Test
    fun `a blank frame is rejected before the search runs`() {
        val flat = flatFrame(width = 720, rows = 900)
        val textured = fixture(SyntheticTweets.Variant.CLEAN_TEXT).screens[0]

        val m = OverlapMatcher().match(flat, textured)
        assertFalse("a blank frame must not align with anything", m.accepted)
        assertEquals("the reason must name the real cause", "low_texture_unreliable", m.reason)

        // Symmetric: the blank frame in the second position must behave identically.
        val m2 = OverlapMatcher().match(textured, flat)
        assertFalse("order must not change the verdict on blank content", m2.accepted)
        assertEquals("low_texture_unreliable", m2.reason)
    }

    @Test
    fun `two blank frames are refused, never matched as a perfect pair`() {
        // Two identical flat frames are the worst case: every shift agrees perfectly.
        // Accepting would produce a zero-height crop of nothing.
        val flat = flatFrame(width = 720, rows = 900)
        val m = OverlapMatcher().match(flat, flat.copy())
        assertFalse("two blank frames must not be accepted", m.accepted)
        assertTrue(
            "must name a real cause, got ${m.reason}",
            m.reason == "low_texture_unreliable" || m.reason == "frames_identical",
        )
    }

    // ========================================================== 4. truncation burn-in
    //
    // The 5-screen cap is irreversible, so the marker must be IN THE PIXELS. A log
    // line or a UI banner does not survive being saved, shared and re-opened.

    @Test
    fun `the truncation marker is burned into the image, not merely reported`() {
        val bar = TruncationMarker.paint(1080, contentRows = 5000, text = "TRUNCATED AT 5 SCREENS")
        assertEquals("marker height is part of the contract", TruncationMarker.HEIGHT, bar.rows)
        assertEquals(1080, bar.width)
        assertEquals(1080 * TruncationMarker.HEIGHT, bar.data.size)

        // Real pixels: at least one black row (the separating rule) and some black
        // glyph pixels below it. An "all white" bar would be an invisible marker.
        val ruleRow = 0
        val ruleBlack = (0 until bar.width).count { (bar.data[ruleRow * bar.width + it].toInt() and 0xFF) == 0 }
        assertEquals("the top rule must span the full width", bar.width, ruleBlack)

        var glyphBlack = 0
        for (y in 3 until bar.rows) {
            for (x in 0 until bar.width) {
                if ((bar.data[y * bar.width + x].toInt() and 0xFF) == 0) glyphBlack++
            }
        }
        assertTrue("the bar must contain rendered text, found $glyphBlack dark px", glyphBlack > 100)
    }

    @Test
    fun `a truncated composition is taller by exactly the marker and reports it`() {
        // The property that matters downstream: truncation is visible both in the
        // flag AND in the geometry. A flag alone can be dropped by a caller.
        val f = SyntheticTweets.build(
            SyntheticTweets.Variant.CLEAN_TEXT, seed, step = 400, screens = 6,
        )
        val ranges = f.screens.map { KeepRange.FULL }
        val out = TolerantStitcher().stitch(
            frames = f.screens,
            ranges = ranges,
            maxScreens = PostSession.MAX_SCREENS,
        )
        assertTrue("6 captures over a 5-screen cap must mark", out.flags.truncated)
        assertTrue("marker rows must have been added", out.markerRows > 0)

        // Compare against the same five screens with no truncation.
        val five = f.screens.take(PostSession.MAX_SCREENS)
        val unmarked = TolerantStitcher().stitch(
            frames = five,
            ranges = five.map { KeepRange.FULL },
            maxScreens = PostSession.MAX_SCREENS,
            forceTruncated = false,
            markerText = "",
        )
        assertFalse("exactly 5 screens with no evidence must not mark", unmarked.flags.truncated)
        assertEquals(
            "the marked result must be taller by exactly the marker",
            unmarked.stitched.height + out.markerRows,
            out.stitched.height,
        )
    }

    // ================================================================== empty input
    //
    // Negative control from the acceptance list: 0 or 1 frame must be a clear error,
    // never an exception from inside the algorithm or a silent empty result.

    @Test
    fun `an empty input is rejected rather than crashing`() {
        try {
            TolerantStitcher().stitch(frames = emptyList(), ranges = emptyList())
            fail("an empty input must be rejected")
        } catch (e: IllegalArgumentException) {
            assertNotNull("the message must explain the requirement", e.message)
            assertTrue(
                "the message should name the frames: ${e.message}",
                e.message!!.contains("frame", ignoreCase = true),
            )
        }
    }

    @Test
    fun `a single frame is rejected with a specific exception`() {
        // A one-frame "stitch" is a re-encode pretending to be a stitcher: with no
        // pair there is no seam, and returning the frame unchanged let a caller
        // mistake it for a successful multi-screen composition. The engine now
        // enforces the product rule (at least 2 screenshots).
        val one = fixture(SyntheticTweets.Variant.CLEAN_TEXT).screens.take(1)
        try {
            TolerantStitcher().stitch(frames = one, ranges = one.map { KeepRange.FULL })
            fail("a single frame must be rejected: there is no pair to align")
        } catch (e: IllegalArgumentException) {
            assertEquals(
                "the message must name the requirement exactly",
                "Need at least 2 frames to stitch",
                e.message,
            )
        }
    }

    @Test
    fun `PostSession still ACCEPTS a single shot -- recorded gap, not fixed`() {
        // MEASURED. TolerantStitcher now rejects one frame, but PostSession is a
        // SEPARATE path: it goes through LongComposer and validates only
        // `shots.isNotEmpty()`, so a single shot still returns an image.
        //
        // This is recorded rather than fixed because the batch that authorised the
        // min-frames guard named TolerantStitcher specifically, and PostSession is
        // the shipping entry point -- a behaviour change there deserves its own
        // decision (the picker already enforces ContractKeys.MIN_IMAGES = 2).
        // Pinning it means the inconsistency cannot drift silently.
        val one = fixture(SyntheticTweets.Variant.CLEAN_TEXT).screens.take(1)
        val out = PostSession.stitch(
            shots = one.mapIndexed { i, f -> Shot("s$i", f, i.toLong(), "shot$i") },
        )
        assertEquals("one shot yields no matches", 0, out.matches.size)
        assertEquals("output equals the single input", one[0].height, out.stitched!!.height)
        assertFalse("and it is not marked truncated", out.truncated)
    }

    @Test
    fun `a range list that disagrees with the frame count is rejected`() {
        // Mismatched list lengths would index out of bounds or silently skip a
        // screen; both produce a wrong image rather than an error.
        val two = fixture(SyntheticTweets.Variant.CLEAN_TEXT).screens.take(2)
        try {
            TolerantStitcher().stitch(frames = two, ranges = listOf(KeepRange.FULL))
            fail("mismatched ranges must be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "the message must mention the mismatch: ${e.message}",
                e.message!!.contains("range", ignoreCase = true),
            )
        }
    }

    /** A featureless frame: no horizontal edges, so nothing can be aligned on. */
    private fun flatFrame(width: Int, rows: Int): Frame =
        Frame(width, rows, ByteArray(width * rows) { 120.toByte() })
}
