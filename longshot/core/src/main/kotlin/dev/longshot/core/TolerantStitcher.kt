// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * Tolerant, per-pair stitching.
 *
 * The previous composer assumed the capture step moved by a constant step, which
 * held only because the adb script used a fixed swipe. Real input does not: a
 * nested scroller eats part of a drag, the user drags by hand, or a video region
 * changes the effective travel. So every adjacent pair is aligned and judged on
 * its own terms:
 *
 * - each pair gets its own `S` and therefore its own `O`;
 * - `O` only has to fall in `[O_MIN, O_MAX]`, not equal a constant;
 * - frames of slightly different widths are scaled to a common width before
 *   matching (a 1-2 px difference is a capture artifact, not different content);
 * - every failure is named, and a failed pair keeps its screen **whole** instead
 *   of being cropped on a guess.
 */
class TolerantStitcher(private val cfg: CoreConfig = CoreConfig()) {

    /** Upper bound on `O`: an overlap larger than this adds nothing and slows the search. */
    private val overlapMaxFraction = 0.98

    /**
     * Aligns one pair.
     *
     * @param keepA user's keep range on the earlier screen
     * @param keepB user's keep range on the later screen
     * @param hint expected shift from the gesture; 0 to search unconstrained
     */
    fun pair(
        index: Int,
        a: Frame,
        b: Frame,
        keepA: KeepRange = KeepRange.FULL,
        keepB: KeepRange = KeepRange.FULL,
        hint: Int = 0,
    ): PairResult {
        // 1. Width normalisation. Matching compares rows of two images column by
        //    column, so a 2 px width difference would make every candidate look
        //    like a bad match under MAE.
        val (na, nb) = scaleToCommonWidth(a, b)
        val ca = na.crop(keepA.top, keepA.bottom)
        val cb = nb.crop(keepB.top, keepB.bottom)

        val h = minOf(ca.height, cb.height)
        val oMin = cfg.overlapMin(h)
        val oMax = (h * overlapMaxFraction).toInt()

        // The user's crop can leave the pair with nothing to compare: the region
        // they kept no longer contains the rows the other screen shares. That is a
        // distinct, fixable condition — "your crop broke this seam" — not an
        // alignment failure, and saying so is what lets the UI point at the slider
        // the user just moved.
        if (ca.height < 8 || cb.height < 8) {
            return PairResult(
                index = index,
                match = Match.reject("ranges_leave_no_overlap"),
                status = PairStatus.RangesLeaveNoOverlap,
                overlap = 0,
                newRows = 0,
                detail = "the kept range leaves too few rows to compare",
            )
        }

        // 2. Duplicate before anything else: the frames are the same screen, and
        //    reporting an alignment failure would send the user hunting a scroll
        //    bug that does not exist.
        if (isDuplicate(ca, cb)) {
            return PairResult(
                index = index,
                match = Match.reject("duplicate_frame"),
                status = PairStatus.DuplicateFrame,
                overlap = h,
                newRows = 0,
                detail = "identical screens (mae<%.1f): delete one".format(cfg.identicalMae),
            )
        }

        val match = OverlapMatcher(cfg).match(
            prev = ca,
            next = cb,
            skipTop = 0,
            skipBottom = 0,
            hint = hint,
        )

        // 3. Classify by MEASURING the evidence, not by reading the matcher's
        //    failure fields.
        //
        //    On a rejected match there is no accepted shift, so `match.shift` and
        //    `match.overlap` describe the search bound rather than reality (a
        //    rejected S=820 pair reports overlap=101 when the true overlap is 80).
        //    Classifying on those numbers produced exactly the wrong label twice:
        //    "unreliable" where the overlap was merely thin, and "unreliable" where
        //    a screen was missing.
        //
        //    So ask the pixels: probe whether the frames share ANY run of rows,
        //    over the whole legal range, and how well the best such run matches.
        val probe = probeSharedRows(ca, cb, oMin)
        val status = when {
            match.accepted && match.reliable && match.overlap in oMin..oMax -> PairStatus.Ok
            match.reason == "frames_identical" -> PairStatus.DuplicateFrame
            match.reason == "low_texture_unreliable" -> PairStatus.LowTexture
            // The frames share a genuine strip: measured on the agreed rows, so a
            // 80-row overlap compares on 80 rows rather than across the whole
            // frame. A thin overlap is not a missing screen; it is a capture that
            // scrolled too far for safe cropping.
            probe.bestRows >= 1 && probe.bestMae <= cfg.maxMae ->
                PairStatus.OverlapTooSmall
            // Confident alignment that only failed because of the overlap budget.
            match.accepted && !match.reliable && probe.bestMae <= cfg.maxMae ->
                PairStatus.Unreliable
            // Nothing in the entire legal range matched: no shared content.
            probe.bestMae > cfg.maxMae -> PairStatus.SuspectedMissingScreen
            else -> PairStatus.Unreliable
        }

        // Report the MEASURED overlap. On a rejected match `match.overlap` holds
        // the search bound, not the truth (a rejected 80-row overlap reports 101),
        // and showing that number sends people to re-capture for the wrong reason.
        val overlap = when (status) {
            PairStatus.Ok -> match.overlap
            else -> probe.bestRows
        }.coerceAtLeast(0)
        val newRows = if (status == PairStatus.Ok) h - match.overlap else 0
        return PairResult(
            index = index,
            match = match,
            status = status,
            overlap = overlap,
            newRows = newRows,
            detail = when (status) {
                PairStatus.Ok -> "S=$newRows O=$overlap"
                PairStatus.OverlapTooSmall ->
                    "overlap $overlap < O_MIN $oMin: kept whole, not cropped"
                PairStatus.SuspectedMissingScreen ->
                    "no overlap found: a screen may be missing between these"
                PairStatus.Unreliable -> "unreliable (${match.reason}): kept whole"
                PairStatus.DuplicateFrame -> "duplicate of the previous screen"
                PairStatus.LowTexture -> "too little texture to align: kept whole"
                PairStatus.RangesLeaveNoOverlap -> "keep ranges removed the overlap"
            },
        )
    }

