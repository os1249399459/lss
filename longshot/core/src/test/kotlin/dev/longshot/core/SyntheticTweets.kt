package dev.longshot.core

/**
 * Deterministic synthetic tweet-detail pages for the matching harness.
 *
 * The harness is the calibration authority for every threshold the matcher freezes,
 * so it cannot be hand-made PNGs committed to the repo: it has to be seeded,
 * reproducible byte-for-byte, and able to produce a page whose ground-truth offset
 * is known rather than measured.
 *
 * A "page" is a tall grayscale image. A fixture is the page sliced into overlapping
 * screens at a known step, so `trueOffsetPx` is `step` by construction.
 *
 * All rendering is integer arithmetic on a [java.util.Random] seeded per variant, so
 * two runs of the same seed produce identical bytes on any JVM.
 */
object SyntheticTweets {

    /** The eight variants the acceptance list requires. */
    enum class Variant(val tag: String, val note: String) {
        /** Body text only: the easy case both strategies must nail. */
        CLEAN_TEXT("a", "clean text, no images"),

        /** Large photo blocks between text: little row structure inside a photo. */
        IMAGE_HEAVY("b", "image-heavy, low row structure"),

        /** A nested screenshot: re-rendered sub-pixel, 2D cannot lock on. */
        NESTED_QUOTE("c", "nested screenshot / quoted post, 2D-hostile"),

        /** The same screen twice: must classify as duplicate, never as a seam. */
        NEAR_DUPLICATE("d", "near-duplicate pair, shift 0-2 px"),

        /** No shared content at all: a screen was skipped while scrolling. */
        ZERO_OVERLAP("e", "zero overlap, a screen is missing"),

        /** Clean content with rendering jitter: both strategies must survive. */
        JITTER("f", "clean content with +/-2 px horizontal jitter and noise"),

        /**
         * Competing peaks of SIMILAR score.
         *
         * Not "high MAE" — a high-MAE region with one clear peak belongs to the
         * fallback path, not here. This variant repeats an identical block so several
         * shifts score almost equally, which is what `unreliable` means.
         */
        AMBIGUOUS("g", "repetitive identical rows, competing peaks"),

        /**
         * Overlap exists but is below MIN_OVERLAP_RATIO.
         *
         * Without this the `insufficient_overlap` key would have no fixture that can
         * produce it, making it a second empty entry in the contract table.
         */
        INSUFFICIENT("h", "non-zero overlap below the minimum ratio"),

        /**
         * INTENDED as genuinely 2D-hostile: image blocks dominate, text is sparse.
         *
         * STATUS: NOT YET QUALIFYING. Measured on seed 20251128, step 400, the 2D path
         * still recovers the offset exactly (MAE 0.00). The attempt to make 2D fail by
         * making the blocks periodic along y also failed: a 130-row text strip inside a
         * 1200-row screen is enough signal for MAE to lock on, because the strip's
         * period (780) does not divide the 400-row step, so it identifies the shift
         * uniquely.
         *
         * Recorded rather than forced: twisting the fixture until 2D breaks would test
         * a situation no real screenshot produces. The fallback therefore still has no
         * synthetic coverage, and that gap is open pending a ruling.
         */
        C2_HOSTILE("c2", "image-heavy; 2D still succeeds (not yet a 2D-hostile fixture)"),

        /**
         * Real overlap whose shared region is pure background (Ruling 8.2).
         *
         * Two distinct text blocks separated by a large blank band, with the slice
         * step chosen so the OVERLAP falls entirely inside the blank band. Every
         * position in the window then matches perfectly, so there is no prominent
         * peak, yet the content genuinely exists -- the position is simply
         * unresolvable. Must classify `unreliable`, NOT `no_overlap`: telling the user
         * to re-shoot with overlap would be wrong, the overlap is not missing.
         */
        BLANK_OVERLAP("i", "real overlap that lies in a blank band"),

