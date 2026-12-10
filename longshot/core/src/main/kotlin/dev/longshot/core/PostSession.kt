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

        // Chrome is measured ONCE for the session, by the pinned-difference pass.
        //
        // `ChromeDetector.detectPerFrame` (edge density, one height per frame)
        // exists but is NOT wired in here: on a real X capture in dark mode the
        // bottom bar is near-black with low-contrast icons, so its horizontal edge
        // energy is far weaker than the light, high-contrast synthetic fixture the
        // detector was developed against. Verified on device: the bar and the reply
        // box both survived into the stitched output. The consensus pass keys on
        // "rows identical between frames", which a dark bar still satisfies, and it
        // is what shipped in v1.0.0 and works.
        //
        // Restoring per-frame heights needs semantic UI data (an AccessibilityService
        // node tree) or edge detection tuned for dark themes -- see
        // @ExperimentalChromeDetection.
        val chrome = ChromeDetector.detect(frames, cfg, declaredTop = declaredTopInsetPx)

        // One entry per frame, all carrying that one measured value. The list shape
        // is kept so LongComposer's per-frame overload stays usable and so switching
        // the measurement on later is a one-line change, not a signature change.
        val chromePerFrame = frames.map { chrome }
        val matcher = OverlapMatcher(cfg)

        val matches = ArrayList<Match>(maxScreens - 1)
        for (i in 1 until frames.size) {
            matches.add(
                matcher.match(
                    prev = frames[i - 1],
                    next = frames[i],
                    skipTop = chrome.top,
                    skipBottom = chrome.bottom,
                )
            )
        }

        val unreliability = matches.any { !it.reliable }
        val screenRows = frames[0].height - chrome.top - chrome.bottom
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