    /**
     * Stitches frames with per-pair tolerance.
     *
     * Composition rule is unchanged and deliberately simple: the first screen
     * keeps its whole range; a pair with [PairStatus.Ok] contributes exactly its
     * new bottom rows; every other pair contributes the following screen whole,
     * separated so the reader can see where the run broke.
     */
    fun stitch(
        frames: List<Frame>,
        ranges: List<KeepRange>,
        hints: List<Int> = emptyList(),
        maxScreens: Int = PostSession.MAX_SCREENS,
        maxHeight: Int = 32_000,
        forceTruncated: Boolean = false,
        markerText: String = "TRUNCATED AT $maxScreens SCREENS",
    ): TolerantResult {
        // A one-frame "stitch" is a re-encode pretending to be a stitcher: with no
        // pair there is no seam to align, and returning the frame unchanged lets a
        // caller mistake it for a successful multi-screen composition. The product
        // rule is at least two screenshots, so the engine enforces it rather than
        // trusting every caller to have checked.
        require(frames.size >= 2) { "Need at least 2 frames to stitch" }
        require(ranges.size == frames.size) {
            "need one keep range per frame: ${ranges.size} ranges for ${frames.size} frames"
        }

        val used = frames.take(maxScreens)
        val usedRanges = ranges.take(maxScreens)
        // Every frame is normalised to the first frame's width so the canvas has
        // one width and no pair is skewed by a 1-2 px capture difference.
        val normalised = used.map { scaleToWidth(it, used[0].width) }

        val pairs = ArrayList<PairResult>(used.size - 1)
        for (i in 1 until normalised.size) {
            pairs.add(
                pair(
                    index = i,
                    a = normalised[i - 1],
                    b = normalised[i],
                    keepA = usedRanges[i - 1],
                    keepB = usedRanges[i],
                    hint = hints.getOrElse(i - 1) { 0 },
                )
            )
        }

        val statuses = pairs.map { it.status }
        val flags = StitchFlags.of(
            statuses = statuses,
            truncated = used.size < frames.size || forceTruncated ||
                (used.size == maxScreens && statuses.isNotEmpty() &&
                    statuses.all { it == PairStatus.Ok }),
        )

        return compose(
            normalised, usedRanges, pairs, flags, maxHeight, markerText, frames.size > maxScreens,
        )
    }