        /**
         * Sparse content with a small drift (Ruling 15.5.1).
         *
         * A mostly-white page with a little text. Its masked residual stays small in
         * absolute terms even when unrelated, which is the case that kills any
         * "flat + low MAE => no_overlap" band: this pair is a GENUINE match and must
         * be accepted.
         */
        SPARSE("j", "sparse content, mostly background"),

        /**
         * Unrelated pages under drift (Ruling 15.5.2 / 14.5).
         *
         * Two different pages, one rendered with horizontal drift. Expected: blocking.
         * If it false-accepts, that is documented, not tuned away.
         */
        CONTAMINATED_UNRELATED("k", "unrelated pages, one drifted"),

        /**
         * A single speck of ink (Ruling 16.2 zero-degeneracy probe).
         *
         * Content mass is one pixel cluster. No statistic may turn this into a
         * confident verdict in either direction; the expected outcome is
         * `unreliable` (uninformative), and it pulls OPPOSITE to variant (j), whose
         * sparse-but-real content must be accepted. Both probes bind any future
         * minimum-content-mass design.
         */
        SPECK("l", "one speck of ink, no usable content"),
    }

    /** Ground truth for one pair of adjacent screens. */
    data class PairTruth(
        /** Index of the LATER screen in the slice order (1-based, matching PairResult). */
        val pairIndex: Int,
        /** Rows the content moved between the two screens: the answer to reproduce. */
        val trueOffsetPx: Int,
        val variantTag: String,
    )

    /** One fixture: the sliced screens plus the offsets that produced them. */
    data class Fixture(
        val name: String,
        val variant: Variant,
        val screens: List<Frame>,
        val pairs: List<PairTruth>,
        /** True when the pages were rendered twice (light/dark) for crop tests. */
        val themed: Boolean = false,
    ) {
        /**
         * Manifest line per pair, the form the harness asserts against.
         *
         * Tests read offsets from here, never from a literal, so a generator change
         * cannot silently disagree with an assertion.
         */
        fun manifestLines(): List<String> = pairs.map {
            "pair=${it.pairIndex} offset=${it.trueOffsetPx} variant=${it.variantTag}"
        }
    }

    /** Page dimensions used for every fixture, so screens are interchangeable. */
    const val WIDTH = 720

    /** Rows in one captured screen, pinned chrome included. */
    const val SCREEN_ROWS = 1200

    /**
     * Pinned chrome painted onto every screen, OVER the content.
     *
     * 120 top / 169 bottom, matching the real X capture measured on the device (status
     * bar plus header, and the 169-row navigation bar). Both are identical across
     * screens so ChromeDetector can see them as pinned.
     *
     * The bars are OVERLAID, as they are on a device: the screen is still
     * [SCREEN_ROWS] tall and chrome replaces the content rows it covers. A real capture
     * behaves this way -- nobody gets 289 extra rows of scrollable page back just because
     * the status bar is drawn on top -- so cropping leaves [matchableRows] rows to match.
     */
    const val TOP_BAR_ROWS = 120
    const val BOTTOM_BAR_ROWS = 169

    /** Total rows in one captured frame. */
    const val FRAME_ROWS = SCREEN_ROWS

    /** Rows of content left once the pinned chrome is removed: 911. */
    const val MATCHABLE_ROWS = SCREEN_ROWS - TOP_BAR_ROWS - BOTTOM_BAR_ROWS

