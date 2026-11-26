package dev.longshot.ui

import android.graphics.Bitmap
import dev.longshot.core.Frame
import dev.longshot.core.PostSession
import dev.longshot.core.SessionResult
import dev.longshot.core.Shot
import dev.longshot.core.policy.ContentPolicyGate
import dev.longshot.core.policy.PolicyDecision
import dev.longshot.core.policy.PolicyPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Android glue between bitmaps and the pure-JVM core.
 *
 * Everything decision-shaped lives in `:core`; this file only converts, bounds
 * memory, and calls it. That split is why the stitching rules are unit-tested on
 * CI without an emulator.
 */
object StitchRunner {

    /**
     * Decodes no more than [maxScreens] bitmaps at a time and converts each to a
     * grayscale [Frame] immediately, recycling the bitmap.
     *
     * Peak memory is one bitmap plus up to five grayscale frames, instead of five
     * ARGB bitmaps (a 1080x2400 screen is 10 MB as ARGB, 2.6 MB as grayscale).
     */
    suspend fun toShots(
        frames: List<Bitmap>,
        maxScreens: Int = PostSession.MAX_SCREENS,
    ): List<Shot> = withContext(Dispatchers.Default) {
        val out = ArrayList<Shot>(minOf(frames.size, maxScreens))
        for ((i, bmp) in frames.withIndex()) {
            if (i >= maxScreens) break
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            out.add(
                Shot(
                    id = "frame-$i",
                    frame = Frame.fromArgb(w, h, px),
                    takenAtMillis = 0L,
                    // Zero-padded so the capture sequence wins over timestamps,
                    // which are all equal for frames of one session.
                    label = "shot%02d".format(i + 1),
                )
            )
        }
        out
    }

    /**
     * Runs the stitch off the main thread.
     *
     * @param contentContinues whether a further capture showed new pixels — the
     *   only honest evidence that the 5-screen cap, not the post, ended the run
     */
    suspend fun stitch(
        shots: List<Shot>,
        contentContinues: Boolean,
    ): SessionResult = withContext(Dispatchers.Default) {
        PostSession.stitch(shots, contentContinues = contentContinues)
    }

    /**
     * Policy is evaluated AFTER stitching and must never be able to abort it.
     * A checker that is missing or throws degrades to a logged warning; a
     * rejection only blocks export until the user overrides.
     */
    suspend fun evaluatePolicy(
        gate: ContentPolicyGate,
        result: SessionResult,
    ): PolicyDecision = withContext(Dispatchers.Default) {
        gate.evaluate(
            PolicyPage(
                sourceCount = result.screenCount,
                truncated = result.truncated,
            )
        )
    }

    /** Converts the composed grayscale rows into an ARGB bitmap for preview/export. */
    fun toBitmap(result: SessionResult): Bitmap? {
        val stitched = result.stitched ?: return null
        val px = IntArray(stitched.width * stitched.height)
        for (i in px.indices) {
            val v = stitched.data[i].toInt() and 0xFF
            px[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        return Bitmap.createBitmap(px, stitched.width, stitched.height, Bitmap.Config.ARGB_8888)
    }

    /** Short, non-leaking label for logs and the UI status line. */
    fun describe(result: SessionResult): String {
        val s = result.stitched ?: return "no output"
        return "${s.width}x${s.height} screens=${result.screenCount}" +
            " truncated=${result.truncated} unreliable=${result.unreliable}"
    }
}
