// Copyright (c) 2026 LongShot contributors. Licensed under GPL-3.0.
// See LICENSE for the full text. Portions derived from garregusev/android-scroll-capture (MIT),
// see longshot/LICENSE-UPSTREAM-MIT.

package dev.longshot.core

/**
 * One screenshot as the UI sees it: metadata plus its pixels, no Android types.
 *
 * The app decodes a gallery URI or a MediaProjection frame into a [Frame] and
 * wraps it here; everything downstream (ordering, stitching, preview labelling)
 * works on this type, which is why the session logic is unit-testable.
 */
data class Shot(
    /** Stable id: URI string, or "capture-N" for a just-taken frame. */
    val id: String,
    val frame: Frame,
    /** Capture time in epoch millis; 0 when unknown. */
    val takenAtMillis: Long = 0L,
    /** Display name, used only for the ordering fallback and previews. */
    val label: String = "",
)

/** Why the session stopped, which decides whether the result is complete. */
enum class StopReason {
    /** User asked to stitch. */
    Manual,

    /** The page stopped scrolling: the post ended here. */
    ContentEnded,

    /** The 5-screen cap stopped us while the page still had content. */
    ScreenCap,

    /** A pair could not be aligned; frames were kept whole and flagged. */
    Unreliable,
}

/** What the UI needs after a stitch run. */
data class SessionResult(
    val stitched: Stitched?,
    val matches: List<Match>,
    /** Chrome of the FIRST frame, kept for callers that want one representative value. */
    val chrome: Chrome,
    /**
     * Chrome per frame, in capture order.
     *
     * The X bottom bar hides on scroll, so this list is NOT constant: frame 1 may
     * carry reply-box + nav while frame 2 carries only the reply box. Composition
     * uses each frame's own entry.
     */
    val chromePerFrame: List<Chrome>,
    val plan: CapturePlan?,
    /** True when the 5-screen cap, not the end of the post, stopped the run. */
    val truncated: Boolean,
    /** True when any pair was unreliable and frames were kept whole. */
    val unreliable: Boolean,
    val stoppedBy: StopReason,
    val notes: List<String>,
) {
    val screenCount: Int get() = matches.size + 1
}

/**
 * The whole product rule set for one post, in one place.
 *
 * Pure JVM and pure functions: given the shots, it produces the long image, the
 * per-pair evidence, and — the part that is easiest to get wrong — whether the
 * output must be marked truncated.
 */
object PostSession {

    /** Hard product cap. Not a tunable: the UI must never exceed it silently. */
    const val MAX_SCREENS = 5