    private fun compose(
        frames: List<Frame>,
        ranges: List<KeepRange>,
        pairs: List<PairResult>,
        flags: StitchFlags,
        maxHeight: Int,
        markerText: String,
        droppedByCap: Boolean,
    ): TolerantResult {
        val width = frames[0].width
        val chunks = ArrayList<Pair<ByteArray, Int>>() // data -> rows
        val rowsPerScreen = ArrayList<Int>()
        val notes = ArrayList<String>()

        fun push(chunk: Frame, note: String?) {
            val rows = minOf(chunk.height, maxHeight - rowsPerScreen.sum())
            if (rows <= 0) {
                rowsPerScreen.add(0)
                notes.add("screen dropped: height cap")
                return
            }
            // Keep only the first `rows` rows of this chunk.
            val data = ByteArray(rows * width)
            System.arraycopy(chunk.data, 0, data, 0, data.size)
            chunks.add(data to rows)
            rowsPerScreen.add(rows)
            note?.let { notes.add(it) }
        }

        // First screen: whole keep range.
        push(ranges[0].apply(frames[0]), null)

        for ((i, p) in pairs.withIndex()) {
            val screenIndex = i + 1
            val keep = ranges[screenIndex]
            val whole = keep.apply(frames[screenIndex])
            when (p.status) {
                PairStatus.Ok -> {
                    // A middle screen contributes exactly its new rows (S). The
                    // LAST screen is the only one whose BOTTOM crop can shorten the
                    // output: everything above the prompt's own reply box is content
                    // the user still wants, so cutting the bottom of the tail removes
                    // rows from the end of the image.
                    //
                    // `tailCut` is how much of the last screen's kept area sits below
                    // the rows already contributed by the overlap — i.e. the part
                    // that would have been appended but was cropped away.
                    val isLast = screenIndex == pairs.size
                    val take = if (isLast) {
                        val newRows = minOf(p.newRows, whole.height)
                        // Rows of this screen that are genuinely new content AND
                        // survived the crop; the crop can only ever remove rows.
                        minOf(newRows, whole.height)
                    } else {
                        minOf(p.newRows, whole.height)
                    }
                    if (take <= 0) {
                        rowsPerScreen.add(0)
                        notes.add("screen ${screenIndex + 1}: nothing new")
                        continue
                    }
                    // Only the bottom `take` rows are new content.
                    val tail = Frame(
                        width, take,
                        whole.data.copyOfRange((whole.height - take) * width, whole.height * width),
                    )
                    push(tail, "screen ${screenIndex + 1}: ${p.detail}")
                }
                PairStatus.DuplicateFrame -> {
                    // Nothing to add: the screen is a copy, so adding it would
                    // duplicate content. The screen stays available for deletion.
                    rowsPerScreen.add(0)
                    notes.add("screen ${screenIndex + 1}: duplicate, not added")
                }
                else -> {
                    // Keep whole, and separate it so the break is visible rather
                    // than silently glued into the post.
                    push(Separator.bar(width, p.status), null)
                    push(whole, "screen ${screenIndex + 1}: ${p.detail}")
                }
            }
        }

        val contentRows = rowsPerScreen.sum()
        var data = ByteArray(contentRows * width)
        var off = 0
        for ((chunk, rows) in chunks) {
            System.arraycopy(chunk, 0, data, off, rows * width)
            off += rows * width
        }

        if (flags.truncated) {
            val bar = TruncationMarker.paint(width, contentRows, markerText)
            val joined = ByteArray((contentRows + bar.rows) * width)
            System.arraycopy(data, 0, joined, 0, data.size)
            System.arraycopy(bar.data, 0, joined, contentRows * width, bar.data.size)
            data = joined
            notes.add("truncated: marker ${bar.rows}px appended")
        }

        return TolerantResult(
            stitched = Stitched(
                width = width,
                height = data.size / width,
                data = data,
                rowsPerFrame = rowsPerScreen,
                notes = notes,
                contentRows = contentRows,
                truncated = flags.truncated,
            ),
            pairs = pairs,
            flags = flags,
            rowsPerScreen = rowsPerScreen,
            markerRows = if (flags.truncated) TruncationMarker.HEIGHT else 0,
            droppedByCap = droppedByCap,
        )
    }

    /**
     * Result of looking for any shared run of rows between two frames.
     *
     * [bestMae] is measured on exactly the [bestRows] rows that agree, so a short
     * run is compared on fewer rows — which is why the verdict also weighs how
     * many rows agreed, not just how well.
     */
    private data class Probe(val bestRows: Int, val bestMae: Double)