    /**
     * Builds one fixture.
     *
     * @param step rows between consecutive captures; this IS the ground truth
     * @param screens how many screens to slice
     * @param dark render on a dark background (the app has both themes)
     */
    fun build(
        variant: Variant,
        seed: Long,
        step: Int,
        screens: Int = 3,
        dark: Boolean = true,
    ): Fixture {
        require(step > 0) { "step must be positive" }
        require(screens >= 2) { "need at least two screens" }
        // Variant (i) is about a SINGLE blank overlap. A third screen at step 600 lands
        // back on a text phase, producing a 1-row plateau that matches correctly and is
        // not what this variant tests. Two screens keeps the fixture honest.
        val effectiveScreens = if (variant == Variant.BLANK_OVERLAP) 2 else screens
        val page = when (variant) {
            Variant.CLEAN_TEXT -> textPage(seed, dark)
            Variant.IMAGE_HEAVY -> imageHeavyPage(seed, dark)
            Variant.NESTED_QUOTE -> nestedQuotePage(seed, dark)
            Variant.NEAR_DUPLICATE -> textPage(seed, dark)
            Variant.ZERO_OVERLAP -> textPage(seed, dark)
            Variant.JITTER -> textPage(seed, dark)
            Variant.AMBIGUOUS -> repetitivePage(seed, dark)
            Variant.INSUFFICIENT -> textPage(seed, dark)
            Variant.C2_HOSTILE -> hostilePage(seed, dark)
            Variant.BLANK_OVERLAP -> blankBandPage(seed, dark)
            Variant.SPARSE -> sparsePage(seed, dark)
            Variant.CONTAMINATED_UNRELATED -> textPage(seed, dark)
            Variant.SPECK -> speckPage(dark)
        }

        // One table of slice offsets, used for BOTH the frames and the ground truth.
        // Computing them twice was the first version and the two copies disagreed for
        // the duplicate/zero-overlap variants, which is exactly the kind of drift a
        // harness must not have.
        //
        // GEOMETRY BUDGET: after cropping the pinned chrome only [MATCHABLE_ROWS] = 911
        // rows are scorable, so any variant whose truth offset must be SCORED has to stay
        // inside that window. The three that live there deliberately:
        //   (i) BLANK_OVERLAP / (j) SPARSE / (k) CONTAMINATED_UNRELATED -> step 600.
        // (e) ZERO_OVERLAP cannot: "no shared rows" is the whole point of the variant, and
        // a truth below 911 would GIVE it shared rows. It therefore keeps the two-screen
        // jump and is exercised through the matcher, which sees the raw frames and is
        // supposed to refuse them -- not through IdentityScore, which cannot even be
        // evaluated past the content height. (h) INSUFFICIENT is the same shape: its 1140
        // step is what makes the overlap sub-minimum.)
        val offsets = IntArray(effectiveScreens) { i ->
            when (variant) {
                // Overlap must land under what [CoreConfig.overlapMin] allows, so this
                // variant ignores the caller's step: 1140 of 1200 rows leaves 60, which
                // is below the 96-row floor and is the only way to reach
                // `insufficient_overlap` at all.
                Variant.INSUFFICIENT -> i * (SCREEN_ROWS - 60)
                // Overlap inside the blank band, but each screen still carries its own
                // text: screen 0 covers 1700..2900 (text above, blank below), screen 1
                // covers 2300..3500. Shared rows 2300..2900 are pure paper, while each
                // screen has unique content outside the overlap.
                // Text block 0..500, blank 500..1200. Step 600 puts screen 1's text
                // block at 600..1100: the 600 shared rows (600..1200) are blank in
                // both, while the frames differ by where the text sits.
                Variant.BLANK_OVERLAP -> i * 600
                Variant.SPARSE -> i * 600
                // Unrelated: each screen from its own page, one drifted.
                Variant.CONTAMINATED_UNRELATED -> i * 600
                Variant.SPECK -> i * 600
                // Screen 1 and 2 are the SAME window: offset delta 0.
                Variant.NEAR_DUPLICATE -> if (i <= 1) 0 else step
                // Jump a whole screen plus a screen of content: no shared rows.
                Variant.ZERO_OVERLAP -> i * SCREEN_ROWS * 2
                else -> i * step
            }
        }

        val frames = offsets.mapIndexed { i, offset ->
            if (variant == Variant.CONTAMINATED_UNRELATED) {
                // Two different pages; the second one carried a 4 px horizontal drift.
                val own = textPage(seed + i * 1000L, dark)
                val f = slice(own, offset)
                if (i == 1) shiftHorizontally(f, driftPx = 4) else f
            } else if (variant == Variant.SPARSE) {
                slice(sparsePage(seed, dark), offset)
            } else if (variant == Variant.ZERO_OVERLAP) {
                // A missing screen means DIFFERENT content, not the same page sampled
                // far away. Slicing one self-similar text page produced pairs whose
                // claimed overlap genuinely matched (pixel MAE 3.19), so the earlier
                // "false accept" was really a correct match of similar text.
                slice(textPage(seed + i * 1000L, dark), offset)
            } else {
                slice(page, offset)
            }
        }
        val pairs = (1 until effectiveScreens).map { i ->
            PairTruth(
                pairIndex = i,
                trueOffsetPx = offsets[i] - offsets[i - 1],
                variantTag = variant.tag,
            )
        }

        return Fixture(
            name = "${variant.tag}_${variant.name.lowercase()}_seed${seed}" +
                if (dark) "_dark" else "_light",
            variant = variant,
            screens = frames,
            pairs = pairs,
            themed = variant in setOf(Variant.CLEAN_TEXT, Variant.IMAGE_HEAVY),
        )
    }