    /**
     * Stitches the shots, enforcing the 5-screen cap.
     *
     * @param contentContinues set when the caller knows the page had more
     *   content after the last captured screen (a 6th screen with new pixels).
     *   Together with [maxScreens] shots that is the only honest evidence that
     *   the cap, not the post, ended the run.
     */
    @OptIn(ExperimentalChromeDetection::class)
    fun stitch(
        shots: List<Shot>,
        cfg: CoreConfig = CoreConfig(),
        maxScreens: Int = MAX_SCREENS,
        contentContinues: Boolean = false,
        markerText: String = "TRUNCATED AT $MAX_SCREENS SCREENS",
        /**
         * Status-bar height in rows, from the window insets.
         *
         * The top bar cannot be found from pixels: the clock ticks between captures,
         * so the "unchanged rows" test that finds the pinned bottom bar fails on it.
         * The caller knows it exactly, so it is declared. Zero means unknown, and then
         * the top is simply not cut -- which leaves the status bar visible in the
         * output, so callers should pass it.
         */
        declaredTopInsetPx: Int = 0,
    ): SessionResult {
        require(shots.isNotEmpty()) { "no shots" }
        require(maxScreens in 1..MAX_SCREENS) {
            "maxScreens=$maxScreens outside 1..$MAX_SCREENS: the cap is a product limit"
        }
        require(shots.all { it.frame.width == shots[0].frame.width }) {
            "all shots must share one width"
        }

        val used = shots.take(maxScreens)
        val frames = used.map { it.frame }

        // Chrome is measured PER FRAME before anything is cropped: the reply box
        // height is not a documented system inset, and the X nav bar hides on
        // scroll, so the bottom inset genuinely differs between captures.
        var chromePerFrame = ChromeDetector.detectPerFrame(
            frames, cfg, declaredTop = declaredTopInsetPx,
        )

        // FALLBACK to the session-consensus measurement when the per-frame pass
        // finds nothing but the pinned-difference pass does.
        //
        // The per-frame pass keys on horizontal edge energy, which a bar drawn as
        // a flat platen with no icons does not have. That case is not rare: a
        // plain reply box has almost no internal structure. The consensus pass
        // keys on "identical rows between frames", which such a bar satisfies
        // exactly. Taking the better of the two keeps plain bars working while
        // still allowing genuinely per-frame heights where structure exists.
        if (chromePerFrame.all { it.bottom == 0 }) {
            val consensus = ChromeDetector.detect(frames, cfg, declaredTop = declaredTopInsetPx)
            if (consensus.bottom > 0) {
                chromePerFrame = chromePerFrame.map { it.copy(bottom = consensus.bottom) }
            }
        }

        // A single representative value for callers that only want one (frame 0).
        val chrome = chromePerFrame.firstOrNull() ?: Chrome.NONE
        val matcher = OverlapMatcher(cfg)

        val matches = ArrayList<Match>(maxScreens - 1)
        for (i in 1 until frames.size) {
            val prevChrome = chromePerFrame.getOrElse(i - 1) { chrome }
            val nextChrome = chromePerFrame.getOrElse(i) { chrome }
            // Skip the SMALLER bottom of the two frames. The bar that sits in both
            // frames is the one that would corrupt the MAE landscape, and taking
            // the min guarantees the compared band is bar-free on BOTH sides.
            // Skipping the larger value could cut real content from the frame
            // whose bar is shorter.
            matches.add(
                matcher.match(
                    prev = frames[i - 1],
                    next = frames[i],
                    // Top is the declared status-bar inset and is the same for
                    // every frame, so min/max is moot there; the MIN keeps it
                    // conservative anyway (under-cropping the top is corrected
                    // when composition re-attaches it).
                    skipTop = minOf(prevChrome.top, nextChrome.top),
                    skipBottom = minOf(prevChrome.bottom, nextChrome.bottom),
                )
            )
        }

        val unreliability = matches.any { !it.reliable }
        val screenRows = frames[0].height -
            (chromePerFrame.firstOrNull()?.top ?: 0) -
            (chromePerFrame.firstOrNull()?.bottom ?: 0)
        val plan = runCatching {
            Planner.plan(screenRows, cfg, maxScreens = maxScreens)
        }.getOrNull()

        // The cap is applied here, so the composer never sees more than
        // maxScreens frames and cannot tell on its own that captures were dropped.
        // Passing that fact in explicitly is what keeps the marker from silently
        // disappearing -- the exact failure the product rule forbids.
        val droppedByCap = shots.size > maxScreens

        val stitched = LongComposer(frames[0].width, cfg.maxOutputHeight).compose(
            frames = frames,
            matches = matches,
            chromePerFrame = chromePerFrame,
            maxScreens = maxScreens,
            contentContinues = contentContinues,
            forceMarker = droppedByCap,
            markerText = markerText,
        )

        val stoppedBy = when {
            stitched.truncated -> StopReason.ScreenCap
            unreliability -> StopReason.Unreliable
            // An accepted pair that adds no new rows means the page stopped.
            matches.any { it.accepted && it.shift == 0 } -> StopReason.ContentEnded
            else -> StopReason.Manual
        }

        return SessionResult(
            stitched = stitched,
            matches = matches,
            chrome = chrome,
            chromePerFrame = chromePerFrame,
            plan = plan,
            truncated = stitched.truncated,
            unreliable = unreliability,
            stoppedBy = stoppedBy,
            notes = stitched.notes,
        )
    }

    /**
     * Orders shots for stitching.
     *
     * Numbering from the capture step (or the user's own reordering) is the only
     * signal that reflects what was actually on screen, so it wins. Timestamps
     * are used only when every shot has one AND labels carry no sequence: a
     * gallery multi-pick can stamp every item with the same time, and a wrong
     * time order silently scrambles the post.
     */
    fun order(shots: List<Shot>): List<Shot> {
        if (shots.size < 2) return shots
        val allTimed = shots.all { it.takenAtMillis > 0 }
        val allLabelled = shots.all { it.label.any { c -> c.isDigit() } }
        return when {
            allLabelled -> shots.sortedBy { naturalKey(it.label) }
            allTimed -> shots.sortedBy { it.takenAtMillis }
            else -> shots
        }
    }

    /** Zero-pads digit runs so `shot10` sorts after `shot9`. */
    fun naturalKey(name: String): String {
        val sb = StringBuilder(name.length + 8)
        var i = 0
        while (i < name.length) {
            val c = name[i]
            if (c.isDigit()) {
                var j = i
                while (j < name.length && name[j].isDigit()) j++
                sb.append(name.substring(i, j).padStart(10, '0'))
                i = j
            } else {
                sb.append(c.lowercaseChar())
                i++
            }
        }
        return sb.toString()
    }
}