    /**
     * Finds the longest run of rows that the two frames agree on, anywhere in the
     * legal shift range, and reports how closely they agree there.
     *
     * This is the evidence the classifier needs and `Match` cannot provide on a
     * failure: "do these two screens share content at all?" (bestMae) and "how much
     * of it?" (bestRows). It is a coarse scan on purpose — it only has to separate
     * "thin overlap" from "no overlap", a difference of tens of rows.
     */
    private fun probeSharedRows(a: Frame, b: Frame, oMin: Int): Probe {
        val h = minOf(a.height, b.height)
        if (h <= 8) return Probe(0, Double.POSITIVE_INFINITY)

        // The deepest shift whose pixel comparison is essentially exact IS the
        // true overlap. Searching for "min MAE" alone would not find it: every
        // deeper shift compares fewer rows, so it can score lower by accident.
        // So the probe looks for exact agreement and reports the deepest row count
        // that achieves it, which is what "how much do these screens share"
        // actually means.
        var bestRows = 0
        var bestMae = Double.POSITIVE_INFINITY
        val exactMae = cfg.maxMae
        for (s2 in h - 8 downTo 1 step 2) {
            val n = h - s2
            if (n < 1) continue
            var sum = 0L
            var cnt = 0L
            var y = 0
            while (y < n) {
                val ra = (s2 + y) * a.width
                val rb = y * b.width
                var x = 0
                while (x < a.width) {
                    sum += Math.abs((a.data[ra + x].toInt() and 0xFF) - (b.data[rb + x].toInt() and 0xFF))
                    cnt++
                    x += 4
                }
                y += 2
            }
            if (cnt == 0L) continue
            val mae = sum.toDouble() / cnt
            if (mae <= exactMae) {
                // Deepest exact agreement wins: report it and stop, because every
                // shallower shift compares MORE rows against content that is
                // different by construction.
                bestRows = n
                bestMae = mae
                break
            }
            if (mae < bestMae) {
                bestMae = mae
                bestRows = n
            }
        }
        return Probe(bestRows, bestMae)
    }

    /**
     * Scales the narrower frame up to the wider one.
     *
     * Nearest-neighbour on rows kept at full resolution: resampling rows would
     * soften text and destroy exactly the high-frequency detail the matcher uses.
     * Only the width axis is touched, so vertical geometry stays exact.
     */
    private fun scaleToCommonWidth(a: Frame, b: Frame): Pair<Frame, Frame> {
        if (a.width == b.width) return a to b
        val w = maxOf(a.width, b.width)
        return scaleToWidth(a, w) to scaleToWidth(b, w)
    }

    fun scaleToWidth(f: Frame, width: Int): Frame {
        if (f.width == width) return f
        val out = ByteArray(width * f.height)
        for (y in 0 until f.height) {
            val src = y * f.width
            val dst = y * width
            for (x in 0 until width) {
                // Map destination column back to the nearest source column.
                val sx = (x.toLong() * f.width / width).toInt().coerceIn(0, f.width - 1)
                out[dst + x] = f.data[src + sx]
            }
        }
        return Frame(width, f.height, out)
    }

    /** Mean |luma| difference below the configured threshold means "same screen". */
    private fun isDuplicate(a: Frame, b: Frame): Boolean {
        if (a.width != b.width || a.height != b.height) return false
        var sum = 0L
        var n = 0L
        var y = 0
        while (y < a.height) {
            val off = y * a.width
            var x = 0
            while (x < a.width) {
                sum += Math.abs((a.data[off + x].toInt() and 0xFF) - (b.data[off + x].toInt() and 0xFF))
                n++
                x += 4
            }
            y += 4
        }
        return n > 0 && sum.toDouble() / n < cfg.identicalMae
    }
}

/** A stitched session plus the per-pair evidence behind it. */
data class TolerantResult(
    val stitched: Stitched,
    val pairs: List<PairResult>,
    val flags: StitchFlags,
    val rowsPerScreen: List<Int>,
    val markerRows: Int,
    val droppedByCap: Boolean,
) {
    /** Total height without the truncation marker. */
    val contentRows: Int get() = stitched.contentRows

    /** Seam positions in the output, for markers and for tap-to-adjust. */
    fun seams(): List<Seam> {
        val out = ArrayList<Seam>(pairs.size)
        var y = rowsPerScreen.firstOrNull() ?: 0
        for ((i, p) in pairs.withIndex()) {
            out.add(Seam(index = i, atRow = y, pair = p))
            y += rowsPerScreen.getOrElse(i + 1) { 0 }
        }
        return out
    }
}

/** A seam in the composed output, adjustable by tapping it. */
data class Seam(val index: Int, val atRow: Int, val pair: PairResult)

/** Visible separator inserted where a pair could not be stitched. */
object Separator {
    const val HEIGHT = 24

    /** A grey bar with a notch pattern, distinct from page content and from the marker. */
    fun bar(width: Int, status: PairStatus): Frame {
        val data = ByteArray(width * HEIGHT)
        for (y in 0 until HEIGHT) {
            for (x in 0 until width) {
                val v = when {
                    y < 2 || y >= HEIGHT - 2 -> 0
                    status == PairStatus.SuspectedMissingScreen -> if ((x / 12) % 2 == 0) 200 else 60
                    else -> 150
                }
                data[y * width + x] = v.toByte()
            }
        }
        return Frame(width, HEIGHT, data)
    }
}