    /** Renders the light/dark pair for the variants that exercise cropping. */
    fun buildThemePair(variant: Variant, seed: Long, step: Int): List<Fixture> =
        listOf(build(variant, seed, step, dark = true), build(variant, seed, step, dark = false))

    // ------------------------------------------------------------------ pages

    private fun inkOf(dark: Boolean): Int = if (dark) 28 else 232
    private fun paperOf(dark: Boolean): Int = if (dark) 14 else 246

    /** Body text: glyph-scale strokes, so row structure exists at every row. */
    private fun textPage(seed: Long, dark: Boolean, rows: Int = 9000): IntArray {
        val page = IntArray(WIDTH * rows) { paperOf(dark) }
        fillGlyphs(page, rows, java.util.Random(seed), inkOf(dark))
        return page
    }

    /**
     * Draws body text into [page], which is [rows] tall.
     *
     * Shared by the text page and the repeated-card page: the repetitive fixture needs
     * REAL glyph density, because an identical block drawn with sparse strokes falls
     * under the texture gate and tests nothing.
     */
    private fun fillGlyphs(page: IntArray, rows: Int, rnd: java.util.Random, ink: Int) {
        var y = 40
        while (y < rows - 60) {
            val lineHeight = 22 + rnd.nextInt(9)
            var x = 24 + rnd.nextInt(20)
            val lineEnd = WIDTH - 40 - rnd.nextInt(60)
            while (x < lineEnd) {
                // A word: several strokes with gaps, which is what gives a row its
                // horizontal variance profile something to measure.
                val wordEnd = minOf(x + 30 + rnd.nextInt(70), lineEnd)
                while (x < wordEnd) {
                    // Stroke/gap of 1-3 px, as rendered glyph edges are: a wider
                    // stroke lowers the horizontal edge energy below the texture gate
                    // and the page stops looking like text to the matcher at all.
                    val stroke = 1 + rnd.nextInt(3)
                    val top = y + rnd.nextInt(4)
                    val bottom = y + lineHeight - 6 + rnd.nextInt(4)
                    for (yy in top..bottom) {
                        if (yy >= rows) break
                        val base = yy * WIDTH
                        for (xx in x until minOf(x + stroke, wordEnd)) {
                            page[base + xx] = ink
                        }
                    }
                    x += stroke + 1 + rnd.nextInt(3)
                }
                x += 8 + rnd.nextInt(10)
            }
            y += lineHeight + 12 + rnd.nextInt(8)
        }
    }

