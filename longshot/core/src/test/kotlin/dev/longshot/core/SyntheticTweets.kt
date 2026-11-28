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
    const val SCREEN_ROWS = 1200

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
        val page = when (variant) {
            Variant.CLEAN_TEXT -> textPage(seed, dark)
            Variant.IMAGE_HEAVY -> imageHeavyPage(seed, dark)
            Variant.NESTED_QUOTE -> nestedQuotePage(seed, dark)
            Variant.NEAR_DUPLICATE -> textPage(seed, dark)
            Variant.ZERO_OVERLAP -> textPage(seed, dark)
            Variant.JITTER -> textPage(seed, dark)
            Variant.AMBIGUOUS -> repetitivePage(seed, dark)
            Variant.INSUFFICIENT -> textPage(seed, dark)
        }

        // One table of slice offsets, used for BOTH the frames and the ground truth.
        // Computing them twice was the first version and the two copies disagreed for
        // the duplicate/zero-overlap variants, which is exactly the kind of drift a
        // harness must not have.
        val offsets = IntArray(screens) { i ->
            when (variant) {
                // Overlap must land under what [CoreConfig.overlapMin] allows, so this
                // variant ignores the caller's step: 1140 of 1200 rows leaves 60, which
                // is below the 96-row floor and is the only way to reach
                // `insufficient_overlap` at all.
                Variant.INSUFFICIENT -> i * (SCREEN_ROWS - 60)
                // Screen 1 and 2 are the SAME window: offset delta 0.
                Variant.NEAR_DUPLICATE -> if (i <= 1) 0 else step
                // Jump a whole screen plus a screen of content: no shared rows.
                Variant.ZERO_OVERLAP -> i * SCREEN_ROWS * 2
                else -> i * step
            }
        }

        val frames = offsets.map { slice(page, it) }
        val pairs = (1 until screens).map { i ->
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

    /** Cuts one screen out of a page, clamping at the end. */
    private fun slice(page: IntArray, offset: Int): Frame {
        val rows = page.size / WIDTH
        val data = ByteArray(WIDTH * SCREEN_ROWS)
        for (y in 0 until SCREEN_ROWS) {
            val sy = (offset + y).coerceIn(0, rows - 1)
            for (x in 0 until WIDTH) {
                data[y * WIDTH + x] = page[sy * WIDTH + x].toByte()
            }
        }
        return Frame(WIDTH, SCREEN_ROWS, data)
    }
}