    /** Text with large photo blocks that carry gradient but almost no row detail. */
    private fun imageHeavyPage(seed: Long, dark: Boolean, rows: Int = 9000): IntArray {
        val rnd = java.util.Random(seed)
        val page = textPage(seed, dark, rows)
        var top = 800
        while (top + 900 < rows) {
            val height = 600 + rnd.nextInt(300)
            val left = 40
            val right = WIDTH - 40
            for (y in top until minOf(top + height, rows)) {
                // A photo: a slow vertical gradient with a hint of texture. Row means
                // vary, pixel detail inside a row does not.
                val base = 40 + ((y - top) * 120 / height)
                for (x in left until right) {
                    val texture = if ((x * 7 + y * 13) % 97 < 12) 18 else 0
                    page[y * WIDTH + x] = (base + texture).coerceIn(0, 255)
                }
            }
            top += height + 400
        }
        return page
    }

    /**
     * A nested screenshot: a block that is itself a scaled capture.
     *
     * Drawn as dense unrelated texture, so it is alignable by row variance but not by
     * pixel matching once the harness applies its sub-pixel re-render.
     */
    private fun nestedQuotePage(seed: Long, dark: Boolean, rows: Int = 9000): IntArray {
        val rnd = java.util.Random(seed)
        val page = textPage(seed, dark, rows)
        var top = 500
        while (top + 1200 < rows) {
            for (y in top until top + 1100) {
                for (x in 60 until WIDTH - 60) {
                    // Dense, pseudo-random, high-frequency: hostile to MAE, friendly
                    // to a variance profile.
                    page[y * WIDTH + x] = 30 + rnd.nextInt(200)
                }
            }
            // A visible frame around the nested capture.
            for (x in 50 until WIDTH - 50) {
                page[top * WIDTH + x] = 240
                page[(top + 1100) * WIDTH + x] = 240
            }
            top += 1600
        }
        return page
    }

    /**
     * Periodic content: an identical reply card repeated at a fixed pitch.
     *
     * This is the real-world shape that produces competing correlation peaks, so it is
     * the honest way to build the `unreliable` fixture. The pitch is chosen so a
     * one-period shift scores almost as well as the true one.
     */
    private fun repetitivePage(seed: Long, dark: Boolean, rows: Int = 9000): IntArray {
        val pitch = 300
        // One card, drawn once with the normal glyph renderer, then repeated verbatim.
        // Identical rows are the whole point: several shifts then score almost equally,
        // which is what `unreliable` is defined to mean.
        val card = IntArray(pitch * WIDTH) { paperOf(dark) }
        // Drawn twice at different phases so most rows carry strokes. Note it is NOT
        // pushed above the texture gate: a 300-row card repeated verbatim genuinely
        // has less horizontal edge energy than flowing text (measured 1.80 vs 2.52),
        // and that low texture is part of why this content is ambiguous in the first
        // place. Foisting it over the gate would test a different situation.
        fillGlyphs(card, pitch, java.util.Random(seed), inkOf(dark))
        fillGlyphs(card, pitch, java.util.Random(seed + 1), inkOf(dark))

        // Add WITHIN-ROW texture on top. Edge energy is measured across x, so this
        // raises it without touching the vertical repetition that makes the variant
        // ambiguous -- the two properties are independent. Stacking more glyph passes
        // did the opposite: it overdrew earlier strokes and LOWERED the energy.
        val texture = IntArray(WIDTH) { x ->
            // Deterministic and x-only, so every repetition of the card is identical.
            if ((x * 37) % 11 < 5) -12 else 10
        }
        val page = IntArray(WIDTH * rows)
        for (y in 0 until rows) {
            val src = (y % pitch) * WIDTH
            val dst = y * WIDTH
            for (x in 0 until WIDTH) {
                page[dst + x] = (card[src + x] + texture[x]).coerceIn(0, 255)
            }
        }
        return page
    }

    /**
     * Almost entirely one solid block, with a thin text strip.
     *
     * The block's rows are byte-identical on purpose: MAE over such a region is the
     * same at every shift inside it, so the 2D landscape is flat there and only the
     * narrow text strip carries information. Whether 2D can still find the peak
     * through that strip is asserted by the fixture's own validity test rather than
     * assumed.
     */
    private fun hostilePage(seed: Long, dark: Boolean, rows: Int = 9000): IntArray {
        val page = IntArray(WIDTH * rows) { if (dark) 24 else 238 }
        // A solid photo-like block covering most of every screen. Slight vertical
        // gradient so it is not literally uniform, but identical along x.
        var top = 0
        while (top < rows) {
            val height = minOf(900, rows - top)
            val period = 260
            for (y in top until top + height) {
                // Periodic along y AND with within-row texture: MAE then finds the
                // same score every `period` rows, so there is no single peak, while
                // the block still clears the texture gate.
                val phase = (y - top) % period
                val v = 40 + (phase * 40 / period)
                for (x in 20 until WIDTH - 20) {
                    val t = if ((x * 37) % 13 < 6) -14 else 12
                    page[y * WIDTH + x] = (v + t).coerceIn(0, 255)
                }
            }
            top += height
        }
        // A thin strip of real text every 780 rows: the only distinguishable content.
        val strip = 130
        var y0 = 300
        while (y0 + strip < rows) {
            val band = IntArray(WIDTH * strip) { if (dark) 24 else 238 }
            fillGlyphs(band, strip, java.util.Random(seed + y0), inkOf(dark))
            System.arraycopy(band, 0, page, y0 * WIDTH, WIDTH * strip)
            y0 += 780
        }
        return page
    }

    /**
     * Frame 1 = text then background; frame 2 = background then text (Ruling 9.1).
     *
     * The SHARED region is pure background, but each FRAME carries half a screen of
     * dense text, so the whole-frame edge-energy gate passes. This is a real shape: a
     * chapter boundary where one capture ends in whitespace and the next begins in it.
     *
     * The earlier attempt wrongly demanded the whole FRAME be blank, which made the
     * texture gate and the pixel-exactness requirement fight over the same pixels.
     */
    private fun blankBandPage(seed: Long, dark: Boolean, rows: Int = 9000): IntArray {
        val paper = paperOf(dark)
        val page = IntArray(WIDTH * rows) { paper }
        // Alternate: text block (500 rows), blank block (700 rows), moving down.
        val textRows = 500
        val blankRows = 700
        val pitch = textRows + blankRows
        val ink = inkOf(dark)
        var y0 = 0
        var k = 0L
        while (y0 < rows) {
            val rnd = java.util.Random(seed + k++)
            val block = IntArray(WIDTH * textRows) { paper }
            // Dense glyph rows with a 2-3 px stroke/gap: the text half must clear the
            // whole-frame texture gate on its own, since the other half is blank.
            for (y in 0 until textRows) {
                var x = 12 + rnd.nextInt(10)
                val end = WIDTH - 12 - rnd.nextInt(10)
                while (x < end) {
                    val run = 1 + rnd.nextInt(3)
                    for (xx in x until minOf(x + run, end)) block[y * WIDTH + xx] = ink
                    x += run + 1 + rnd.nextInt(2)
                }
            }
            val copy = minOf(textRows, rows - y0)
            System.arraycopy(block, 0, page, y0 * WIDTH, WIDTH * copy)
            y0 += pitch
        }
        return page
    }

    /** A page that is ~92% background with a few short text rows. */
    private fun sparsePage(seed: Long, dark: Boolean, rows: Int = 9000): IntArray {
        val paper = paperOf(dark)
        val page = IntArray(WIDTH * rows) { paper }
        val ink = inkOf(dark)
        val rnd = java.util.Random(seed)
        // One small text cluster every 1400 rows: content exists, but sparsely.
        var y0 = 300
        var k = 0L
        while (y0 + 120 < rows) {
            val block = IntArray(WIDTH * 120) { paper }
            for (y in 0 until 120) {
                var x = 60 + rnd.nextInt(30)
                while (x < 260) {
                    val run = 1 + rnd.nextInt(3)
                    for (xx in x until minOf(x + run, 260)) block[y * WIDTH + xx] = ink
                    x += run + 1 + rnd.nextInt(2)
                }
            }
            System.arraycopy(block, 0, page, y0 * WIDTH, WIDTH * 120)
            y0 += 1400
            k++
        }
        return page
    }

    /** A page whose only content is one small cluster of ink, repeated sparsely. */
    private fun speckPage(dark: Boolean, rows: Int = 9000): IntArray {
        val paper = paperOf(dark)
        val page = IntArray(WIDTH * rows) { paper }
        // One 3x3 speck per screen-height of paper: content exists but carries no
        // structure a matcher could use.
        var y = 400
        while (y + 3 < rows) {
            for (yy in y until y + 3) for (xx in 200 until 203) page[yy * WIDTH + xx] = inkOf(dark)
            y += SCREEN_ROWS
        }
        return page
    }

    /** Shifts a frame horizontally by [driftPx], clamping at the edge. */
    private fun shiftHorizontally(f: Frame, driftPx: Int): Frame {
        val out = ByteArray(f.width * f.height)
        for (y in 0 until f.height) {
            for (x in 0 until f.width) {
                val sx = (x + driftPx).coerceIn(0, f.width - 1)
                out[y * f.width + x] = f.data[y * f.width + sx]
            }
        }
        return Frame(f.width, f.height, out)
    }

    /**
     * Cuts one screen out of a page, then paints the PINNED chrome over it.
     *
     * Real captures always show a status bar at the top and a navigation/reply bar at
     * the bottom, and neither moves when the page scrolls. Fixtures that omitted them
     * could not exercise ChromeDetector at all: it needs rows that are identical across
     * every screen, and without pinned bars it correctly reports zero.
     *
     * Only [MATCHABLE_ROWS] of content survive the crop. Fixtures whose truth offset
     * exceeds that are no longer scorable after cropping, so their steps must stay
     * inside the window (see the offsets table in [build]).
     */
    private fun slice(page: IntArray, offset: Int): Frame {
        val rows = page.size / WIDTH
        val data = ByteArray(WIDTH * FRAME_ROWS)
        for (y in 0 until SCREEN_ROWS) {
            val sy = (offset + y).coerceIn(0, rows - 1)
            val dst = y * WIDTH
            val src = sy * WIDTH
            for (x in 0 until WIDTH) {
                data[dst + x] = page[src + x].toByte()
            }
        }
        paintChrome(data)
        return Frame(WIDTH, FRAME_ROWS, data)
    }

    /**
     * Draws the pinned top and bottom bars into one screen.
     *
     * Deliberately identical on every screen (same pattern, same luma), which is what
     * makes them detectable as pinned. The pattern carries edges so it is not mistaken
     * for blank content, and it is unlike the page text so it cannot be confused with
     * scrolling content either.
     */
    private fun paintChrome(data: ByteArray) {
        if (TOP_BAR_ROWS > 0) {
            for (y in 0 until TOP_BAR_ROWS) {
                val base = y * WIDTH
                for (x in 0 until WIDTH) {
                    // A bar: platen background with a few fixed glyph-like marks.
                    val mark = (x % 120 < 6) || (x % 240 in 100..160)
                    data[base + x] = if (mark) 210.toByte() else 40.toByte()
                }
            }
        }
        if (BOTTOM_BAR_ROWS > 0) {
            val start = FRAME_ROWS - BOTTOM_BAR_ROWS
            for (y in start until FRAME_ROWS) {
                val base = y * WIDTH
                for (x in 0 until WIDTH) {
                    val mark = (y - start) % 40 < 8 && x % 90 < 40
                    data[base + x] = if (mark) 190.toByte() else 30.toByte()
                }
            }
        }
    }
}
